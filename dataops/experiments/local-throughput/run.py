"""같은 입력에서 청크/수집 동시성을 비교한다. 운영 연결과 실제 네이버 요청은 차단한다."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import fcntl
import hashlib
from http.server import ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import platform
import random
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid

from isolation import configure

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('chunk_comparison', HERE.parent/'local-spring-batch/compare.py')
comparison = importlib.util.module_from_spec(spec)
spec.loader.exec_module(comparison)
baseline = comparison.baseline
configure(baseline)
DELAY = 0.2
PACING = 0.05


class Source(baseline.Source):
    lock = threading.Lock()
    active = peak = 0

    def do_GET(self):
        with self.lock:
            type(self).active += 1
            type(self).peak = max(type(self).peak, type(self).active)
        try:
            time.sleep(DELAY)
            super().do_GET()
        finally:
            with self.lock:
                type(self).active -= 1


def verify(state):
    baseline.verify_final(state)
    comparison.verify_chunk_completion(state)
    assert state['summary']['pending'] == 0
    assert Counter(item['outcome'] for item in state['batch']['items']) == {'READY': 16, 'PARTIAL': 2, 'HELD': 2}


def run_case(jar, output, chunk, workers, scenario, repeat):
    directory = output/f'chunk-{chunk}-workers-{workers}-{scenario}-{repeat}'
    directory.mkdir()
    initial = baseline.reset_fixture()
    baseline.save(directory/'initial.json', initial)
    Source.calls, Source.active, Source.peak = [], 0, 0
    source = ThreadingHTTPServer(('127.0.0.1', 0), Source)
    thread = threading.Thread(target=source.serve_forever, daemon=True)
    thread.start()
    app = log = None
    try:
        app, log, server = baseline.start_app(jar, directory)
        source_url = f'http://127.0.0.1:{source.server_port}'
        run_id = uuid.uuid4()
        options = dict(extra_env={'REFRESH_EXPERIMENT_PACING': str(PACING)}, chunk_size=chunk, collection_workers=workers)
        first = comparison.phase(jar, directory, 'first', server, source_url, run_id, scenario, **options)
        result = dict(chunk_size=chunk, collection_workers=workers, scenario=scenario, repeat=repeat,
                      initial_hash=baseline.digest(initial), first=first)
        first_calls = len(Source.calls)
        if scenario == 'none':
            verify(first)
            final = comparison.phase(jar, directory, 'completed_rerun', server, source_url, run_id, **options)
            assert final['fetch_calls'] == final['snapshot_posts'] == final['auto_apply_posts'] == 0
            assert final['summary']['reusedCompletedExecution']
            result['completed_rerun'] = final
            assert len(Source.calls) == 20
        else:
            assert first['returncode'] == -9
            comparison.verify_chunk_interruption(first, scenario, chunk)
            result['fault'] = json.loads((directory/'first/crash.json').read_text())
            retained = {path.stem: json.loads(path.read_text())['request_digest']
                        for path in (directory/'work/spool').glob('*.json')}
            final = comparison.phase(jar, directory, 'restart', server, source_url, run_id, **options)
            result['restart'] = final
            assert final['summary']['recoveredOrphan']
            assert [execution['status'] for execution in final['batch']['executions']] == ['FAILED', 'COMPLETED']
            assert len({execution['job_instance_id'] for execution in final['batch']['executions']}) == 1
            for capture, digest in retained.items():
                assert json.loads((directory/'work/spool'/f'{capture}.json').read_text())['request_digest'] == digest
            assert first['batch']['items'] == [{**item, 'outcome': 'PENDING'} if item['ordinal'] >
                    ((8-1)//chunk)*chunk else item for item in final['batch']['items']]
            result['durable_at_kill'] = len(retained)
            result['extra_source_calls'] = len(Source.calls)-20
        verify(final)
        assert Source.peak <= min(chunk, workers)
        assert len({entry['place_id'] for entry in Source.calls}) == 20
        result.update(validated=True, first_source_calls=first_calls, source_calls_total=len(Source.calls),
                      peak_source_concurrency=Source.peak, final_serving_hash=final['database']['serving_hash'])
        baseline.save(directory/'result.json', result)
        return result
    finally:
        baseline.save(directory/'source-calls.json', Source.calls)
        if app is not None:
            app.terminate()
            try:
                app.wait(timeout=15)
            except subprocess.TimeoutExpired:
                app.kill(); app.wait()
        if log is not None:
            log.close()
        source.shutdown(); source.server_close(); thread.join(timeout=5)


def summarize(cases):
    result = []
    for chunk, workers in sorted({(case['chunk_size'], case['collection_workers']) for case in cases}):
        normals = [case for case in cases if case['chunk_size'] == chunk and
                   case['collection_workers'] == workers and case['scenario'] == 'none']
        if not normals:
            continue
        seconds = [case['first']['seconds'] for case in normals]
        jobs = [case['first']['summary']['seconds'] for case in normals]
        result.append(dict(chunk_size=chunk, collection_workers=workers, repeats=len(normals),
            median_seconds=statistics.median(seconds), min_seconds=min(seconds), max_seconds=max(seconds),
            median_job_seconds=statistics.median(jobs), stores_per_second=20/statistics.median(seconds),
            commits=normals[0]['first']['chunk_progress']['persisted_totals']['commit_count'],
            peak_source_concurrency=max(case['peak_source_concurrency'] for case in normals)))
    return result


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--repeats', type=int, choices=range(1, 6), default=3)
    parser.add_argument('--chunks', nargs='+', type=int, choices=(1, 5, 10), default=[1, 5, 10])
    parser.add_argument('--workers', nargs='+', type=int, choices=(1, 2, 4), default=[1, 2, 4])
    parser.add_argument('--scenarios', nargs='+', choices=('none', 'after_spool', 'after_apply'),
                        default=['none', 'after_spool', 'after_apply'])
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    info = baseline.guard()
    jar = baseline.ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    baseline.preserve_sources(output, jar)
    baseline.save(output/'input.json', baseline.FIXTURE)
    manifest = dict(created_at=datetime.now(timezone.utc).isoformat(), container=info,
        fixture_sha256=hashlib.sha256((baseline.HERE/'input.json').read_bytes()).hexdigest(),
        jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(), source_manifest='baseline-source/sha256.json',
        code_commit=baseline.command(['git','rev-parse','HEAD'], cwd=baseline.ROOT),
        platform=platform.platform(), java=baseline.command(['java','-version'], stderr=subprocess.STDOUT),
        source_latency_seconds=DELAY, loopback_pacing_seconds=PACING, normal_repeats=args.repeats,
        fault_repeats=1, fault_store_id=9000008, jvm_max_heap_mib=512, jvm_active_processors=2,
        limits=['20 synthetic stores; minimal serving schema; not production throughput',
                'End-to-end includes coordinator JVM/Python startup; excludes server startup/migration/seed',
                'Injected 200ms response delay + 50ms pacing; production pacing remains 1.5 seconds',
                'Parallel raw fetches may finish out of order; kill can refetch inputs not yet durable',
                'Writer and database checkpoint remain serial; no parallel DB writes or partitioned steps'])
    baseline.save(output/'manifest.json', manifest)
    with (output/'migrate.log').open('w') as log:
        subprocess.run(baseline.java_command(jar, 'sweetgirl.dataops.migration.DataopsMigrationMain'),
                       env=baseline.clean_env(), cwd=output, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
    combinations = [(chunk, workers) for chunk in args.chunks for workers in args.workers]
    schedule = []
    for repeat in range(1, args.repeats+1):
        order = combinations.copy(); random.Random(1081+repeat).shuffle(order)
        if 'none' in args.scenarios:
            schedule.extend((chunk, workers, 'none', repeat) for chunk, workers in order)
    for scenario in args.scenarios:
        if scenario != 'none':
            schedule.extend((chunk, workers, scenario, 1) for chunk, workers in combinations)
    baseline.save(output/'schedule.json', schedule)
    report = dict(manifest=manifest, cases=[])
    for chunk, workers, scenario, repeat in schedule:
        report['cases'].append(run_case(jar, output, chunk, workers, scenario, repeat))
        report['summary'] = summarize(report['cases'])
        baseline.save(output/'report.json', report)
    assert len({case['initial_hash'] for case in report['cases']}) == 1
    assert len({case['final_serving_hash'] for case in report['cases']}) == 1
    report['validated'] = True
    baseline.save(output/'report.json', report)
    print(json.dumps(report['summary']), flush=True)


if __name__ == '__main__':
    with os.fdopen(os.open(Path(tempfile.gettempdir())/'bbang-dataops-1081-25481.lock',
                          os.O_CREAT | os.O_RDWR, 0o600), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        run()
