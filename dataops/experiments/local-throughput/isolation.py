"""25481의 전용 컨테이너만 사용한다. 기존 25439/15434 DB는 변경하지 않는다."""
from contextlib import closing
import json
import subprocess
import psycopg2

CONTAINER = 'dataops-1081-throughput'
PORT = 25481
LABEL = 'chunk-concurrency-1081'


def configure(baseline):
    def connect(database):
        if database not in ('dataops', 'soboro'):
            raise ValueError('Unknown experiment database')
        return psycopg2.connect(host='127.0.0.1', port=PORT, dbname=database, user='postgres',
                               password=baseline.PASSWORD, connect_timeout=5, options='-c timezone=Asia/Seoul')

    def guard():
        info = json.loads(subprocess.check_output(['docker', 'inspect', CONTAINER], text=True))[0]
        if info['Config']['Labels'].get('bbang.dataops.experiment') != LABEL:
            raise RuntimeError('Unexpected database label')
        if info['NetworkSettings']['Ports'].get('5432/tcp') != [{'HostIp': '127.0.0.1', 'HostPort': str(PORT)}]:
            raise RuntimeError('Unexpected database binding')
        for database in ('dataops', 'soboro'):
            with closing(connect(database)) as connection, connection.cursor() as cursor:
                cursor.execute("SELECT shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()")
                if cursor.fetchone()[0] != baseline.MARKER:
                    raise RuntimeError('Missing disposable database marker')
        return dict(image=info['Config']['Image'], image_id=info['Image'], port=PORT,
                    cpu_limit=info['HostConfig']['NanoCpus'], memory_limit=info['HostConfig']['Memory'])

    original_environment = baseline.clean_env
    def environment():
        env = original_environment()
        for key in ('DATAOPS_DB_URL', 'DB_URL'):
            env[key] = env[key].replace(':25439/', f':{PORT}/')
        return env

    baseline.connect, baseline.guard, baseline.clean_env = connect, guard, environment
