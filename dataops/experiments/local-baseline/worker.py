"""Run the unchanged legacy worker with a loopback source and explicit crash probes.

Only source routing, HTTP observation, and two fault boundaries are instrumented.
Parsing, claiming, retries, pacing, spooling and automatic apply stay in production code.
"""
import argparse
import json
import os
from pathlib import Path
import signal
import sys
import time
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'dataops/scripts'))
import requests
import sync_worker


def confirms_application(receipt):
    applied = receipt.get('automaticApply', {})
    return (all(type(applied.get(key)) is int and applied[key] >= 0
                for key in ('applied', 'alreadyApplied', 'failed', 'unknown'))
            and applied['failed'] == 0 and applied['unknown'] == 0
            and applied['applied'] + applied['alreadyApplied'] > 0)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source', required=True)
    parser.add_argument('--server', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--fault', choices=['none', 'after_spool', 'after_apply'], default='none')
    parser.add_argument('--fault-store', type=int, default=9000008)
    args = parser.parse_args()
    allowed = set()
    for url in (args.source, args.server):
        parsed = urlsplit(url)
        if parsed.scheme != 'http' or parsed.hostname != '127.0.0.1' or not parsed.port or parsed.username:
            parser.error('Only explicit IPv4 loopback experiment endpoints are allowed')
        allowed.add((parsed.hostname, parsed.port))
    args.output.mkdir(parents=True, exist_ok=False)
    event_file = args.output / 'http.jsonl'
    original_send = requests.Session.send

    def observed_send(session, request, **kwargs):
        parsed = urlsplit(request.url)
        if parsed.scheme != 'http' or (parsed.hostname, parsed.port) not in allowed:
            raise RuntimeError('Experiment attempted a non-fixture HTTP request')
        started = time.perf_counter()
        response = original_send(session, request, **kwargs)
        event = dict(method=request.method, path=parsed.path, status=response.status_code,
                     seconds=time.perf_counter() - started)
        if request.body and parsed.path == '/api/snapshots':
            body = json.loads(request.body)
            event.update(capture_id=body['observationId'], store_id=body['storeId'])
        with event_file.open('a') as output:
            output.write(json.dumps(event) + '\n')
            output.flush()
            os.fsync(output.fileno())
        return response

    requests.Session.send = observed_send
    sync_worker.NAVER_PLACE_URL = args.source + '/restaurant/{place_id}/home'
    original_spool = sync_worker.CaptureSpool

    def crash(record, boundary, receipt=None):
        if args.fault == boundary and record['request']['storeId'] == args.fault_store:
            marker = dict(boundary=boundary, capture_id=record['capture_id'],
                          store_id=args.fault_store, pid=os.getpid(), wall_time=time.time(), receipt=receipt)
            with (args.output / 'crash.json').open('x') as output:
                json.dump(marker, output)
                output.flush()
                os.fsync(output.fileno())
            os.kill(os.getpid(), signal.SIGKILL)

    class FaultSpool(original_spool):
        def retain(self, *positional, **keyword):
            record = super().retain(*positional, **keyword)
            crash(record, 'after_spool')
            return record

        def acknowledge(self, record, receipt):
            if confirms_application(receipt):
                crash(record, 'after_apply', receipt)
            return super().acknowledge(record, receipt)

    sync_worker.CaptureSpool = FaultSpool
    sys.argv = ['sync_worker.py', '--server', args.server, '--limit', '5', '--max', '20',
                '--max-hours', '0.1', '--max-cooldowns', '0', '--summary', str(args.output / 'summary.json')]
    return sync_worker.main()


if __name__ == '__main__':
    raise SystemExit(main())
