"""One Spring Batch work item; reuse legacy collection, spool and automatic apply.

The coordinator owns selection, leases and completion. Identity comes from its durable worklist.
"""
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
                # SIGKILL has no Java finally; do not leave an orphan submitting new observations.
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


def execute(server, request, receipt_path, context_path=None):
    sync_worker.safe_server(server, auto_apply=True)
    spool = CaptureSpool()
    with spool.exclusive():
        recovery = HoldRecovery(spool, time.time(), scan=context_path is None)
        context = json.loads(context_path.read_text()) if context_path is not None else None
        if context is not None and context['identity'] != {key: request[key] for key in ('storeId','source','externalId')}:
            raise ValueError('Recovery context identity mismatch')
        path = spool.path(request['observationId'])
        fetched_now = not path.exists()
        if fetched_now:
            fetched = sync_worker.fetch_place(request['externalId'])
            if fetched.blocked or fetched.payload is None:
                # No completed observation to replay. Leave the work item pending for a fresh attempt.
                raise RuntimeError('Fetch did not yield a usable observation: ' + fetched.kind)
            body = {**request, 'observedAt': datetime.now(timezone.utc).isoformat(), 'payload': fetched.payload}
            metadata = asdict(fetched); metadata.pop('payload')
            record = spool.retain(request['observationId'], body, metadata,
                                  recovery=context['recovery'] if context is not None else recovery.metadata(body))
        else:
            record = spool.read(path)
            if any(record['request'].get(key) != value for key, value in request.items()):
                raise ValueError('Retained observation does not belong to this work item')
        # The worklist is still PENDING even when a local ACK exists. Reconcile with the server;
        # a previous UNKNOWN/FAILED response may have been resolved since that local receipt.
        receipt = sync_worker.submit_retained(server, record, auto_apply=True)
        spool.acknowledge(record, receipt)
        recovery.observe(spool.read(path), time.time())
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
    args = parser.parse_args()
    try:
        watch_coordinator()
        if args.renew_expired:
            if not args.receipt or args.request or args.prepare_context: parser.error('Invalid renewal arguments')
            renew_expired(args.server, json.loads(args.renew_expired.read_text()), args.receipt)
        elif args.prepare_context:
            if not args.context_dir or args.request or args.receipt: parser.error('Invalid context preparation arguments')
            prepare_context(json.loads(args.prepare_context.read_text()), args.context_dir)
        else:
            if not args.request or not args.receipt or not args.context_file: parser.error('Request, receipt and context file required')
            execute(args.server, json.loads(args.request.read_text()), args.receipt, args.context_file)
        return 0
    except (OSError, ValueError, RuntimeError, requests.RequestException) as failure:
        print('Refresh item incomplete: ' + type(failure).__name__, flush=True)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
