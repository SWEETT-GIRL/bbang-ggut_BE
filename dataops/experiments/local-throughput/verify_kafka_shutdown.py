"""동일 입력 20개로 Kafka 반영 도중의 SIGTERM과 SIGKILL을 비교한다."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager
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

from run import PACING, Source, baseline, comparison
from verify_kafka_apply import BROKER, app, guard_broker, kafka_fixture, outbox, wait_for


FIRST_STORE = 9000001


@contextmanager
def lock_row(database, sql, value):
    with closing(baseline.connect(database)) as connection, connection.cursor() as cursor:
        cursor.execute(sql, (value,))
        assert cursor.fetchone(), 'Fixture row is missing'
        yield connection


def first_event():
    return next((entry for entry in outbox() if entry['store_id'] == FIRST_STORE), None)


def phone_write_waiting():
    claimed = baseline.query('dataops', """SELECT id FROM change_proposal
        WHERE store_id=%s AND target='store.phone' AND status='APPLYING'""", (FIRST_STORE,))
    blocked = baseline.query('soboro', """SELECT pid FROM pg_stat_activity
        WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE %s""", ('UPDATE store SET phone = %',))
    event = first_event()
    return event if claimed and blocked and event and event['published'] else None


def offset(helper, topic):
    return int(baseline.command([*helper, 'offset', topic], timeout=30))


def send_term(process, log):
    process.terminate()
    wait_for(lambda: 'Kafka 작업 종료 대기' in log.read_text(), 'Kafka did not start draining', timeout=10)
    assert process.poll() is None


def interrupt(process, log, store_lock, event, scenario):
    if scenario == 'before':
        process.terminate()
        process.wait(timeout=20)
        return
    if scenario == 'term-after-claim':
        send_term(process, log)
        assert baseline.measure_state()['effect_count'] == 0
        store_lock.rollback()
        process.wait(timeout=20)
        return

    with lock_row('dataops', 'SELECT event_id FROM response_auto_apply_outbox WHERE event_id=%s FOR UPDATE',
                  event['event_id']) as result_lock:
        store_lock.rollback()
        wait_for(lambda: baseline.measure_state()['effect_count'] == 2, 'First event did not write both changes')
        # 일시 정지 중에 소켓에 쌓인 오프셋 요청은 재개 직후 처리될 수 있다.
        broker_stop, broker_start = ('stop', 'start') if scenario == 'kill-after-result' else ('pause', 'unpause')
        baseline.command(['docker', broker_stop, BROKER], timeout=20)
        try:
            result_lock.rollback()
            wait_for(lambda: first_event()['completed'], 'Result was not committed while Kafka was paused')
            if scenario == 'kill-after-result':
                process.kill()
                process.wait(timeout=5)
            else:
                send_term(process, log)
        finally:
            baseline.command(['docker', broker_start, BROKER], timeout=20)
    process.wait(timeout=20)


def run_case(jar, directory, helper, scenario):
    directory.mkdir()
    topic = f'dataops-apply-local-{uuid.uuid4().hex}'
    baseline.command([*helper, 'create', topic], timeout=30)
    baseline.save(directory/'initial.json', baseline.reset_fixture())
    Source.calls, Source.active, Source.peak = [], 0, 0
    source = ThreadingHTTPServer(('127.0.0.1', 0), Source)
    server_thread = threading.Thread(target=source.serve_forever, daemon=True)
    server_thread.start()
    source_url = f'http://127.0.0.1:{source.server_port}'
    port, run_id = baseline.free_port(), uuid.uuid4()

    def phase(name, server):
        return comparison.phase(jar, directory, name, server, source_url, run_id, chunk_size=5,
                                collection_workers=2, extra_env={'REFRESH_EXPERIMENT_PACING': str(PACING)})

    try:
        with app(jar, directory/'first-app', topic, port) as (process, server), ThreadPoolExecutor(1) as pool:
            with lock_row('soboro', 'SELECT id FROM store WHERE id=%s FOR UPDATE', FIRST_STORE) as store_lock:
                running = pool.submit(phase, 'interrupted', server)
                event = wait_for(phone_write_waiting, 'Consumer did not reach the claimed serving write')
                before_offset = offset(helper, topic)
                assert before_offset == 0 and baseline.measure_state()['effect_count'] == 0
                started = time.monotonic()
                interrupt(process, directory/'first-app/server.log', store_lock, event, scenario)
                shutdown_seconds = time.monotonic() - started
            interrupted = running.result(timeout=30)

        stopped_offset = offset(helper, topic)
        stopped_event = first_event()
        stopped_db = baseline.measure_state()
        if scenario == 'before':
            assert stopped_offset == 0
            assert not stopped_event['completed'] or stopped_event['result']['unknown'] > 0
        else:
            expected_offset = 0 if scenario == 'kill-after-result' else 1
            assert stopped_db['effect_count'] == 2 and stopped_event['result']['unknown'] == 0
            assert stopped_event['completed'] and stopped_offset == expected_offset, (stopped_event, stopped_offset)
            if scenario.startswith('term-'):
                log = (directory/'first-app/server.log').read_text()
                assert 'Kafka 작업 종료 완료' in log and 'InterruptException' not in log

        with app(jar, directory/'restart-app', topic, port) as (_, server):
            resumed = phase('resumed', server)
            summary = json.loads((directory/'work/summary.json').read_text())
            final_event = first_event()
            final_offset = offset(helper, topic)
            if scenario == 'before':
                assert resumed['returncode'] != 0 and final_event['result']['unknown'] >= 1 and summary['pending'] > 0
                assert resumed['database']['duplicate_effect_count'] == 0
            else:
                baseline.verify_final(resumed)
                assert summary['jobStatus'] == 'COMPLETED' and summary['pending'] == 0
                assert resumed['chunk_progress']['committed_work_items'] == 20 and final_offset == 18
                assert all(entry['completed'] and entry['result']['unknown'] == 0 for entry in outbox())
                assert final_event == stopped_event
                if scenario == 'kill-after-result':
                    assert f"Kafka 반영 결과 재사용 eventId={event['event_id']} offset=0" in (
                        directory/'restart-app/server.log').read_text()
        result = dict(topic=topic, run_id=str(run_id), shutdown_seconds=shutdown_seconds, interrupted=interrupted,
                      before_offset=before_offset, stopped_offset=stopped_offset, stopped_event=stopped_event,
                      stopped_db=stopped_db, final_offset=final_offset, final_event=final_event, resumed=resumed,
                      summary=summary)
        baseline.save(directory/'evidence.json', result)
        return result
    finally:
        source.shutdown()
        source.server_close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--before-jar', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    before = args.before_jar.resolve(strict=True)
    after = baseline.ROOT/'batch/build/libs/batch-0.0.1-SNAPSHOT.jar'
    with (Path(tempfile.gettempdir())/'bbang-dataops-1081-25481.lock').open('w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        postgres, kafka = baseline.guard(), guard_broker()
        baseline.save(output/'manifest.json', dict(postgres=postgres, kafka=kafka, chunk_size=5, collection_workers=2,
            fixture_sha256=hashlib.sha256((baseline.HERE/'input.json').read_bytes()).hexdigest(),
            before_jar_sha256=hashlib.sha256(before.read_bytes()).hexdigest(),
            after_jar_sha256=hashlib.sha256(after.read_bytes()).hexdigest()))
        with (output/'migration.log').open('w') as log:
            subprocess.run(baseline.java_command(after, 'sweetgirl.dataops.migration.DataopsMigrationMain'),
                           env=baseline.clean_env(), cwd=output, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
        helper = kafka_fixture(after, output/'client')
        run_case(before, output/'before', helper, 'before')
        fixed = [run_case(after, output/scenario, helper, scenario)
                 for scenario in ('term-after-claim', 'term-after-result', 'kill-after-result')]
        assert len({result['resumed']['database']['serving_hash'] for result in fixed}) == 1
    print(output)


if __name__ == '__main__':
    main()
