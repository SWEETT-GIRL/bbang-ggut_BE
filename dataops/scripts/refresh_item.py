"""가게 원본 수집과 반영 요청을 분리하는 Spring Batch 작업 어댑터."""
import argparse
from dataclasses import asdict
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import time
import threading
import requests
from batch_execution import atomic_json
from capture_spool import CaptureSpool
from hold_recovery import HoldRecovery
from dataops_server import server_headers
import sync_worker


class CollectionBlocked(RuntimeError):
    """수집이 차단되어 기존 작업을 미처리 상태로 유지한다."""


def watch_coordinator():
    parent = os.environ.get('DATAOPS_COORDINATOR_PID')
    if parent is None:
        return
    expected = int(parent)
    if os.getppid() != expected:
        raise RuntimeError('Coordinator ownership mismatch')

    def watch():
        while True:
            if os.getppid() != expected:
                # 강제 종료된 coordinator의 자식이 추가 관측을 제출하지 못하게 한다.
                os._exit(70)
            time.sleep(0.05)
    threading.Thread(target=watch, daemon=True).start()


def prepare_context(targets, directory):
    spool = CaptureSpool()
    with spool.exclusive():
        recovery = HoldRecovery(spool, time.time())
        for request in targets:
            atomic_json(directory / (request['observationId'] + '.json'),
                        {'identity': {key: request[key] for key in ('storeId','source','externalId')},
                         'recovery': recovery.metadata(request)})


def retained_observation(spool, request, recovery, context, allow_collection, fetched=None, observed_at=None):
    path = spool.path(request['observationId'])
    fetched_now = not path.exists()
    if fetched_now:
        if not allow_collection:
            raise RuntimeError('Collected observation missing; refusing refetch during submission')
        fetched = fetched if fetched is not None else sync_worker.fetch_place(request['externalId'])
        if fetched.blocked or fetched.kind == 'BLOCKED':
            raise CollectionBlocked('Collection blocked by source')
        if fetched.payload is None:
            raise RuntimeError('Fetch did not yield a usable observation: ' + fetched.kind)
        body = {**request, 'observedAt': observed_at or datetime.now(timezone.utc).isoformat(), 'payload': fetched.payload}
        metadata = asdict(fetched)
        metadata.pop('payload')
        spool.retain(request['observationId'], body, metadata,
                     recovery=context['recovery'] if context is not None else recovery.metadata(body))
    record = spool.read(path)
    if any(record['request'].get(key) != value for key, value in request.items()):
        raise ValueError('Retained observation does not belong to this work item')
    if record['request'].get('payload') is None:
        raise ValueError('Retained observation has no usable payload')
    return record, fetched_now


def collect(server, request, receipt_path, context_path):
    sync_worker.safe_server(server, auto_apply=True)
    spool = CaptureSpool()
    context = json.loads(context_path.read_text()) if context_path is not None else None
    if context is not None and context['identity'] != {key: request[key] for key in ('storeId','source','externalId')}:
        raise ValueError('Recovery context identity mismatch')
    with spool.exclusive(timeout_seconds=30):
        recovery = HoldRecovery(spool, time.time(), scan=context_path is None)
        retained = spool.path(request['observationId']).exists()
        if retained:
            record, _ = retained_observation(spool, request, recovery, context, False)
    if not retained:
        # 네트워크 대기만 병렬화한다. 파일 저장/용량 검사와 기존 원본 확인은 잠금 안에서 수행한다.
        fetched = sync_worker.fetch_place(request['externalId'])
        observed_at = datetime.now(timezone.utc).isoformat()
        with spool.exclusive(timeout_seconds=30):
            record, _ = retained_observation(spool, request, recovery, context, True, fetched, observed_at)
    atomic_json(receipt_path, {'captureId': record['capture_id'], 'storeId': request['storeId'],
                              'attemptSeq': request['attemptSeq'], 'requestDigest': record['request_digest'],
                              'collected': True})
    if not retained:
        time.sleep(sync_worker.REQUEST_INTERVAL_SECONDS)


def execute(server, request, receipt_path, context_path=None, phase='all', expected_digest=None):
    if phase not in ('collect', 'submit', 'all'):
        raise ValueError('Unknown refresh phase')
    if expected_digest is not None and phase != 'submit':
        raise ValueError('Expected digest is only valid for submission')
    if phase == 'collect':
        return collect(server, request, receipt_path, context_path)
    if phase != 'submit':
        sync_worker.safe_server(server, auto_apply=True)
    spool = CaptureSpool()
    with spool.exclusive():
        recovery = HoldRecovery(spool, time.time(), scan=context_path is None)
        context = json.loads(context_path.read_text()) if context_path is not None else None
        if context is not None and context['identity'] != {key: request[key] for key in ('storeId','source','externalId')}:
            raise ValueError('Recovery context identity mismatch')
        record, fetched_now = retained_observation(spool, request, recovery, context, phase != 'submit')
        if expected_digest is not None and record['request_digest'] != expected_digest:
            raise ValueError('Collected observation changed before submission')
        if phase == 'submit':
            sync_worker.safe_server(server, auto_apply=True)
        # 로컬 ACK가 있어도 서버에 재대사한다. 이전 미확정 응답이 해소됐을 수 있다.
        receipt = sync_worker.submit_retained(server, record, auto_apply=True)
        spool.acknowledge(record, receipt)
        recovery.observe(spool.read(spool.path(request['observationId'])), time.time())
        atomic_json(receipt_path, receipt)
        if fetched_now:
            time.sleep(sync_worker.REQUEST_INTERVAL_SECONDS)


def renew_expired(server, request, receipt_path):
    sync_worker.safe_server(server, auto_apply=True)
    response = requests.post(f"{server}/api/refresh-runs/{request['runId']}/items/{request['ordinal']}/renew-expired",
                             headers=server_headers(), timeout=30,
                             json={key: request[key] for key in ('captureId','attemptSeq','receipt')})
    response.raise_for_status()
    result = response.json()['data']
    if (result.get('previousCaptureId') != request['captureId'] or not result.get('captureId')
            or result['captureId'] == request['captureId'] or result.get('attemptSeq') != request['attemptSeq'] + 1):
        raise ValueError('Renewal response identity mismatch')
    atomic_json(receipt_path, result)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server', required=True)
    parser.add_argument('--request', type=Path)
    parser.add_argument('--receipt', type=Path)
    parser.add_argument('--prepare-context', type=Path)
    parser.add_argument('--context-dir', type=Path)
    parser.add_argument('--context-file', type=Path)
    parser.add_argument('--renew-expired', type=Path)
    parser.add_argument('--phase', choices=('collect', 'submit', 'all'), default='all')
    parser.add_argument('--expected-digest')
    args = parser.parse_args()
    try:
        watch_coordinator()
        if args.expected_digest is not None and args.phase != 'submit':
            parser.error('Expected digest is only valid for submission')
        if args.renew_expired:
            if not args.receipt or args.request or args.prepare_context or args.phase != 'all': parser.error('Invalid renewal arguments')
            renew_expired(args.server, json.loads(args.renew_expired.read_text()), args.receipt)
        elif args.prepare_context:
            if not args.context_dir or args.request or args.receipt or args.phase != 'all': parser.error('Invalid context preparation arguments')
            prepare_context(json.loads(args.prepare_context.read_text()), args.context_dir)
        else:
            if not args.request or not args.receipt or not args.context_file: parser.error('Request, receipt and context file required')
            execute(args.server, json.loads(args.request.read_text()), args.receipt, args.context_file,
                    args.phase, args.expected_digest)
        return 0
    except CollectionBlocked:
        print('Refresh item incomplete: collection blocked', flush=True)
        return 3
    except (OSError, ValueError, RuntimeError, requests.RequestException) as failure:
        print('Refresh item incomplete: ' + type(failure).__name__, flush=True)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
