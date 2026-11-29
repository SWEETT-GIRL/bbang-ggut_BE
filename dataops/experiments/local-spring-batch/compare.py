"""Controlled legacy/Spring Batch comparison. Reuses the pinned V0.1 fixture and DB guards."""
import argparse
from collections import Counter
import fcntl
import hashlib
from http.server import ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('legacy_baseline', HERE.parent/'local-baseline/run.py')
baseline = importlib.util.module_from_spec(spec); spec.loader.exec_module(baseline)
COUNTERS = ('read_count', 'write_count', 'commit_count', 'rollback_count', 'filter_count',
            'read_skip_count', 'process_skip_count', 'write_skip_count')
FAULT_ORDINAL = 8


def metadata():
    return dict(
        runs=baseline.query('dataops','SELECT run_id,planned_count,status FROM refresh_run ORDER BY created_at'),
        items=baseline.query('dataops','SELECT run_id,ordinal,store_id,capture_id,attempt_seq,outcome FROM refresh_run_item ORDER BY run_id,ordinal'),
        executions=baseline.query('dataops','SELECT job_instance_id,job_execution_id,status,exit_code FROM batch_job_execution ORDER BY job_execution_id'),
        steps=baseline.query('dataops','SELECT step_execution_id,job_execution_id,step_name,status,exit_code,'
                             + ','.join(COUNTERS) + ' FROM batch_step_execution ORDER BY step_execution_id'),
        contexts=baseline.query('dataops','SELECT step_execution_id,short_context,serialized_context FROM batch_step_execution_context ORDER BY step_execution_id'))


def chunk_progress(batch, run_id):
    """메타데이터에 확정된 진행만 집계한다. SIGKILL 직전 시도 건수와는 다르다."""
    if not batch['executions']:
        return None
    latest = batch['executions'][-1]
    execution_ids = {row['job_execution_id'] for row in batch['executions']
                     if row['job_instance_id'] == latest['job_instance_id']}
    steps = [row for row in batch['steps']
             if row['job_execution_id'] in execution_ids and row['step_name'] == 'refresh-items']
    step_ids = {row['step_execution_id'] for row in steps}
    items = [row for row in batch['items'] if str(row['run_id']) == str(run_id)]
    return dict(job_instance_id=latest['job_instance_id'], execution_ids=sorted(execution_ids), steps=steps,
                persisted_totals={counter: sum(row[counter] for row in steps) for counter in COUNTERS},
                committed_work_items=sum(row['outcome'] in ('READY', 'PARTIAL', 'HELD') for row in items),
                contexts=[row for row in batch['contexts'] if row['step_execution_id'] in step_ids])


def verify_chunk_completion(state, planned_count=20):
    summary = state['summary']
    assert summary['processingModel'] == 'CHUNK', 'Expected the CHUNK Reader/Processor/Writer path'
    totals = state['chunk_progress']['persisted_totals']
    assert totals['read_count'] == planned_count, totals
    assert totals['write_count'] == planned_count, totals
    assert all(totals[counter] == 0 for counter in ('filter_count', 'read_skip_count', 'process_skip_count', 'write_skip_count')), totals
    assert state['chunk_progress']['committed_work_items'] == planned_count
    step = next(row for row in summary['steps'] if row['name'] == 'refresh-items')
    assert step['checkpoint_ordinal'] == planned_count, step


def verify_chunk_interruption(state, scenario, chunk_size):
    committed = ((FAULT_ORDINAL - 1) // chunk_size) * chunk_size
    totals = state['chunk_progress']['persisted_totals']
    assert totals['read_count'] == committed and totals['write_count'] == committed, totals
    assert state['chunk_progress']['committed_work_items'] == committed
    # Processor는 청크 원본을 먼저 모은다. 같은 8번 원본 경계여도 레거시와 반영 건수는 다르다.
    expected_captures = committed if scenario == 'after_spool' else FAULT_ORDINAL
    assert state['database']['capture_count'] == expected_captures, state['database']['capture_count']


def phase(jar,directory,name,server,source,run_id,fault='none',extra_env=None,chunk_size=5,collection_workers=1):
    destination=directory/name; destination.mkdir()
    work=directory/'work'
    env=baseline.clean_env()
    env.update(REFRESH_EXPERIMENT_SOURCE=source, REFRESH_EXPERIMENT_PHASE=str(destination), REFRESH_EXPERIMENT_FAULT=fault)
    env.update(extra_env or {})
    args=baseline.java_command(jar,'sweetgirl.dataops.refresh.RefreshBatchMain')+[
        '--run-id',str(run_id),'--limit','20','--server',server,'--work-dir',str(work),
        '--python',sys.executable,'--worker',str(HERE/'worker_probe.py'),'--chunk-size',str(chunk_size),
        '--collection-workers',str(collection_workers)]
    started=time.perf_counter(); wall=time.time()
    with (directory/(name+'.log')).open('w') as log:
        result=subprocess.run(args,env=env,cwd=directory,stdout=log,stderr=subprocess.STDOUT,timeout=180)
    seconds=time.perf_counter()-started; wall_seconds=time.time()-wall
    assert abs(seconds-wall_seconds)<2,'Clock discontinuity'
    # Child watcher finishes in <=50ms normally. Waiting is outside measured coordinator runtime.
    if result.returncode == -9:
        marker=json.loads((destination/'crash.json').read_text())
        children = {marker['child_pid']}
        if (destination/'children.jsonl').exists():
            children.update(json.loads(line)['pid'] for line in (destination/'children.jsonl').read_text().splitlines())
        for child in children:
            deadline=time.monotonic()+5
            while time.monotonic()<deadline:
                process=subprocess.run(['ps','-o','stat=','-p',str(child)],capture_output=True,text=True)
                if process.returncode != 0 or process.stdout.strip().startswith('Z'): break
                time.sleep(0.05)
            else: raise AssertionError('Orphan child survived coordinator death')
    events=[json.loads(line) for line in (destination/'http.jsonl').read_text().splitlines()] if (destination/'http.jsonl').exists() else []
    summary=json.loads((work/'summary.json').read_text()) if result.returncode==0 else None
    if summary is not None:
        assert summary['chunkSize']==chunk_size, 'Measured chunk size differs from requested comparison'
        assert summary['collectionWorkers']==collection_workers
    batch=metadata()
    state=dict(seconds=seconds,wall_seconds=wall_seconds,returncode=result.returncode,summary=summary,
        fetch_calls=sum('/restaurant/' in e['path'] for e in events),snapshot_posts=sum(e['path']=='/api/snapshots' for e in events),
        auto_apply_posts=sum(e['method']=='POST' and e['path'].endswith('/auto-apply') for e in events),http_calls=len(events),
        spool_states=dict(Counter(json.loads(p.read_text())['state'] for p in (work/'spool').glob('*.json'))),
        database=baseline.measure_state(),batch=batch,chunk_progress=chunk_progress(batch,run_id))
    baseline.save(directory/(name+'-state.json'),state)
    print(json.dumps(dict(case=directory.name,phase=name,seconds=round(seconds,3),exit=result.returncode,
        captures=state['database']['capture_count'],effects=state['database']['effect_count'],
        missing=state['database']['missing_capture_store_ids'])),flush=True)
    return state


def v1_case(jar,output,scenario,repeat,chunk_size=5):
    directory=output/f'{scenario}-{repeat}'; directory.mkdir()
    initial=baseline.reset_fixture(); baseline.save(directory/'initial.json',initial)
    source=ThreadingHTTPServer(('127.0.0.1',0),baseline.Source); baseline.Source.calls=[]
    thread=threading.Thread(target=source.serve_forever,daemon=True); thread.start()
    app=log=None
    try:
        app,log,server=baseline.start_app(jar,directory)
        source_url=f'http://127.0.0.1:{source.server_port}'
        run_id=uuid.uuid4()
        first=phase(jar,directory,'first',server,source_url,run_id,scenario,chunk_size=chunk_size)
        result=dict(scenario=scenario,repeat=repeat,chunk_size=chunk_size,initial_hash=baseline.digest(initial),first=first)
        if scenario=='none':
            baseline.verify_final(first)
            verify_chunk_completion(first)
            rerun=phase(jar,directory,'no_due_rerun',server,source_url,run_id,chunk_size=chunk_size)
            baseline.verify_final(rerun)
            assert rerun['fetch_calls']==0 and rerun['snapshot_posts']==0
            fresh_id=uuid.uuid4()
            empty=phase(jar,directory,'new_run_no_due',server,source_url,fresh_id,chunk_size=chunk_size)
            assert empty['returncode']==0 and empty['summary']['planned_count']==0 and empty['summary']['actual_count']==0
            assert empty['fetch_calls']==0 and empty['snapshot_posts']==0 and empty['auto_apply_posts']==0
            assert not [row for row in baseline.query('dataops',f"SELECT ordinal FROM refresh_run_item WHERE run_id='{fresh_id}'")]
            baseline.verify_final(empty)
            verify_chunk_completion(empty,0)
            result['new_run_no_due']=empty
            result['no_due_rerun']=rerun; final=rerun
        else:
            assert first['returncode']==-9
            verify_chunk_interruption(first,scenario,chunk_size)
            assert first['batch']['executions'][-1]['status']=='STARTED'
            result['fault']=json.loads((directory/'first/crash.json').read_text())
            final=phase(jar,directory,'immediate_restart',server,source_url,run_id,chunk_size=chunk_size)
            result['immediate_restart']=final
            baseline.verify_final(final)
            assert final['summary']['recoveredOrphan']
            assert [e['status'] for e in final['batch']['executions']]==['FAILED','COMPLETED']
            assert len({e['job_instance_id'] for e in final['batch']['executions']})==1
            events=[json.loads(line) for line in (directory/'immediate_restart/http.jsonl').read_text().splitlines()]
            assert sum(e.get('capture_id')==result['fault']['capture_id'] for e in events)==1
        assert final['summary']['planned_count']==20 and final['summary']['pending']==0
        verify_chunk_completion(final)
        assert final['batch']['runs'][0]['status']=='COMPLETED_WITH_HOLDS'
        assert Counter(item['outcome'] for item in final['batch']['items'])=={'READY':16,'PARTIAL':2,'HELD':2}
        calls=baseline.Source.calls
        assert len(calls)==len({c['place_id'] for c in calls})==20
        assert max(abs(c['clock_skew_seconds']) for c in calls)<2
        result.update(source_calls_total=len(calls),unique_source_places=20,validated=True)
        baseline.save(directory/'result.json',result)
        return result
    finally:
        baseline.save(directory/'source-calls.json',baseline.Source.calls)
        if app is not None:
            app.terminate()
            try:app.wait(timeout=15)
            except subprocess.TimeoutExpired:app.kill();app.wait()
        if log is not None:log.close()
        source.shutdown();source.server_close();thread.join(timeout=5)


def frozen_worker(root, manifest):
    worker = (root/'baseline-source/dataops/experiments/local-baseline/worker.py').resolve()
    source = worker.parents[3]/'dataops/scripts/sync_worker.py'
    assert hashlib.sha256(worker.read_bytes()).hexdigest() == manifest['harness_hashes']['worker.py'], 'Frozen harness changed'
    assert hashlib.sha256(source.read_bytes()).hexdigest() == manifest['worker_sha256'], 'Frozen worker changed'
    return worker


def current_source_evidence(output, jar):
    snapshot = output/'baseline-source'
    manifest_path = snapshot/'sha256.json'
    hashes = json.loads(manifest_path.read_text())
    required = [jar, *baseline.ROOT.glob('batch/src/main/java/sweetgirl/dataops/refresh/*.java'),
                *baseline.ROOT.glob('dataops/scripts/*.py'),
                *baseline.ROOT.glob('dataops/experiments/local-spring-batch/*.py')]
    for source in required:
        relative = str(source.relative_to(baseline.ROOT))
        expected = hashlib.sha256(source.read_bytes()).hexdigest()
        assert hashes.get(relative) == expected, 'Measured source missing or changed: ' + relative
        assert hashlib.sha256((snapshot/relative).read_bytes()).hexdigest() == expected, 'Saved source changed: ' + relative
    return dict(path='baseline-source/sha256.json', sha256=hashlib.sha256(manifest_path.read_bytes()).hexdigest(),
                file_count=len(hashes), required_file_count=len(required))


def phase_observations(state):
    database = state['database']
    observed = dict(fetch_calls=state['fetch_calls'], snapshot_posts=state['snapshot_posts'],
                    auto_apply_posts=state['auto_apply_posts'], capture_count=database['capture_count'],
                    effect_count=database['effect_count'], missing_store_count=len(database['missing_capture_store_ids']),
                    duplicate_effect_count=database['duplicate_effect_count'], mismatch_count=len(database['mismatches']))
    progress = state.get('chunk_progress')
    if progress is not None:
        observed.update({'persisted_' + name: value for name, value in progress['persisted_totals'].items()})
        observed['committed_work_items'] = progress['committed_work_items']
    return observed


def phase_statistics(states):
    seconds = [state['seconds'] for state in states]
    observations = [phase_observations(state) for state in states]
    keys = set.intersection(*(set(row) for row in observations))
    metrics = {}
    for name in sorted(keys):
        values = [row[name] for row in observations]
        metrics[name] = dict(median=statistics.median(values), minimum=min(values), maximum=max(values))
    return dict(n=len(states),median_seconds=statistics.median(seconds),min_seconds=min(seconds),
                max_seconds=max(seconds),observed=metrics)


def positive_chunk_size(value):
    parsed = int(value)
    if parsed < 1 or parsed > 100:
        raise argparse.ArgumentTypeError('chunk size must be between 1 and 100')
    return parsed


def run():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--baseline',type=Path,required=True,help='Frozen V0.1 artifact directory including baseline-source')
    parser.add_argument('--repeats',type=int,choices=range(1,6),default=3)
    parser.add_argument('--scenarios',nargs='+',choices=['none','after_spool','after_apply'],default=['none','after_spool','after_apply'])
    parser.add_argument('--versions',nargs='+',choices=['v01','v1'],default=['v01','v1'])
    parser.add_argument('--chunk-size',type=positive_chunk_size,default=5,
                        help='V1 transaction/checkpoint interval (legacy claim window remains 5)')
    args=parser.parse_args(); output=args.output.resolve(); output.mkdir(parents=True,exist_ok=False)
    baseline.guard()
    old_manifest=json.loads((args.baseline/'manifest.json').read_text())
    old_jar=(args.baseline/'baseline-source/batch/build/libs/batch-0.0.1-SNAPSHOT.jar').resolve()
    jar=baseline.ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    assert hashlib.sha256(old_jar.read_bytes()).hexdigest()==old_manifest['jar_sha256']
    legacy_worker = frozen_worker(args.baseline,old_manifest)
    assert hashlib.sha256((baseline.HERE/'input.json').read_bytes()).hexdigest()==old_manifest['fixture_sha256']
    with (output/'migrate.log').open('w') as log:
        subprocess.run(baseline.java_command(jar,'sweetgirl.dataops.migration.DataopsMigrationMain'),env=baseline.clean_env(),cwd=output,
            stdout=log,stderr=subprocess.STDOUT,check=True,timeout=120)
    for version in args.versions:(output/version).mkdir()
    baseline.preserve_sources(output,jar)
    report=dict(manifest=dict(baseline_manifest=old_manifest,v1_jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
        v1_source_evidence=current_source_evidence(output,jar),
        code_commit=baseline.command(['git','rev-parse','HEAD'],cwd=baseline.ROOT),
        code_diff_sha256=hashlib.sha256(baseline.command(['git','diff'],cwd=baseline.ROOT).encode()).hexdigest(),
        coordinator_timing='Full Python process for V0.1 / full JVM process for V1; DataOps server boot excluded in both',
        fault='Coordinator SIGKILL at retained-raw / applied-before-ACK; V1 production parent watcher exits child',
        claim_window=5,v1_chunk_size=args.chunk_size,request_interval_seconds=1.5,repeats=args.repeats,
        counter_semantics='Batch counters are persisted chunk progress, not all attempted work. SIGKILL may leave rollback_count unchanged.',
        fault_store_id=9000008,
        boundary_semantics='Same store and raw-retained / applied-before-ACK boundary; V1 reads/collects a chunk before writing, so in-flight progress differs.',
        container=baseline.guard()),cases=[])
    baseline.save(output/'manifest.json',report['manifest'])
    for repeat in range(1,args.repeats+1):
        for scenario in args.scenarios:
            for version in args.versions:
                case=baseline.run_case(old_jar,output/version,scenario,repeat,worker_path=legacy_worker,
                    worker_sha256=old_manifest['worker_sha256']) if version=='v01' else v1_case(jar,output/version,scenario,repeat,args.chunk_size)
                case['version']=version; report['cases'].append(case);baseline.save(output/'report.json',report)
    assert len({c['initial_hash'] for c in report['cases']})==1
    report['summary']={}
    for version in args.versions:
        report['summary'][version]={}
        for scenario in args.scenarios:
            cases=[c for c in report['cases'] if c['version']==version and c['scenario']==scenario]
            summary={}
            for phase_name in ['first','immediate_restart','after_lease_expiry','no_due_rerun','new_run_no_due']:
                states=[c[phase_name] for c in cases if phase_name in c]
                if states:summary[phase_name]=phase_statistics(states)
            report['summary'][version][scenario]=summary
    report['validated']=True;baseline.save(output/'report.json',report)
    print(json.dumps(report['summary']),flush=True)


if __name__=='__main__':
    with os.fdopen(os.open(Path(tempfile.gettempdir())/'bbang-dataops-v01-25439.lock',os.O_CREAT|os.O_RDWR,0o600),'w') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        run()
