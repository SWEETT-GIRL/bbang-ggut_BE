"""Experiment-only external I/O adapter. Never installed in the batch image."""
import json
import os
from pathlib import Path
import signal
import sys
import time
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / 'dataops/scripts'))
sys.path.insert(0, str(HERE.parent / 'local-baseline'))
import run as baseline


def main():
    baseline.guard()
    manifest, stage_name = sys.argv[1:]
    plan = json.loads(Path(manifest).read_text())
    root = Path(plan['root']); case = root.parent
    fixture = json.loads((HERE / 'input.json').read_text())
    fault = os.environ.get('LOCAL_CYCLE_FAULT', 'none')
    real_sleep = time.sleep
    from refresh_item import watch_coordinator
    watch_coordinator()
    def trace(kind, **values):
        with (case / 'requests.jsonl').open('a') as output:
            output.write(json.dumps(dict(track=plan['track'], stage=stage_name, kind=kind, **values)) + '\n')
            output.flush(); os.fsync(output.fileno())
    trace('start', pid=os.getpid())
    def stop(point):
        marker = case / ('fault-' + point + '.json')
        if fault != point or marker.exists(): return
        baseline.save(marker, dict(coordinator_pid=os.getppid(), worker_pid=os.getpid(), stage=stage_name))
        os.kill(os.getppid(), signal.SIGKILL)
        real_sleep(5)
        raise AssertionError('Production parent watcher did not terminate the worker')

    import requests
    def forbidden(*args, **kwargs): raise AssertionError('Real external request forbidden in local fixture')
    requests.sessions.Session.request = forbidden
    import cloud_runtime
    import psycopg2
    def serving(*args, **kwargs):
        return psycopg2.connect(host='127.0.0.1', port=25439, dbname='soboro', user='dataops_reader',
                               password=baseline.PASSWORD, options='-c default_transaction_read_only=on')
    cloud_runtime.serving_connect = serving
    import localdata_fetch
    localdata_fetch.load_service_key = lambda: 'fixture-no-external-service'
    def public_fetch(session, dataset, key, page):
        trace('public_page', page=page)
        rows = fixture['baseline' if plan['track'] == 'baseline' else 'current']
        return {'totalCount':len(rows), 'items':{'item':rows[(page-1)*100:page*100]}}
    localdata_fetch.call = public_fetch
    import batch_execution
    original_atomic = batch_execution.atomic_json
    def atomic(path, value):
        original_atomic(path, value)
        if Path(path).name == '1.json' and plan['track'] == 'public': stop('public_page')
        if Path(path).name == '1.json' and plan['track'] == 'baseline': stop('baseline_page')
    batch_execution.atomic_json = atomic

    # Browser interactions are replaced at the external search boundary only.
    import playwright.sync_api
    class Browser:
        def __enter__(self): return self
        def __exit__(self, *args): pass
        chromium = property(lambda self:self)
        def launch(self, **kwargs): return self
        def new_context(self, **kwargs): return self
        def route(self, *args): pass
        def new_page(self): return self
        def close(self): pass
    playwright.sync_api.sync_playwright = Browser
    import match_worker
    def search(page, query):
        trace('search', query=query)
        if plan['track'] == 'public': return fixture['public_search'], fault == 'blocked_verify'
        return ([] if fault == 'zero_discovery' else fixture['discovery_search']), False
    match_worker.search_places = search
    import sync_worker
    def fetch(place_id):
        trace('place', place_id=place_id)
        if fault == 'closure_unknown' and stage_name == 'closures':
            return sync_worker.FetchResult(None,False,'TRANSPORT_ERROR')
        value = fixture['places'][str(place_id)]
        return sync_worker.FetchResult(value['payload'], False, value['kind'], value['http_status'])
    sync_worker.fetch_place = fetch
    import jsonl_checkpoint
    original_append = jsonl_checkpoint.append_line
    def append(stream, line):
        if plan['track'] == 'discovery' and fault == 'search_tail' and not (case/'fault-search_tail.json').exists():
            stream.write('{"region":'); stream.flush(); os.fsync(stream.fileno()); stop('search_tail')
        original_append(stream,line)
    jsonl_checkpoint.append_line = append
    # This is correctness verification, not external network latency benchmarking.
    time.sleep = lambda seconds: real_sleep(min(seconds, 0.01))
    import cycle_stage
    try:
        cycle_stage.main()
        code = 0
    except SystemExit as result:
        code = result.code or 0
    if code == 0:
        if stage_name == 'candidates' and plan['track'] == 'public': stop('candidate_commit')
        if stage_name == 'closures': stop('closure_commit')
        if stage_name == 'candidates' and plan['track'] == 'discovery': stop('discovery_commit')
    raise SystemExit(code)


if __name__ == '__main__': main()
