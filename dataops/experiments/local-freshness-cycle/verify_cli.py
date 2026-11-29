"""Full dataops-cycle command against loopback fixtures, including refresh/recovery."""
import argparse
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
from http.server import ThreadingHTTPServer
import time

HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('cycle_experiment',HERE/'run.py')
experiment=importlib.util.module_from_spec(spec);spec.loader.exec_module(experiment)
baseline=experiment.baseline

def verify_after_apply_fault(destination):
    marker=json.loads((destination/'crash.json').read_text())
    assert marker['boundary']=='after_apply' and marker.get('receipt'),marker
    counts=marker['receipt'].get('automaticApply',{})
    assert all(type(counts.get(key)) is int and counts[key]>=0 for key in ('applied','alreadyApplied','failed','unknown')),marker
    assert counts['failed']==counts['unknown']==0 and counts['applied']+counts['alreadyApplied']>0,marker
    return marker


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();output=args.output.resolve();output.mkdir(parents=True,exist_ok=False)
    baseline.guard()
    jar=baseline.ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    with (output/'migrate.log').open('w') as log:
        subprocess.run(baseline.java_command(jar,'sweetgirl.dataops.migration.DataopsMigrationMain'),env=baseline.clean_env(),stdout=log,stderr=subprocess.STDOUT,check=True)
    report=[]
    for scenario in ('normal','after_apply'):
        directory=output/scenario;directory.mkdir();experiment.reset()
        source=ThreadingHTTPServer(('127.0.0.1',0),baseline.Source);baseline.Source.calls=[]
        thread=threading.Thread(target=source.serve_forever,daemon=True);thread.start()
        app=log=None
        try:
            app,log,server=baseline.start_app(jar,directory)
            env=baseline.clean_env();env.update(DATAOPS_BATCH_JAR=str(jar),DATAOPS_DB_HOST='127.0.0.1',DATAOPS_DB_PORT='25439',
                DATAOPS_DB_NAME='dataops',DATAOPS_DB_USER='dataops_worker',DATAOPS_CAPTURE_DIR=str(directory/'captures'),
                LOCAL_CYCLE_LOG_DIR=str(directory/'weekly'),REFRESH_EXPERIMENT_SOURCE=f'http://127.0.0.1:{source.server_port}')
            phases=[]
            for attempt in range(1,4 if scenario=='after_apply' else 3):
                destination=directory/f'attempt-{attempt}';destination.mkdir()
                env.update(REFRESH_EXPERIMENT_PHASE=str(destination),REFRESH_EXPERIMENT_FAULT=scenario if attempt==1 else 'none')
                command=[sys.executable,str(HERE/'driver_probe.py'),'run','--state-dir',str(directory/'state'),'--cycle-id','fixed',
                         '--max-items','20','--max-pages','5','--max-regions','1','--public-seconds','60','--server',server]
                started=time.perf_counter()
                with (destination/'cli.log').open('w') as stream:
                    result=subprocess.run(command,env=env,stdout=stream,stderr=subprocess.STDOUT,timeout=180)
                phase=dict(attempt=attempt,code=result.returncode,seconds=time.perf_counter()-started,metadata=experiment.metadata())
                phases.append(phase)
                if attempt==1 and scenario=='after_apply':
                    assert result.returncode==1,phase
                    assert baseline.measure_state()['capture_count']==8
                    phase['fault']=verify_after_apply_fault(destination)
                    progress=baseline.query('dataops', '''SELECT r.planned_count,
                        count(*) FILTER (WHERE i.outcome IN ('READY','PARTIAL','HELD')) AS committed
                        FROM refresh_run r JOIN refresh_run_item i USING(run_id) GROUP BY r.run_id''')
                    assert len(progress)==1,progress
                    phase['refresh_progress']=progress[0]
                else:
                    assert result.returncode==0,phase
                    measured=baseline.measure_state();baseline.verify_final({'database':measured,'returncode':result.returncode})
                    assert len(baseline.query('dataops','SELECT mgmt_no FROM new_store_candidate'))==2
                    assert baseline.query('dataops',"SELECT count(*) AS n FROM change_proposal WHERE target='store.status'")[0]['n']==1
                print(json.dumps(dict(scenario=scenario,attempt=attempt,code=result.returncode,seconds=phase['seconds'])),flush=True)
            journal=[json.loads(path.read_text()) for path in (directory/'weekly/runs').glob('*.json')]
            refresh=sorted([row for row in journal if row['command']=='freshness-refresh'],key=lambda row:row['started_at'])
            assert refresh[-1]['reused_completed_execution'] and refresh[-1]['items_current']['attempted']==0
            if scenario=='after_apply':
                resumed=refresh[-2];progress=phases[0]['refresh_progress']
                assert resumed['batch']['processingModel']=='CHUNK' and resumed['batch']['chunkSize']==5,resumed
                assert progress['committed']==5,progress
                assert resumed['items_current']['attempted']==progress['planned_count']-progress['committed'],resumed
            assert len(baseline.Source.calls)==20
            report.append(dict(scenario=scenario,phases=phases,source_calls=len(baseline.Source.calls),
                latest_metrics=refresh[-1]['items'],resumed_items=refresh[-2].get('items_current'),validated=True))
            baseline.save(output/'report.json',report)
        finally:
            if app is not None:
                app.terminate()
                try: app.wait(timeout=15)
                except subprocess.TimeoutExpired: app.kill();app.wait()
            if log is not None: log.close()
            source.shutdown();source.server_close();thread.join(timeout=5)

if __name__=='__main__':
    with os.fdopen(os.open(Path(tempfile.gettempdir())/'bbang-dataops-v01-25439.lock',os.O_CREAT|os.O_RDWR,0o600),'w') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        main()
