"""Actual Spring Batch + PostgreSQL + Python business stages, with fixed external responses."""
import argparse
from contextlib import closing
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace
import uuid

SCENARIOS = ['normal','baseline_page','public_page','candidate_commit','closure_commit',
             'search_tail','discovery_commit','partial_pull','blocked_verify','closure_unknown','zero_discovery']

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
spec = importlib.util.spec_from_file_location('baseline', HERE.parent/'local-baseline/run.py')
baseline = importlib.util.module_from_spec(spec); spec.loader.exec_module(baseline)
sys.path.insert(0,str(ROOT/'dataops/scripts'))
import freshness_cycle
from cloud_seed import validate, allowed_files


def metadata():
    return baseline.query('dataops', '''SELECT i.job_instance_id,i.job_name,e.job_execution_id,e.status,e.exit_code
        FROM batch_job_instance i JOIN batch_job_execution e USING(job_instance_id) ORDER BY e.job_execution_id''')


def stage_state():
    return baseline.query('dataops', 'SELECT name,exit_code FROM freshness_batch_stage ORDER BY run_id,name')


def reset():
    baseline.reset_fixture()
    with closing(baseline.connect('soboro')) as conn, conn, conn.cursor() as cursor:
        for sid,name in [(103,'로컬폐업빵집'),(104,'로컬충돌빵집')]:
            cursor.execute('''INSERT INTO store(id,name,address,status,naver_place_id,region_1st,region_2nd,region_3rd)
                VALUES(%s,%s,%s,'ACTIVE',%s,'서울특별시','마포구','연남동')''',
                (sid,name,f'서울특별시 마포구 성미산로 {sid}',str(9900900+sid)))
    return baseline.digest(baseline.serving_state())


def wait_worker_stopped(worker, seconds=5):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        process = subprocess.run(['ps','-o','stat=','-p',str(worker)],capture_output=True,text=True)
        if process.returncode != 0 or process.stdout.strip().startswith('Z'): return
        time.sleep(0.05)
    raise AssertionError('Orphan stage worker remains alive')


def verify_closure_proposal(proposals):
    assert len(proposals)==1 and proposals[0]['store_id']==103 and proposals[0]['status']=='PENDING',proposals
    value=proposals[0]['new_value']
    assert value['status']=='DELETED' and value['mgmtNo']=='CLOSE-1' and value['evidence']=='HTTP_ABSENT',proposals


def phase(case, track, fault='none', max_pages=5):
    root = case/track; root.mkdir(exist_ok=True)
    seed = case/'baseline'
    scope = {'fixture_sha256':hashlib.sha256((HERE/'input.json').read_bytes()).hexdigest(), 'track':track}
    args = SimpleNamespace(datasets=['bakeries'], max_pages=max_pages, max_items=20, max_regions=1,
                           queries=['베이커리','빵집'], public_seconds=60, crawl_hours=0.25, server='http://127.0.0.1:8090')
    if track == 'baseline':
        stages = [freshness_cycle.stage('baseline','cloud_baseline.py', ['--root',root,'--datasets','bakeries',
            '--max-pages',max_pages,'--max-seconds',60],['manifest.json','identity-summary.json',*allowed_files(['bakeries'])])]
    else:
        freshness_cycle.prepare(root,seed,validate(seed,['bakeries']),scope)
        stages = freshness_cycle.plan(track,root,seed,args)
    manifest = root/'batch-plan.json'
    baseline.save(manifest,dict(track=track,root=str(root),scope=scope,stages=[
        {**stage,'arguments':[str(value) for value in stage['arguments']]} for stage in stages]))
    env=baseline.clean_env()
    env.update(DATAOPS_DB_HOST='127.0.0.1',DATAOPS_DB_PORT='25439',DATAOPS_DB_NAME='dataops',DATAOPS_DB_USER='dataops_worker',
               DATAOPS_MATCHING_DIR=str(root/'matching'), DATAOPS_RAW_DIR=str((seed if track=='discovery' else root)/'matching/localdata_raw'),
               LOCAL_CYCLE_FAULT=fault)
    run_id=str(uuid.uuid5(uuid.NAMESPACE_URL,'dataops-cycle:'+str(root)))
    command=baseline.java_command(ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar','sweetgirl.dataops.refresh.CycleBatchMain')+[
        str(manifest),run_id,sys.executable,str(HERE/'stage_probe.py'),str(os.getpid())]
    number=len(list(root.glob('attempt-*.log')))+1
    started=time.perf_counter()
    with (root/f'attempt-{number}.log').open('w') as log:
        result=subprocess.run(command,env=env,stdout=log,stderr=subprocess.STDOUT,timeout=120)
    elapsed=time.perf_counter()-started
    if result.returncode < 0:
        marker=next(case.glob('fault-*.json')); worker=json.loads(marker.read_text())['worker_pid']
        wait_worker_stopped(worker)
    return dict(track=track,fault=fault,exit_code=result.returncode,seconds=elapsed,metadata=metadata(),stages=stage_state())


def case_run(output,scenario,repeat):
    case=output/f'{scenario}-{repeat}'; case.mkdir()
    initial=reset(); phases=[]
    baseline_fault='baseline_page' if scenario=='baseline_page' else 'none'
    phases.append(phase(case,'baseline',baseline_fault))
    if baseline_fault!='none':
        assert phases[-1]['exit_code']==-9,phases[-1]
        phases.append(phase(case,'baseline'))
    assert phases[-1]['exit_code']==0,phases[-1]
    public_fault=scenario if scenario in ('public_page','candidate_commit','closure_commit','blocked_verify','closure_unknown') else 'none'
    phases.append(phase(case,'public',public_fault,max_pages=1 if scenario=='partial_pull' else 5))
    if public_fault!='none' or scenario=='partial_pull':
        expected=3 if scenario=='blocked_verify' else 4 if scenario in ('partial_pull','closure_unknown') else -9
        assert phases[-1]['exit_code']==expected,phases[-1]
        if scenario=='blocked_verify':
            assert baseline.query('dataops','SELECT count(*) AS n FROM change_proposal')[0]['n']==1
        if scenario=='closure_unknown':
            assert baseline.query('dataops','SELECT count(*) AS n FROM new_store_candidate')[0]['n']==1
        if scenario=='partial_pull':
            assert baseline.query('dataops','SELECT count(*) AS n FROM change_proposal')[0]['n']==0
            assert not (case/'public/matching/localdata_raw/delta/bakeries_new.jsonl').exists()
        phases.append(phase(case,'public'))
    assert phases[-1]['exit_code']==0,phases[-1]
    discovery_fault=scenario if scenario in ('search_tail','discovery_commit','zero_discovery') else 'none'
    phases.append(phase(case,'discovery',discovery_fault))
    if scenario in ('search_tail','discovery_commit'):
        assert phases[-1]['exit_code']==-9,phases[-1]
        phases.append(phase(case,'discovery'))
    assert phases[-1]['exit_code']==0,phases[-1]
    candidates=baseline.query('dataops','SELECT mgmt_no,naver_place_id,status FROM new_store_candidate ORDER BY mgmt_no')
    assert [row['mgmt_no'] for row in candidates]==(['NEW-1'] if scenario=='zero_discovery' else ['GAP-1','NEW-1']),candidates
    proposals=baseline.query('dataops',"SELECT store_id,status,new_value FROM change_proposal WHERE target='store.status'")
    verify_closure_proposal(proposals)
    final=baseline.digest(baseline.serving_state()); assert initial==final
    closure=json.loads((case/'public/matching/closure-summary.json').read_text())
    assert closure['observed']==2 and closure['held']==1 and closure['unknown']==0
    requests=[json.loads(line) for line in (case/'requests.jsonl').read_text().splitlines()]
    count_before=len(requests); executions=len(metadata())
    phases.append(phase(case,'public')); phases.append(phase(case,'discovery',discovery_fault if scenario=='zero_discovery' else 'none'))
    assert all(row['exit_code']==0 for row in phases[-2:])
    assert len((case/'requests.jsonl').read_text().splitlines())==count_before
    assert len(metadata())==executions
    result=dict(scenario=scenario,repeat=repeat,phases=phases,candidates=candidates,proposals=proposals,
                initial_serving_hash=initial,final_serving_hash=final,closure=closure,requests=requests,
                no_duplicate_candidates=True,no_duplicate_proposals=True,completed_rerun_no_work=True)
    baseline.save(case/'result.json',result)
    print(json.dumps(dict(scenario=scenario,repeat=repeat,candidates=len(candidates),proposals=len(proposals),
                         seconds=sum(p['seconds'] for p in phases)),ensure_ascii=False),flush=True)
    return result


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--repeats',type=int,default=1,choices=range(1,4))
    parser.add_argument('--scenarios',nargs='+',choices=SCENARIOS,default=SCENARIOS)
    args=parser.parse_args(); output=args.output.resolve(); output.mkdir(parents=True,exist_ok=False)
    container=baseline.guard()
    jar=ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    with (output/'migrate.log').open('w') as log:
        subprocess.run(baseline.java_command(jar,'sweetgirl.dataops.migration.DataopsMigrationMain'),env=baseline.clean_env(),
                       stdout=log,stderr=subprocess.STDOUT,check=True,timeout=120)
    baseline.preserve_sources(output,jar)
    report=dict(manifest=dict(container=container,fixture_sha256=hashlib.sha256((HERE/'input.json').read_bytes()).hexdigest(),
        jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),timing='Local fixed I/O; sleep capped to 10ms, not production throughput',
        baseline_rows=100,current_rows=101,scope='Actual JobRepository/Steps/Python policies/candidate+proposal DB writes; no production writes'),cases=[])
    for repeat in range(1,args.repeats+1):
        for scenario in args.scenarios:
            report['cases'].append(case_run(output,scenario,repeat)); baseline.save(output/'report.json',report)
    hashes=json.loads((output/'baseline-source/sha256.json').read_text())
    assert all(hashlib.sha256((ROOT/name).read_bytes()).hexdigest()==expected for name,expected in hashes.items()), 'Measured sources changed during run'
    report['source_unchanged']=True
    report['validated']=True; baseline.save(output/'report.json',report)


if __name__=='__main__':
    with os.fdopen(os.open(Path(tempfile.gettempdir())/'bbang-dataops-v01-25439.lock',os.O_CREAT|os.O_RDWR,0o600),'w') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        main()
