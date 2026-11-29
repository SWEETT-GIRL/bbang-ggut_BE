"""Thin launcher: calendars/journals stay in Python, stage ownership lives in Spring Batch."""
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import uuid
from batch_execution import atomic_json, CURRENT_RUN

SCRIPTS = Path(__file__).resolve().parent


def java_command(main):
    jar = Path(os.environ.get('DATAOPS_BATCH_JAR', SCRIPTS.parents[1] / 'batch.jar'))
    if not jar.is_file():
        raise ValueError('Spring Batch JAR missing; set DATAOPS_BATCH_JAR for local execution')
    # A coordinator shares the container with the API JVM and browser workers.
    return ['java', '-Xms32m', '-Xmx192m', '-XX:ActiveProcessorCount=2', '-Duser.timezone=Asia/Seoul',
            '-Dloader.main=' + main, '-cp', str(jar.resolve()), 'org.springframework.boot.loader.launch.PropertiesLauncher']


def invoke(command, env, root):
    execution = CURRENT_RUN.get()
    lock_fd = execution.lock_fd if execution else None
    with (root / 'coordinator.log').open('a') as output:
        child = subprocess.Popen(command, env=env, stdout=output, stderr=subprocess.STDOUT,
                                 start_new_session=True, pass_fds=(lock_fd,) if lock_fd is not None else ())
        try:
            return child.wait()
        finally:
            if child.poll() is None:
                os.killpg(child.pid, signal.SIGTERM)
                try:
                    child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    os.killpg(child.pid, signal.SIGKILL)
                    child.wait()


def execute(track, root, scope, stages, env):
    root = root.resolve()
    root.mkdir(parents=True, exist_ok=True)
    manifest = root / 'batch-plan.json'
    atomic_json(manifest, {'track': track, 'root': str(root), 'scope': scope, 'stages': [
        {**stage, 'arguments': [str(value) for value in stage['arguments']]} for stage in stages]})
    run_id = str(uuid.uuid5(uuid.NAMESPACE_URL, 'dataops-cycle:' + str(root)))
    command = java_command('sweetgirl.dataops.refresh.CycleBatchMain') + [str(manifest), run_id,
        sys.executable, str(SCRIPTS / 'cycle_stage.py'), str(os.getpid())]
    code = invoke(command, env, root)
    execution = CURRENT_RUN.get()
    if execution:
        execution.record['engine'] = 'spring-batch'
        execution.record['batch_run_id'] = run_id
        summary = root / 'batch-summary.json'
        if summary.exists():
            execution.record['batch'] = json.loads(summary.read_text())
            execution.record['steps'] = execution.record['batch'].get('steps',[])
            execution.record['reused_completed_execution'] = code == 0 and execution.record['batch'].get('reusedCompletedExecution', False)
        execution.persist()
    return code


def baseline(root, datasets, max_pages, max_seconds):
    from cloud_seed import allowed_files
    root = root.resolve()
    scope = {'datasets': sorted(set(datasets)), 'identity_policy': 'exact-name-full-building-unique-v1'}
    stages = [dict(name='baseline', script='cloud_baseline.py', arguments=['--root', root,
        '--datasets', *datasets, '--max-pages', max_pages, '--max-seconds', max_seconds],
        outputs=['manifest.json', 'identity-summary.json', *allowed_files(datasets)], depends=[])]
    return execute('baseline', root, scope, stages, dict(os.environ))


def refresh(root, args, env):
    from capture_spool import CaptureSpool
    from hold_recovery import HoldRecovery
    import time
    if env.get('DATAOPS_AUTO_APPLY_ENABLED') != 'true':
        raise ValueError('Spring Batch refresh requires explicitly enabled automatic apply')
    root = root.resolve()
    work = root / 'spring-refresh'
    work.mkdir(parents=True, exist_ok=True)
    spool = CaptureSpool()
    summary = work / 'summary.json'
    run_id = str(uuid.uuid5(uuid.NAMESPACE_URL, 'dataops-refresh:' + str(root)))
    command = java_command('sweetgirl.dataops.refresh.RefreshBatchMain') + [
        '--run-id', run_id, '--limit', str(args.max_items), '--server', args.server,
        '--work-dir', str(work), '--python', sys.executable, '--worker', str(SCRIPTS/'refresh_item.py'),
        '--spool-dir', str(spool.root.resolve()), '--max-seconds', str(args.crawl_hours*3600),
        '--recovery-worker', str(SCRIPTS/'refresh_recovery.py'),
        '--chunk-size', str(getattr(args, 'chunk_size', 5)),
        '--collection-workers', str(getattr(args, 'collection_workers', 1))]
    if getattr(args, 'store_ids', None): command.extend(['--store-ids', ','.join(map(str, sorted(set(args.store_ids))))])
    started = time.time()
    code = invoke(command, {**env, 'DATAOPS_LAUNCHER_PID':str(os.getpid())}, root)
    if not summary.exists() or summary.stat().st_mtime < started:
        if code == 0: raise ValueError('refresh did not write this attempt summary')
        return code
    result = json.loads(summary.read_text())
    items = result['items']
    if items.get('failed') or result.get('jobStatus') != 'COMPLETED': code = code or 1
    current = result['itemsCurrent']
    recovered = work/'recovery-summary.json'
    if recovered.exists() and recovered.stat().st_mtime >= started:
        for key,value in json.loads(recovered.read_text()).items():
            if key in current: current[key] += value
            if key.startswith('recovery_'): items[key] = value
    with spool.exclusive():
        latest_sources = HoldRecovery(spool,time.time()).counts()
        items.update(latest_sources)
        current.update(latest_sources)  # Slack source/hold fields are current state, not attempt deltas.
    atomic_json(root/'refresh-summary.json',items)
    execution = CURRENT_RUN.get()
    if execution:
        execution.record.update(engine='spring-batch', batch_run_id=run_id, batch=result, items_current=current,
                                reused_completed_execution=code == 0 and result.get('reusedCompletedExecution',False))
        execution.record['steps'] = result.get('steps',[])
        execution.persist()
    return code
