"""고정 입력 20개로 Kafka 반영, 발행 전 중단, Kafka 재전달을 검증한다."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import fcntl
import hashlib
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import uuid
from zipfile import ZipFile

from run import PACING, Source, baseline, comparison, verify


BROKER = 'dataops-1087-kafka'
BOOTSTRAP = '127.0.0.1:29087'
HERE = Path(__file__).resolve().parent


def kafka_fixture(jar, output):
    with ZipFile(jar) as archive:
        dependencies = [name for name in archive.namelist() if name.startswith(
            ('BOOT-INF/lib/kafka-clients-', 'BOOT-INF/lib/slf4j-api-'))]
        assert len(dependencies) == 2
        classpath = ':'.join(archive.extract(name, output) for name in dependencies)
    return ['java', '-cp', classpath, str(HERE/'KafkaFixture.java')]


def guard_broker():
    broker = json.loads(baseline.command(['docker', 'inspect', BROKER]))[0]
    if broker['Config']['Labels'].get('bbang.dataops.experiment') != 'dispatch-1087':
        raise RuntimeError('Unexpected Kafka fixture label')
    if broker['NetworkSettings']['Ports'].get('9092/tcp') != [{'HostIp': '127.0.0.1', 'HostPort': '29087'}]:
        raise RuntimeError('Unexpected Kafka fixture port binding')
    if not broker['State']['Running'] or broker['State']['Paused']:
        raise RuntimeError('Kafka fixture must be running')
    return broker['Config']['Image']


def outbox():
    return baseline.query('dataops', '''SELECT capture_id,event_id::text,store_id,
        jsonb_array_length(approved_proposals) AS approved,published_at IS NOT NULL AS published,
        completed_at IS NOT NULL AS completed,result FROM response_auto_apply_outbox ORDER BY store_id''')


def wait_for(value, message, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = value()
        if result:
            return result
        time.sleep(0.05)
    raise AssertionError(message)


@contextmanager
def app(jar, directory, topic, port):
    directory.mkdir()
    process, log, url = baseline.start_app(jar, directory, {
        'DATAOPS_KAFKA_ENABLED': 'true', 'DATAOPS_KAFKA_BOOTSTRAP_SERVERS': BOOTSTRAP,
        'DATAOPS_KAFKA_TOPIC': topic, 'DATAOPS_KAFKA_GROUP_ID': f'{topic}-consumer',
    }, port=port)
    try:
        yield process, url
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        log.close()


def run_case(jar, output, helper, scenario):
    directory = output/scenario
    directory.mkdir()
    topic = f'dataops-apply-local-{uuid.uuid4().hex}'
    baseline.command([*helper, 'create', topic], timeout=30)
    baseline.save(directory/'initial.json', baseline.reset_fixture())
    Source.calls, Source.active, Source.peak = [], 0, 0
    source = ThreadingHTTPServer(('127.0.0.1', 0), Source)
    threading.Thread(target=source.serve_forever, daemon=True).start()
    source_url = f'http://127.0.0.1:{source.server_port}'
    run_id = uuid.uuid4()
    port = baseline.free_port()

    def phase(name, server, fault='none'):
        return comparison.phase(jar, directory, name, server, source_url, run_id, fault, chunk_size=5,
                                collection_workers=2, extra_env={'REFRESH_EXPERIMENT_PACING': str(PACING)})

    evidence = {'topic': topic, 'run_id': str(run_id)}
    try:
        if scenario == 'before-publish':
            baseline.command(['docker', 'pause', BROKER], timeout=10)
            try:
                with app(jar, directory/'before', topic, port) as (process, server), ThreadPoolExecutor(1) as pool:
                    running = pool.submit(phase, 'interrupted', server)
                    try:
                        pending = wait_for(lambda: [row for row in outbox() if row['approved'] and not row['published']],
                                           'No committed approval while broker was paused')
                    finally:
                        process.kill()
                        process.wait(timeout=5)
                    interrupted = running.result(timeout=30)
                    assert interrupted['returncode'] != 0 and interrupted['database']['effect_count'] == 0
                    assert interrupted['chunk_progress']['committed_work_items'] == 0
                    evidence.update(interrupted=interrupted, pending_before_restart=pending)
            finally:
                baseline.command(['docker', 'unpause', BROKER], timeout=10)

        with app(jar, directory/'live', topic, port) as (_, server):
            if scenario == 'after-apply':
                interrupted = phase('interrupted', server, 'after_apply')
                assert interrupted['returncode'] == -9 and interrupted['database']['effect_count'] == 16
                comparison.verify_chunk_interruption(interrupted, 'after_apply', 5)
                evidence['interrupted'] = interrupted
            final = phase('finished', server)
            if scenario == 'before-publish':
                baseline.verify_final(final)
                totals = final['chunk_progress']['persisted_totals']
                assert final['summary']['jobStatus'] == 'COMPLETED' and final['summary']['pending'] == 0
                assert final['summary']['processingModel'] == 'CHUNK' and final['chunk_progress']['committed_work_items'] == 20
                assert totals['write_count'] == 20 and totals['rollback_count'] == 1
                assert [row['status'] for row in final['batch']['executions']] == ['FAILED', 'COMPLETED']
                assert len(final['chunk_progress']['execution_ids']) == 2
                assert next(row for row in final['summary']['steps'] if row['name'] == 'refresh-items')['checkpoint_ordinal'] == 20
            else:
                verify(final)
                if scenario == 'after-apply':
                    assert final['summary']['recoveredOrphan']
                    assert [row['status'] for row in final['batch']['executions']] == ['FAILED', 'COMPLETED']
            entries = outbox()
            published = [row for row in entries if row['published']]
            assert len(published) == 18 and sum(row['approved'] for row in published) == 34
            assert all(row['completed'] for row in entries)
            if scenario == 'before-publish':
                assert set(row['event_id'] for row in pending) <= {row['event_id'] for row in published}
            # 별도 Producer로 같은 이벤트를 보내 Consumer의 중복 처리를 검증한다.
            sample = published[0]
            event = dict(version=1, eventId=sample['event_id'], captureId=sample['capture_id'], storeId=sample['store_id'])
            offset = int(baseline.command([*helper, 'replay', topic, str(event['storeId']), json.dumps(event)], timeout=30))
            replay_log = f'Kafka 반영 결과 재사용 eventId={event["eventId"]} offset={offset}'
            wait_for(lambda: replay_log in (directory/'live/server.log').read_text(), 'Duplicate offset was not acknowledged')
            after = baseline.measure_state()
            assert after['effects'] == final['database']['effects'] and after['serving_hash'] == final['database']['serving_hash']
            assert outbox() == entries
            evidence.update(final=final, outbox=entries, duplicate_event=event, duplicate_offset=offset, after_duplicate=after)
        baseline.save(directory/'evidence.json', evidence)
        return evidence
    finally:
        source.shutdown()
        source.server_close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    output = parser.parse_args().output.resolve()
    output.mkdir(parents=True)
    jar = baseline.ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    with (Path(tempfile.gettempdir())/'bbang-dataops-1081-25481.lock').open('w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        postgres = baseline.guard()
        kafka = guard_broker()
        baseline.save(output/'manifest.json', dict(postgres=postgres, kafka=kafka,
            fixture_sha256=hashlib.sha256((baseline.HERE/'input.json').read_bytes()).hexdigest(),
            jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(), chunk_size=5, collection_workers=2,
            partitions=1, replication_factor=1))
        with (output/'migration.log').open('w') as log:
            subprocess.run(baseline.java_command(jar, 'sweetgirl.dataops.migration.DataopsMigrationMain'),
                           env=baseline.clean_env(), cwd=output, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
        helper = kafka_fixture(jar, output/'client')
        cases = [run_case(jar, output, helper, scenario) for scenario in ('normal', 'before-publish', 'after-apply')]
        assert len({case['final']['database']['serving_hash'] for case in cases}) == 1
    print(output)


if __name__ == '__main__':
    main()
