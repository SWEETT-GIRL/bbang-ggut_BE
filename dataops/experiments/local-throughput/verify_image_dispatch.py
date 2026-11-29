"""기존 20개 최신화 입력에 가게 사진 두 장을 추가해 접수와 청크 커밋을 검증한다."""
import argparse
from contextlib import closing
from copy import deepcopy
import fcntl
import hashlib
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import uuid

from run import baseline, comparison, Source, PACING


FAILED_STORE = 9000016
CONTROL_STORE = 9000015
OLD_KEY = 'stores/9000016/dataops/fixture-old'
IMAGE_HOST = 'https://ldb-phinf.pstatic.net/'


def prepare_image_tables():
    fixture_columns = '''id bigserial PRIMARY KEY, name text, mime_type text, aws_key text, source_url text,
        display_order integer, processing_status text, resized_key_320 text, resized_key_640 text,
        resized_key_1024 text, created_at timestamp, updated_at timestamp'''
    migrations = baseline.ROOT / 'core/src/main/resources/db/migration'
    with closing(baseline.connect('soboro')) as connection, connection, connection.cursor() as cursor:
        cursor.execute(f'''CREATE TABLE IF NOT EXISTS menu_image_file (
            menu_id bigint REFERENCES menu(id) ON DELETE CASCADE, {fixture_columns})''')
        cursor.execute(f'''CREATE TABLE IF NOT EXISTS store_image_file (
            store_id bigint REFERENCES store(id) ON DELETE CASCADE, {fixture_columns})''')
        cursor.execute('CREATE TABLE IF NOT EXISTS bread_record_photo (aws_key text)')
        cursor.execute("SELECT to_regclass('public.menu_image_sync_request')")
        if cursor.fetchone()[0] is None:
            cursor.execute((migrations / 'V20261130110000__create_menu_image_sync.sql').read_text())
        cursor.execute("SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema='public' "
                       "AND table_name='menu_image_sync_request' AND column_name='dispatch_generation')")
        if not cursor.fetchone()[0]:
            cursor.execute((migrations / 'V20261130150000__image_sync_dispatch.sql').read_text())
        cursor.execute('''INSERT INTO store_image_file(store_id,aws_key,source_url,display_order,processing_status)
            VALUES(%s,%s,%s,0,'DONE')''', (FAILED_STORE, OLD_KEY, IMAGE_HOST + 'old.jpg'))


def image_fixture():
    # 메뉴·전화번호·수집 대상은 이전 실험과 같은 입력을 사용한다.
    rows = deepcopy(baseline.ROWS)
    for row in rows:
        store_id = row['store_id']
        if store_id in (FAILED_STORE, CONTROL_STORE):
            kind = 'fail-once' if store_id == FAILED_STORE else 'control'
            detail, = row['payload']['ROOT_QUERY'].values()
            detail['topPhotos'] = {'__typename': 'PlaceDetailTopPhotos', 'total': 1, 'items': [
                {'__typename': 'PlaceDetailTopPhotoItem', 'id': str(store_id), 'mediaSource': 'business',
                 'mediaFormat': 'image', 'originalUrl': IMAGE_HOST + kind + '.jpg'}]}
    return rows


def check_batch(output, state):
    baseline.verify_final(state)
    comparison.verify_chunk_completion(state)
    summary = state['summary']
    assert summary['jobStatus'] == 'COMPLETED' and summary['pending'] == 0
    step = next(row for row in summary['steps'] if row['name'] == 'refresh-items')
    assert step['rollback_count'] == 0 and step['commit_count'] >= 4, step
    assert summary['items']['image_sync_pending'] == summary['items']['store_image_sync_pending'] == 1, summary
    affected, = baseline.query('dataops', '''SELECT ordinal,outcome,receipt->'imageSync'->'items' AS images
        FROM refresh_run_item WHERE store_id=%s''', (FAILED_STORE,))
    assert affected['ordinal'] >= 16 and affected['outcome'] == 'READY', affected
    images = affected['images'] if isinstance(affected['images'], list) else json.loads(affected['images'])
    failed, = [item for item in images if item['targetType'] == 'STORE']
    assert failed['status'] == 'RETRY', failed
    requests = baseline.query('soboro', '''SELECT request_id,target_type,store_id,status,attempts,next_attempt_at
        FROM menu_image_sync_request ORDER BY target_type,store_id''')
    retry, = [row for row in requests if row['status'] == 'RETRY']
    assert str(retry['request_id']) == failed['requestId'] and retry['store_id'] == FAILED_STORE
    assert all(row['status'] == 'COMPLETED' for row in requests if row != retry), requests
    events = [json.loads(line) for line in (output / 'batch/http.jsonl').read_text().splitlines()]
    image_calls = [event for event in events if event['path'].startswith('/internal/dataops/')]
    assert all(event['method'] == 'POST' and event['status'] == 202 for event in image_calls)
    assert len(image_calls) == len(requests) == summary['items']['image_sync_requested']
    baseline.save(output / 'batch-admission.json', dict(step=step, requests=requests, failed_receipt=failed,
        image_post_calls=len(image_calls), image_get_calls=0, batch_execution_count=len(state['batch']['executions']),
        metadata_effects=state['database']['effect_count'], serving_hash=state['database']['serving_hash']))


def run(output, image_port, key):
    output.mkdir(parents=True, exist_ok=False)
    baseline.guard()
    jar = baseline.ROOT / 'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    baseline.preserve_sources(output, jar)
    jar = output / 'baseline-source' / jar.relative_to(baseline.ROOT)
    baseline.save(output / 'manifest.json', dict(fixture_sha256=hashlib.sha256((baseline.HERE / 'input.json').read_bytes()).hexdigest(),
        jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(), added_store_photos=[CONTROL_STORE, FAILED_STORE]))
    with (output / 'migrate.log').open('w') as log:
        subprocess.run(baseline.java_command(jar, 'sweetgirl.dataops.migration.DataopsMigrationMain'), cwd=output,
                       env=baseline.clean_env(), stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
    baseline.reset_fixture()
    prepare_image_tables()
    baseline.ROWS = image_fixture()
    baseline.save(output / 'fixture.json', baseline.ROWS)
    source = ThreadingHTTPServer(('127.0.0.1', 0), Source)
    thread = threading.Thread(target=source.serve_forever, daemon=True)
    thread.start()
    app = log = None
    try:
        app, log, server = baseline.start_app(jar, output, extra_env={'DATAOPS_IMAGE_SYNC_ENABLED': 'true'})
        environment = dict(DATAOPS_IMAGE_SYNC_ENABLED='true', DATAOPS_IMAGE_SYNC_API_KEY=key,
            WAS_SERVER_URL=f'http://127.0.0.1:{image_port}', REFRESH_EXPERIMENT_PACING=str(PACING))
        state = comparison.phase(jar, output, 'batch', server, f'http://127.0.0.1:{source.server_port}', uuid.uuid4(),
                                 extra_env=environment, chunk_size=5, collection_workers=2)
        check_batch(output, state)
    finally:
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


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--image-port', type=int, required=True)
    args = parser.parse_args()
    with os.fdopen(os.open(Path(tempfile.gettempdir()) / 'bbang-dataops-1081-25481.lock',
                          os.O_CREAT | os.O_RDWR, 0o600), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        run(args.output.resolve(), args.image_port, os.environ['DATAOPS_EXPERIMENT_IMAGE_KEY'])
