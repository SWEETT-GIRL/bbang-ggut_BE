#!/usr/bin/env python3
"""Measure the actual legacy refresh path using synthetic loopback inputs and two real DBs.

Prerequisite: docker compose -p dataops-v01-local -f <this directory>/compose.yml up -d --wait
Then: .venv/bin/python dataops/experiments/local-baseline/run.py --output <new-directory>
Only the labelled experiment container on 127.0.0.1:25439 can be reset.
"""
import argparse
import fcntl
from collections import Counter
from contextlib import closing
from datetime import datetime, timezone
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import platform
import socket
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time

import psycopg2
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
import requests

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
CONTAINER = 'dataops-v01-local-postgres-1'
MARKER = 'bbang-local-baseline-v01-disposable'
PASSWORD = 'v01-local-only'
API_KEY = 'v01-loopback-api-only'
FIXTURE = json.loads((HERE / 'input.json').read_text())
ROWS = FIXTURE['stores']


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), default=str).encode()


def digest(value):
    return hashlib.sha256(canonical(value)).hexdigest()


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, default=str) + '\n')


def preserve_sources(output, jar):
    """Keep a runnable binary and the measured local sources; never include dotenv/credentials."""
    destination = output / 'baseline-source'
    paths = [jar, *ROOT.glob('dataops/scripts/*.py'), *ROOT.glob('dataops/experiments/**/*.py'),
             *ROOT.glob('dataops/experiments/**/*.json'), *ROOT.glob('dataops/experiments/**/*.sql'),
             *ROOT.glob('dataops/experiments/**/*.yml'), *ROOT.glob('batch/src/main/java/sweetgirl/dataops/refresh/*.java')]
    hashes = {}
    for path in paths:
        relative = path.relative_to(ROOT)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)
        hashes[str(relative)] = hashlib.sha256(target.read_bytes()).hexdigest()
    save(destination / 'sha256.json', hashes)


def command(args, **kwargs):
    return subprocess.check_output(args, text=True, **kwargs).strip()


def connect(database):
    if database not in ('soboro', 'dataops'):
        raise ValueError('Unknown experiment database')
    return psycopg2.connect(host='127.0.0.1', port=25439, dbname=database,
                            user='postgres', password=PASSWORD, connect_timeout=5,
                            options='-c timezone=Asia/Seoul')


def guard():
    info = json.loads(command(['docker', 'inspect', CONTAINER]))[0]
    if info['Config']['Labels'].get('bbang.dataops.experiment') != 'local-baseline-v01':
        raise RuntimeError('Unlabelled database container')
    if info['NetworkSettings']['Ports'].get('5432/tcp') != [{'HostIp': '127.0.0.1', 'HostPort': '25439'}]:
        raise RuntimeError('Unexpected experiment port binding')
    for database in ('dataops', 'soboro'):
        with closing(connect(database)) as conn, conn.cursor() as cursor:
            cursor.execute("SELECT shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()")
            if cursor.fetchone()[0] != MARKER:
                raise RuntimeError('Refusing to reset a database without experiment marker')
    return {'image_id': info['Image'], 'image': info['Config']['Image'],
            'memory_limit': info['HostConfig']['Memory'], 'nano_cpus': info['HostConfig']['NanoCpus']}


def clean_env():
    env = {key: os.environ[key] for key in ('PATH', 'HOME', 'JAVA_HOME', 'TMPDIR', 'LANG') if key in os.environ}
    env.update(TZ='Asia/Seoul', PYTHONUNBUFFERED='1', DATAOPS_API_KEY=API_KEY,
               DATAOPS_DB_URL='jdbc:postgresql://127.0.0.1:25439/dataops',
               DATAOPS_DB_USERNAME='dataops_worker', DATAOPS_DB_PASSWORD=PASSWORD,
               DATAOPS_MIGRATION_DB_USERNAME='dataops_migrator', DATAOPS_MIGRATION_DB_PASSWORD=PASSWORD,
               DB_URL='jdbc:postgresql://127.0.0.1:25439/soboro',
               DATAOPS_PROD_DB_USERNAME='dataops_reader', DATAOPS_PROD_DB_PASSWORD=PASSWORD,
               DATAOPS_AUTO_APPLY_DB_USERNAME='dataops_writer', DATAOPS_AUTO_APPLY_DB_PASSWORD=PASSWORD,
               DATAOPS_AUTO_APPLY_ENABLED='true')
    return env


def java_command(jar, main):
    return ['java', '-Xms128m', '-Xmx512m', '-XX:ActiveProcessorCount=2', '-Duser.timezone=Asia/Seoul',
            '-Dloader.main=' + main, '-cp', str(jar), 'org.springframework.boot.loader.launch.PropertiesLauncher']


def reset_fixture():
    guard()
    with closing(connect('dataops')) as conn, conn:
        with conn.cursor() as cursor:
            cursor.execute("SELECT tablename FROM pg_tables WHERE schemaname='public' AND tablename <> 'flyway_schema_history' ORDER BY tablename")
            tables = [sql.Identifier('public', row[0]) for row in cursor.fetchall()]
            cursor.execute(sql.SQL('TRUNCATE {} RESTART IDENTITY CASCADE').format(sql.SQL(',').join(tables)))
            for index, row in enumerate(ROWS):
                cursor.execute("""INSERT INTO store_sync_state(store_id,source,external_id,tier,state,next_due_at)
                    VALUES(%s,'NAVER',%s,'T1','ACTIVE',timestamp '2020-01-01' + %s * interval '1 second')""",
                    (row['store_id'], row['place_id'], index))
    with closing(connect('soboro')) as conn, conn:
        with conn.cursor() as cursor:
            cursor.execute('TRUNCATE store,menu_category,menu,store_name_alias,store_business_hour,contribution_report,menu_contribution_report,experiment_effect RESTART IDENTITY CASCADE')
            cursor.execute("INSERT INTO menu_category VALUES(1,'소금빵'),(2,'식빵'),(3,'빵')")
            for index, row in enumerate(ROWS):
                cursor.execute("INSERT INTO store(id,name,phone,status,naver_place_id,category) VALUES(%s,%s,%s,'ACTIVE',%s,'BAKERY')",
                               (row['store_id'], row['name'], row['initial_phone'], row['place_id']))
                if index >= 16:
                    cursor.execute("INSERT INTO menu(store_id,name,normalized_name,price,menu_category_id) VALUES(%s,'식빵','식빵',2000,2)", (row['store_id'],))
            cursor.execute('TRUNCATE experiment_effect RESTART IDENTITY')
    return initial_state()


def query(database, statement, params=()):
    with closing(connect(database)) as conn, conn.cursor(cursor_factory=RealDictCursor) as cursor:
        cursor.execute(statement, params)
        return [dict(row) for row in cursor.fetchall()]


def serving_state():
    return {'stores': query('soboro', 'SELECT id,name,phone,status,naver_place_id FROM store ORDER BY id'),
            'menus': query('soboro', 'SELECT store_id,name,price,description,menu_category_id,deleted_at,created_by_member_id FROM menu ORDER BY store_id,name,id')}


def initial_state():
    state = serving_state()
    state['worklist'] = query('dataops', 'SELECT store_id,source,external_id,next_due_at,attempt_seq,visit_count FROM store_sync_state ORDER BY store_id')
    return state


def measure_state():
    state = serving_state()
    captures = query('dataops', 'SELECT capture_id,store_id,status,processed_response FROM response_capture ORDER BY store_id,capture_id')
    effects = query('soboro', 'SELECT relation_name,store_id,operation,count(*) AS count FROM experiment_effect GROUP BY 1,2,3 ORDER BY 2,1,3')
    stores = {r['id']: r for r in state['stores']}
    mismatches = []
    for row in ROWS:
        sid = row['store_id']
        if stores[sid]['phone'] != row['expected_phone']:
            mismatches.append({'store_id': sid, 'field': 'phone', 'actual': stores[sid]['phone'], 'expected': row['expected_phone']})
        menus = [r for r in state['menus'] if r['store_id'] == sid and r['deleted_at'] is None]
        if [(r['name'], r['price']) for r in menus] != [(row['expected_menu_name'], row['expected_menu_price'])]:
            mismatches.append({'store_id': sid, 'field': 'menus', 'actual': menus})
    captured = {r['store_id'] for r in captures}
    assessments = Counter()
    for row in captures:
        receipt = row['processed_response']
        if receipt:
            if isinstance(receipt, str):
                receipt = json.loads(receipt)
            assessments[receipt['assessment']] += 1
        elif row['status'] == 'HELD':
            assessments['HELD'] += 1
    return {'serving': state, 'serving_hash': digest(state), 'captures': captures,
            'capture_count': len(captures), 'assessment_counts': dict(assessments),
            'missing_capture_store_ids': [r['store_id'] for r in ROWS if r['store_id'] not in captured],
            'duplicate_captures': len(captures) - len(captured), 'effects': effects,
            'effect_count': sum(r['count'] for r in effects),
            'duplicate_effect_count': sum(max(0, r['count'] - 1) for r in effects),
            'mismatches': mismatches,
            'proposal_statuses': query('dataops', 'SELECT status,count(*) AS count FROM change_proposal GROUP BY status ORDER BY status'),
            'worklist': query('dataops', 'SELECT store_id,attempt_seq,visit_count,next_due_at,last_attempt_at,last_success_at FROM store_sync_state ORDER BY store_id')}


def free_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


class Source(BaseHTTPRequestHandler):
    calls = []

    def do_GET(self):
        row = next((r for r in ROWS if self.path == '/restaurant/' + r['place_id'] + '/home'), None)
        if row is None:
            self.send_error(404)
            return
        body = ('<html><script>window.__APOLLO_STATE__=' + json.dumps(row['payload'], ensure_ascii=False) + ';</script></html>').encode()
        db_time = query('dataops', 'SELECT clock_timestamp() AS time')[0]['time']
        self.calls.append({'place_id': row['place_id'], 'sha256': hashlib.sha256(body).hexdigest(),
                           'clock_skew_seconds': (datetime.now(timezone.utc) - db_time).total_seconds()})
        self.send_response(200)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def start_app(jar, directory, extra_env=None, port=None):
    if port is None:
        port = free_port()
    log = (directory / 'server.log').open('w')
    proc = subprocess.Popen(java_command(jar, 'sweetgirl.dataops.DataopsApplication') + [
        '--spring.profiles.active=prod', '--spring.config.import=', '--server.address=127.0.0.1',
        f'--server.port={port}'], cwd=directory, env={**clean_env(), **(extra_env or {})}, stdout=log, stderr=subprocess.STDOUT)
    url = f'http://127.0.0.1:{port}'
    session = requests.Session()
    session.trust_env = False
    try:
        for _ in range(120):
            if proc.poll() is not None:
                raise RuntimeError(f'DataOps server exited; see {directory / "server.log"}')
            try:
                result = session.get(url + '/api/snapshots/capabilities', headers={'X-Dataops-Key': API_KEY}, timeout=1)
                if result.status_code == 200 and result.json()['data'].get('automaticApplyProtocol') == 1:
                    return proc, log, url
            except requests.RequestException:
                pass
            time.sleep(0.25)
        raise RuntimeError('DataOps readiness timeout')
    except BaseException:
        proc.terminate()
        proc.wait(timeout=10)
        log.close()
        raise
    finally:
        session.close()


# 측정 시작 시 자식 프로세스가 실제로 불러온 모듈을 확인한다.
# JAR뿐 아니라 실행기가 불러오는 Python 소스도 보존된 버전을 사용해야 한다.
WORKER_BOOTSTRAP = """
import hashlib, json, runpy, sys
from pathlib import Path
worker, expected_hash, evidence = sys.argv[1:4]
sys.argv = [worker] + sys.argv[4:]
namespace = runpy.run_path(worker, run_name='baseline_harness')
actual = Path(namespace['sync_worker'].__file__).resolve()
expected = Path(worker).resolve().parents[3] / 'dataops/scripts/sync_worker.py'
actual_hash = hashlib.sha256(actual.read_bytes()).hexdigest()
assert actual == expected and actual_hash == expected_hash, 'Executed legacy source does not match pinned baseline'
Path(evidence).write_text(json.dumps(dict(harness=str(Path(worker).resolve()), source=str(actual), sha256=actual_hash)))
raise SystemExit(namespace['main']())
"""


def worker_phase(directory, phase, server, source, fault='none', *, worker_path=None, worker_sha256=None):
    env = clean_env()
    env['DATAOPS_CAPTURE_DIR'] = str(directory / 'spool')
    phase_dir = directory / phase
    worker_path = (worker_path or HERE / 'worker.py').resolve()
    worker_sha256 = worker_sha256 or hashlib.sha256((worker_path.parents[3]/'dataops/scripts/sync_worker.py').read_bytes()).hexdigest()
    evidence = directory / (phase + '-source.json')
    args = [sys.executable, '-c', WORKER_BOOTSTRAP, str(worker_path), worker_sha256, str(evidence), '--server', server, '--source', source,
            '--output', str(phase_dir), '--fault', fault]
    started = time.perf_counter()
    wall_started = time.time()
    with (directory / (phase + '.log')).open('w') as output:
        completed = subprocess.run(args, env=env, cwd=directory, stdout=output, stderr=subprocess.STDOUT, timeout=180)
    elapsed = time.perf_counter() - started
    wall_elapsed = time.time() - wall_started
    events = [json.loads(line) for line in (phase_dir / 'http.jsonl').read_text().splitlines()] if (phase_dir / 'http.jsonl').exists() else []
    summary = json.loads((phase_dir / 'summary.json').read_text()) if (phase_dir / 'summary.json').exists() else None
    records = [json.loads(p.read_text()) for p in (directory / 'spool').glob('*.json')]
    executed_source = json.loads(evidence.read_text())
    assert executed_source['sha256'] == worker_sha256
    result = {'executed_source': executed_source, 'seconds': elapsed, 'wall_seconds': wall_elapsed, 'returncode': completed.returncode, 'summary': summary,
              'http_calls': len(events), 'fetch_calls': sum('/restaurant/' in e['path'] for e in events),
              'snapshot_posts': sum(e['path'] == '/api/snapshots' for e in events),
              'auto_apply_posts': sum(e['path'].endswith('/auto-apply') for e in events),
              'spool_states': dict(Counter(r['state'] for r in records)), 'database': measure_state()}
    save(directory / (phase + '-state.json'), result)
    if abs(wall_elapsed - elapsed) > 2:
        raise RuntimeError('Clock discontinuity/suspend detected; retain evidence and rerun this sample')
    print(json.dumps({'case': directory.name, 'phase': phase, 'seconds': round(elapsed, 3),
                      'exit': result['returncode'], 'captures': result['database']['capture_count'],
                      'effects': result['database']['effect_count'],
                      'missing': result['database']['missing_capture_store_ids']}, ensure_ascii=False), flush=True)
    return result


def advance_expired_leases(missing):
    """Explicit accelerated-time fixture operation, never a measured natural recovery time."""
    guard()
    before = query('dataops', 'SELECT store_id,last_attempt_at,claimed_at,next_due_at FROM store_sync_state WHERE store_id = ANY(%s) ORDER BY store_id', (missing,))
    with closing(connect('dataops')) as conn, conn:
        with conn.cursor() as cursor:
            cursor.execute("""UPDATE store_sync_state SET last_attempt_at=localtimestamp-interval '2 hours 1 second',
                claimed_at=localtimestamp-interval '2 hours 1 second'
                WHERE store_id = ANY(%s) AND last_success_at IS NULL""", (missing,))
            if cursor.rowcount != len(missing):
                raise RuntimeError('Lease fixture did not match the unfinished work')
    return {'type': 'accelerated_lease_expiry_fixture', 'natural_lease_seconds': 7200,
            'before': before, 'changed_rows': len(missing), 'not_elapsed_wall_clock_seconds': 7201}


def verify_final(result):
    state = result['database']
    assert result['returncode'] == 0, 'Legacy worker did not complete'
    assert not state['mismatches'], state['mismatches']
    assert not state['missing_capture_store_ids'], 'Unfinished stores remain'
    assert state['capture_count'] == 20 and state['duplicate_captures'] == 0
    assert state['duplicate_effect_count'] == 0
    assert state['effect_count'] == 34, 'Expected 18 phone updates and 16 menu inserts'
    assert state['assessment_counts'] == {'READY': 16, 'PARTIAL': 2, 'HELD': 2}, state['assessment_counts']


def run_case(jar, output, scenario, repeat, *, worker_path=None, worker_sha256=None):
    worker_options = dict(worker_path=worker_path, worker_sha256=worker_sha256)
    directory = output / f'{scenario}-{repeat}'
    directory.mkdir()
    initial = reset_fixture()
    save(directory / 'initial.json', initial)
    source = ThreadingHTTPServer(('127.0.0.1', 0), Source)
    Source.calls = []
    thread = threading.Thread(target=source.serve_forever, daemon=True)
    thread.start()
    app = log = None
    try:
        app, log, server = start_app(jar, directory)
        source_url = f'http://127.0.0.1:{source.server_port}'
        first = worker_phase(directory, 'first', server, source_url, scenario, **worker_options)
        result = {'scenario': scenario, 'repeat': repeat, 'initial_hash': digest(initial), 'first': first}
        if scenario == 'none':
            verify_final(first)
            again = worker_phase(directory, 'no_due_rerun', server, source_url, **worker_options)
            verify_final(again)
            assert again['fetch_calls'] == 0 and again['snapshot_posts'] == 0
            result['no_due_rerun'] = again
        else:
            assert first['returncode'] == -9, 'Crash boundary was not reached'
            marker = json.loads((directory / 'first/crash.json').read_text())
            result['fault'] = marker
            retry = worker_phase(directory, 'immediate_restart', server, source_url, **worker_options)
            result['immediate_restart'] = retry
            result['automatic_full_recovery'] = not retry['database']['missing_capture_store_ids'] and not retry['database']['mismatches']
            # Prove retained observation identity is reused on delivery after a lost acknowledgement.
            events = [json.loads(line) for line in (directory / 'immediate_restart/http.jsonl').read_text().splitlines()]
            assert sum(e.get('capture_id') == marker['capture_id'] for e in events) == 1
            missing = retry['database']['missing_capture_store_ids']
            if missing:
                result['lease_fixture'] = advance_expired_leases(missing)
                finish = worker_phase(directory, 'after_lease_expiry', server, source_url, **worker_options)
                result['after_lease_expiry'] = finish
            else:
                finish = retry
            verify_final(finish)
        save(directory / 'source-calls.json', Source.calls)
        result['source_calls_total'] = len(Source.calls)
        result['unique_source_places'] = len({c['place_id'] for c in Source.calls})
        assert result['source_calls_total'] == 20 and result['unique_source_places'] == 20
        assert max(abs(c['clock_skew_seconds']) for c in Source.calls) < 2, 'Host/database clock skew invalidates sample'
        result['validated'] = True
        save(directory / 'result.json', result)
        return result
    finally:
        save(directory / 'source-calls.json', Source.calls)
        if app is not None:
            app.terminate()
            try:
                app.wait(timeout=15)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()
        if log is not None:
            log.close()
        source.shutdown()
        source.server_close()
        thread.join(timeout=5)


def run_experiment():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--repeats', type=int, choices=range(1, 6), default=3)
    parser.add_argument('--scenarios', nargs='+', choices=['none', 'after_spool', 'after_apply'], default=['none', 'after_spool', 'after_apply'])
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    # Excludes ambient credentials, dotenv, arbitrary DB endpoints, and existing local DB containers.
    info = guard()
    jar = ROOT / 'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    manifest = {'created_at': datetime.now(timezone.utc).isoformat(), 'scope': 'synthetic legacy refresh integration benchmark; real Java app and PostgreSQL; no production calls',
                'fixture_sha256': hashlib.sha256((HERE / 'input.json').read_bytes()).hexdigest(),
                'code_commit': command(['git', 'rev-parse', 'HEAD'], cwd=ROOT),
                'jar_sha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
                'worker_sha256': hashlib.sha256((ROOT / 'dataops/scripts/sync_worker.py').read_bytes()).hexdigest(),
                'harness_hashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in HERE.iterdir() if p.is_file()},
                'platform': platform.platform(), 'python': sys.version, 'java': command(['java', '-version'], stderr=subprocess.STDOUT),
                'postgres': query('dataops', 'SELECT version() AS version'), 'container': info,
                'request_interval_seconds': 1.5, 'claim_batch_size': 5, 'fault_store_id': 9000008,
                'repeats': args.repeats, 'jvm': {'max_heap_mib': 512, 'active_processors': 2},
                'limitations': ['Synthetic 20-store sample; minimal serving schema; not production capacity',
                    'Times exclude JVM startup, migrations and seeding; include worker startup, real 1.5s pacing and instrumentation',
                    'No actual Naver network latency, rate limits, AWS permissions, RDS contention or EC2 shutdown exercised',
                    'Recovery after advancing lease timestamps is an accelerated fixture, not measured two-hour natural recovery',
                    'Schema/policy error holds are expected outcomes; they do not prove every store was applied']}
    save(output / 'manifest.json', manifest)
    preserve_sources(output, jar)
    with (output / 'migrate.log').open('w') as log:
        subprocess.run(java_command(jar, 'sweetgirl.dataops.migration.DataopsMigrationMain'), env=clean_env(),
                       cwd=output, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
    report = {'manifest': manifest, 'cases': []}
    save(output / 'input.json', FIXTURE)
    for repeat in range(1, args.repeats + 1):
        for scenario in args.scenarios:
            report['cases'].append(run_case(jar, output, scenario, repeat))
            save(output / 'report.json', report)
    assert len({r['initial_hash'] for r in report['cases']}) == 1, 'Initial state drift'
    report['summary'] = {}
    for scenario in args.scenarios:
        cases = [r for r in report['cases'] if r['scenario'] == scenario]
        summary = {}
        for phase in ('first', 'no_due_rerun', 'immediate_restart', 'after_lease_expiry'):
            times = [r[phase]['seconds'] for r in cases if phase in r]
            if times:
                summary[phase] = {'n': len(times), 'median_seconds': statistics.median(times), 'min_seconds': min(times), 'max_seconds': max(times)}
        report['summary'][scenario] = summary
    report['validated'] = True
    save(output / 'report.json', report)
    print(json.dumps({'report': str(output / 'report.json'), 'summary': report['summary']}, ensure_ascii=False), flush=True)


def main():
    # All runs use one dedicated DB pair; never reset it while another measurement is running.
    path = Path(tempfile.gettempdir()) / 'bbang-dataops-v01-25439.lock'
    with os.fdopen(os.open(path, os.O_CREAT | os.O_RDWR, 0o600), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        run_experiment()


if __name__ == '__main__':
    main()
