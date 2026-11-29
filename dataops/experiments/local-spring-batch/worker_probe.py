"""Loopback-only benchmark probe. Kill the actual coordinator at legacy-equivalent boundaries."""
import json
import os
from pathlib import Path
import signal
import sys
import threading
import time
from datetime import datetime, timezone, timedelta
import importlib.util
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'dataops/scripts'))
import requests
import refresh_item
import sync_worker
spec = importlib.util.spec_from_file_location('baseline_probe', ROOT/'dataops/experiments/local-baseline/worker.py')
baseline_probe = importlib.util.module_from_spec(spec); spec.loader.exec_module(baseline_probe)

source = os.environ['REFRESH_EXPERIMENT_SOURCE']
server = sys.argv[sys.argv.index('--server')+1]
allowed = set()
image_server = os.environ.get('WAS_SERVER_URL') if os.environ.get('DATAOPS_IMAGE_SYNC_ENABLED') == 'true' else None
for url in (source, server, *([image_server] if image_server is not None else [])):
    parsed = urlsplit(url)
    if parsed.scheme != 'http' or parsed.hostname != '127.0.0.1' or not parsed.port:
        raise ValueError('Experiment requires explicit loopback endpoints')
    allowed.add((parsed.hostname, parsed.port))
directory = Path(os.environ['REFRESH_EXPERIMENT_PHASE'])
directory.mkdir(exist_ok=True)
with (directory/'children.jsonl').open('a') as output:
    output.write(json.dumps({'pid': os.getpid()})+'\n'); output.flush(); os.fsync(output.fileno())
if 'REFRESH_EXPERIMENT_PACING' in os.environ:
    pacing = float(os.environ['REFRESH_EXPERIMENT_PACING'])
    if not 0 <= pacing <= 1.5:
        raise ValueError('Invalid loopback pacing')
    sync_worker.REQUEST_INTERVAL_SECONDS = pacing
sync_worker.NAVER_PLACE_URL = source + '/restaurant/{place_id}/home'
send = requests.Session.send


def observed_send(session, request, **kwargs):
    url = urlsplit(request.url)
    if url.scheme != 'http' or (url.hostname, url.port) not in allowed:
        raise RuntimeError('Non-fixture request')
    started = time.perf_counter()
    result = send(session, request, **kwargs)
    event = dict(method=request.method, path=url.path, status=result.status_code, seconds=time.perf_counter()-started)
    if request.body and url.path == '/api/snapshots':
        body = json.loads(request.body)
        event.update(capture_id=body['observationId'], store_id=body['storeId'])
    with (directory/'http.jsonl').open('a') as output:
        output.write(json.dumps(event)+'\n'); output.flush(); os.fsync(output.fileno())
    if url.path.endswith('/renew-expired') and result.ok and os.environ.get('REFRESH_EXPERIMENT_FAULT') == 'renew_commit':
        body=json.loads(request.body)
        crash({'capture_id':body['captureId'],'request':{'storeId':9000008}},'renew_commit',result.json()['data'])
    return result


requests.Session.send = observed_send
original_prepare_context = refresh_item.prepare_context


def observed_prepare_context(targets, context_directory):
    original_prepare_context(targets, context_directory)
    with (directory/'context-preparations.jsonl').open('a') as output:
        output.write(json.dumps({'targets': targets})+'\n')
        output.flush(); os.fsync(output.fileno())


refresh_item.prepare_context = observed_prepare_context
original_spool = refresh_item.CaptureSpool


def crash(record, boundary, receipt=None):
    if os.environ.get('REFRESH_EXPERIMENT_FAULT') != boundary or record['request']['storeId'] != 9000008:
        return
    parent = int(os.environ['DATAOPS_COORDINATOR_PID'])
    with (directory/'crash.json').open('x') as output:
        json.dump(dict(boundary=boundary, capture_id=record['capture_id'], store_id=9000008,
                       coordinator_pid=parent, child_pid=os.getpid(), wall_time=time.time(), receipt=receipt), output)
        output.flush(); os.fsync(output.fileno())
    os.kill(parent, signal.SIGKILL)
    # Production parent watcher must terminate this child, without submitting past the chosen boundary.
    threading.Event().wait(10)
    raise RuntimeError('Coordinator watcher failed to terminate orphan')


class FaultSpool(original_spool):
    def retain(self, *args, **kwargs):
        if os.environ.get('REFRESH_EXPERIMENT_EXPIRE_CAPTURE') == '1' and args[1]['storeId'] == 9000008:
            args=list(args);args[1]={**args[1],'observedAt':(datetime.now(timezone.utc)-timedelta(hours=8)).isoformat()}
        record = super().retain(*args, **kwargs); crash(record,'after_spool'); return record

    def acknowledge(self, record, receipt):
        if baseline_probe.confirms_application(receipt): crash(record,'after_apply',receipt)
        return super().acknowledge(record,receipt)


refresh_item.CaptureSpool = FaultSpool
raise SystemExit(refresh_item.main())
