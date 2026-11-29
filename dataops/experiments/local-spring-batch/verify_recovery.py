"""Local-only expiry, renewal response loss, and real admin/plan races. Never use production DBs."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import fcntl
from http.server import ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import requests

HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('comparison',HERE/'compare.py')
comparison=importlib.util.module_from_spec(spec);spec.loader.exec_module(comparison)
baseline=comparison.baseline


def execute(sql,params=()):
    with closing(baseline.connect('dataops')) as connection,connection:
        with connection.cursor() as cursor: cursor.execute(sql,params)


def wait_lock(predicate):
    deadline=time.monotonic()+10
    while time.monotonic()<deadline:
        if baseline.query('dataops',predicate)[0]['n']: return
        time.sleep(.02)
    raise AssertionError('Expected transaction did not reach lock boundary')


def gated_trigger(condition):
    execute(f"""CREATE OR REPLACE FUNCTION experiment_reservation_gate() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN IF {condition} THEN PERFORM pg_advisory_xact_lock(1072,7); END IF; RETURN NEW; END $$;
        CREATE TRIGGER experiment_reservation_gate AFTER UPDATE ON store_sync_state
        FOR EACH ROW EXECUTE FUNCTION experiment_reservation_gate()""")


def clear_trigger():
    execute('DROP TRIGGER IF EXISTS experiment_reservation_gate ON store_sync_state; DROP FUNCTION IF EXISTS experiment_reservation_gate()')


def run_case(jar,output,scenario):
    directory=output/scenario;directory.mkdir();baseline.reset_fixture()
    source=ThreadingHTTPServer(('127.0.0.1',0),baseline.Source);baseline.Source.calls=[]
    source_thread=threading.Thread(target=source.serve_forever,daemon=True);source_thread.start()
    app=log=None; phases=[]
    try:
        app,log,server=baseline.start_app(jar,directory)
        headers={'X-Dataops-Key':baseline.API_KEY};source_url=f'http://127.0.0.1:{source.server_port}'
        run_id=uuid.uuid4()
        if scenario=='expired_after_spool':
            # Hold the real planner's reservation UPDATE before commit; admin park must wait and reject.
            gated_trigger("NEW.store_id=9000001 AND NEW.refresh_run_id IS NOT NULL")
            with closing(baseline.connect('dataops')) as gate,ThreadPoolExecutor(max_workers=2) as pool:
                with gate.cursor() as cursor: cursor.execute('SELECT pg_advisory_lock(1072,7)')
                planned=pool.submit(comparison.phase,jar,directory,'first',server,source_url,run_id,'after_spool',
                    {'REFRESH_EXPERIMENT_EXPIRE_CAPTURE':'1'})
                wait_lock("SELECT count(*) AS n FROM pg_locks WHERE locktype='advisory' AND classid=1072 AND objid=7 AND NOT granted")
                state_id=baseline.query('dataops','SELECT id FROM store_sync_state WHERE store_id=9000001')[0]['id']
                parked=pool.submit(requests.patch,f'{server}/api/sync-states/{state_id}/park',headers=headers,timeout=20)
                try:
                    wait_lock("SELECT count(*) AS n FROM pg_stat_activity WHERE wait_event='transactionid' AND position('store_sync_state' in query)>0")
                finally:
                    with gate.cursor() as cursor: cursor.execute('SELECT pg_advisory_unlock(1072,7)')
                response=parked.result(timeout=10); assert response.status_code==409,response.text
                phases.append(planned.result(timeout=180))
            clear_trigger()
        else:
            phases.append(comparison.phase(jar,directory,'first',server,source_url,run_id,'after_spool',
                {'REFRESH_EXPERIMENT_EXPIRE_CAPTURE':'1'}))
        assert phases[0]['returncode']==-9
        comparison.verify_chunk_interruption(phases[0],'after_spool',chunk_size=5)
        state_id=baseline.query('dataops','SELECT id FROM store_sync_state WHERE store_id=9000008')[0]['id']
        assert requests.patch(f'{server}/api/sync-states/{state_id}/park',headers=headers,timeout=10).status_code==409
        assert requests.post(f'{server}/api/sync-states/{state_id}/failure',headers=headers,timeout=10).status_code==409
        if scenario=='renew_commit':
            interrupted=comparison.phase(jar,directory,'renew_interrupted',server,source_url,run_id,'renew_commit')
            phases.append(interrupted);assert interrupted['returncode']==-9
            request=json.loads((directory/'work/renew-request.json').read_text())
            url=f"{server}/api/refresh-runs/{run_id}/items/{request['ordinal']}/renew-expired"
            response=requests.post(url,headers=headers,json={key:request[key] for key in ('captureId','attemptSeq','receipt')},timeout=10)
            response.raise_for_status();assert response.json()['data']['replayed']
            committed=baseline.query('dataops','SELECT replacement_capture_id FROM refresh_run_attempt')[0]['replacement_capture_id']
            assert response.json()['data']['captureId']==str(committed)
        final=comparison.phase(jar,directory,'resumed',server,source_url,run_id)
        phases.append(final)
        assert final['returncode']==0 and final['summary']['pending']==0 and final['summary']['planned_count']==20
        comparison.verify_chunk_completion(final)
        assert final['database']['capture_count']==21 and final['database']['effect_count']==34
        assert not final['database']['mismatches'] and not final['database']['missing_capture_store_ids']
        assert final['database']['duplicate_effect_count']==0
        assert final['summary']['items']['expired_observation_renewals']==1
        assert len(baseline.Source.calls)==21 and len({row['place_id'] for row in baseline.Source.calls})==20
        history=baseline.query('dataops','SELECT * FROM refresh_run_attempt')
        assert len(history)==1
        current=baseline.query('dataops','SELECT * FROM refresh_run_item WHERE store_id=9000008')[0]
        assert str(current['capture_id'])==str(history[0]['replacement_capture_id']) and current['attempt_seq']==2
        assert baseline.query('dataops','SELECT count(*) AS n FROM store_sync_state WHERE refresh_run_id IS NOT NULL')[0]['n']==0
        replay=comparison.phase(jar,directory,'completed_replay',server,source_url,run_id);phases.append(replay)
        assert replay['returncode']==0 and replay['fetch_calls']==0 and replay['snapshot_posts']==0
        assert replay['database']['effect_count']==34
        comparison.verify_chunk_completion(replay)
        contexts=[json.loads(line)['targets'] for line in (directory/'resumed/context-preparations.jsonl').read_text().splitlines()]
        assert len(contexts[0])==15,contexts
        if scenario=='expired_after_spool':
            expected=[dict(storeId=current['store_id'],source='NAVER',externalId=current['external_id'],
                           observationId=str(current['capture_id']))]
            assert contexts[1:]==[expected],contexts
        else:
            assert len(contexts)==1,contexts
            assert sum(target['observationId']==str(current['capture_id']) for target in contexts[0])==1,contexts
        result=dict(scenario=scenario,phases=phases,history=history,context_preparations=contexts,validated=True)
        baseline.save(directory/'result.json',result)
        return result
    finally:
        clear_trigger()
        if app is not None:
            app.terminate()
            try:app.wait(timeout=15)
            except subprocess.TimeoutExpired:app.kill();app.wait()
        if log is not None:log.close()
        source.shutdown();source.server_close();source_thread.join(timeout=5)


def park_first(jar,output):
    directory=output/'park_first';directory.mkdir();baseline.reset_fixture()
    app=log=None
    try:
        app,log,server=baseline.start_app(jar,directory)
        state_id=baseline.query('dataops','SELECT id FROM store_sync_state WHERE store_id=9000020')[0]['id']
        gated_trigger("NEW.store_id=9000020 AND NEW.state='PARKED'")
        with closing(baseline.connect('dataops')) as gate,ThreadPoolExecutor(max_workers=1) as pool:
            with gate.cursor() as cursor:cursor.execute('SELECT pg_advisory_lock(1072,7)')
            parked=pool.submit(requests.patch,f'{server}/api/sync-states/{state_id}/park',headers={'X-Dataops-Key':baseline.API_KEY},timeout=20)
            try:
                wait_lock("SELECT count(*) AS n FROM pg_locks WHERE locktype='advisory' AND classid=1072 AND objid=7 AND NOT granted")
                args=baseline.java_command(jar,'sweetgirl.dataops.refresh.RefreshBatchMain')+[
                    '--run-id',str(uuid.uuid4()),'--limit','1','--store-ids','9000020','--server',server,
                    '--work-dir',str(directory/'work'),'--worker',str(baseline.ROOT/'dataops/scripts/refresh_item.py')]
                with (directory/'coordinator.log').open('w') as log_output:
                    result=subprocess.run(args,env=baseline.clean_env(),stdout=log_output,stderr=subprocess.STDOUT,timeout=10)
                assert result.returncode==1
            finally:
                with gate.cursor() as cursor:cursor.execute('SELECT pg_advisory_unlock(1072,7)')
            response=parked.result(timeout=10);assert response.status_code==200,response.text
        row=baseline.query('dataops',f'SELECT state,refresh_run_id FROM store_sync_state WHERE id={state_id}')[0]
        assert row['state']=='PARKED' and row['refresh_run_id'] is None
        assert baseline.query('dataops','SELECT count(*) AS n FROM refresh_run_item')[0]['n']==0
        return dict(scenario='park_first',validated=True,state=row)
    finally:
        clear_trigger()
        if app is not None:app.terminate();app.wait(timeout=15)
        if log is not None:log.close()


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();output=args.output.resolve();output.mkdir(parents=True,exist_ok=False)
    baseline.guard();jar=baseline.ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    with (output/'migrate.log').open('w') as log:
        subprocess.run(baseline.java_command(jar,'sweetgirl.dataops.migration.DataopsMigrationMain'),env=baseline.clean_env(),stdout=log,stderr=subprocess.STDOUT,check=True)
    baseline.preserve_sources(output,jar)
    report=[]
    for scenario in ('expired_after_spool','renew_commit'):
        report.append(run_case(jar,output,scenario));baseline.save(output/'report.json',report)
    report.append(park_first(jar,output));baseline.save(output/'report.json',report)
    print(json.dumps({'validated':True,'scenarios':len(report)}),flush=True)


if __name__=='__main__':
    with os.fdopen(os.open(Path(tempfile.gettempdir())/'bbang-dataops-v01-25439.lock',os.O_CREAT|os.O_RDWR,0o600),'w') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);main()
