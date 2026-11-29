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


def execute(server, request, receipt_path):
    sync_worker.safe_server(server, auto_apply=True)
    spool = CaptureSpool()
    with spool.exclusive():
        path = spool.path(request['observationId'])
        fetched_now = not path.exists()
        if fetched_now:
            fetched = sync_worker.fetch_place(request['externalId'])
            if fetched.blocked or fetched.payload is None:
                # No completed observation to replay. Leave the work item pending for a fresh attempt.
                raise RuntimeError('Fetch did not yield a usable observation: ' + fetched.kind)
            body = {**request, 'observedAt': datetime.now(timezone.utc).isoformat(), 'payload': fetched.payload}
            metadata = asdict(fetched); metadata.pop('payload')
            record = spool.retain(request['observationId'], body, metadata)
        else:
            record = spool.read(path)
            if any(record['request'].get(key) != value for key, value in request.items()):
                raise ValueError('Retained observation does not belong to this work item')
        # The worklist is still PENDING even when a local ACK exists. Reconcile with the server;
        # a previous UNKNOWN/FAILED response may have been resolved since that local receipt.
        receipt = sync_worker.submit_retained(server, record, auto_apply=True)
        spool.acknowledge(record, receipt)
        atomic_json(receipt_path, receipt)
        if fetched_now:
            time.sleep(sync_worker.REQUEST_INTERVAL_SECONDS)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server', required=True)
    parser.add_argument('--request', type=Path, required=True)
    parser.add_argument('--receipt', type=Path, required=True)
    args = parser.parse_args()
    try:
        watch_coordinator()
        execute(args.server, json.loads(args.request.read_text()), args.receipt)
        return 0
    except (OSError, ValueError, RuntimeError, requests.RequestException) as failure:
        print('Refresh item incomplete: ' + type(failure).__name__, flush=True)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
