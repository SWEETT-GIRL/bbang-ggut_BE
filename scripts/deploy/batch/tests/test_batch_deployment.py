"""배치 EC2 배포·실행 스크립트 — AWS 인증·네트워크 없이 검사한다."""
import base64
import gzip
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import deploy  # noqa: E402
import jdbc_env  # noqa: E402
import runner  # noqa: E402

IMAGE = 'kimnayoungg/bbang-ggut-be@sha256:' + 'a' * 64
PREFIX = '/sweetgirl/prod/v2/batch'
FIREBASE = json.dumps({'project_id': 'p', 'private_key': 'k', 'client_email': 'e'})


class FakeSsm:

    def __init__(self, values, types=None):
        self.values = values
        self.types = types or {}

    def get_parameters(self, Names, WithDecryption):
        assert WithDecryption and len(Names) <= 10
        return {'Parameters': [{'Name': name, 'Value': self.values[name], 'Type': self.types.get(name, 'SecureString')}
                               for name in Names if name in self.values]}


def parameters(**env):
    values = {f'{PREFIX}/env/{key}': 'value' for key in runner.REQUIRED}
    values.update({f'{PREFIX}/env/{key}': value for key, value in env.items()})
    values.update({f'{PREFIX}/firebase-service-account': FIREBASE,
                   f'{PREFIX}/dockerhub/username': 'kimnayoungg', f'{PREFIX}/dockerhub/token': 'token'})
    return values


class DeployTest(unittest.TestCase):

    def test_인스턴스_이미지_파라미터_경로를_검사한다(self):
        deploy.validate('i-0743d492943fec320', IMAGE, PREFIX)
        for bad in [('i-xyz', IMAGE, PREFIX), ('i-0743d492943fec320', 'kimnayoungg/bbang-ggut-be:latest', PREFIX),
                    ('i-0743d492943fec320', IMAGE, '/sweetgirl/prod/v2/was'), ('i-0743d492943fec320', IMAGE, PREFIX + '/')]:
            with self.assertRaises(ValueError, msg=bad):
                deploy.validate(*bad)

    def test_설치_스크립트는_이미지와_경로_runner_만_담는다(self):
        script = deploy.install_script(IMAGE, PREFIX)
        encoded = re.findall(r"printf '%s' '([A-Za-z0-9+/=]+)'", script)
        config = json.loads(base64.b64decode(encoded[0]))
        installed_runner = gzip.decompress(base64.b64decode(encoded[1]))

        self.assertEqual(config, {'region': 'ap-northeast-2', 'parameter_prefix': PREFIX, 'image': IMAGE})
        self.assertEqual(installed_runner, (Path(deploy.__file__).with_name('runner.py')).read_bytes())
        installed_notifications = gzip.decompress(base64.b64decode(encoded[2]))
        self.assertEqual(installed_notifications, (Path(deploy.__file__).with_name('batch_notifications.py')).read_bytes())
        self.assertIn('bbang-batch install', script)
        # 설정은 .next 로만 둔다 — pull 성공 전에는 config.json 을 건드리지 않는다
        self.assertIn("> /opt/bbang-batch/config.json.next", script)
        self.assertNotIn("> /opt/bbang-batch/config.json\n", script)
        self.assertNotIn('token', script.lower().replace('--password-stdin', ''))


class FakeDynamo:

    class exceptions:
        class ConditionalCheckFailedException(Exception):
            pass

    def __init__(self, owner=None):
        self.owner = owner
        self.puts = 0

    def put_item(self, TableName, Item, ConditionExpression):
        assert TableName == deploy.LOCK_TABLE and ConditionExpression == 'attribute_not_exists(lock_id)'
        self.puts += 1
        if self.owner is not None:
            raise self.exceptions.ConditionalCheckFailedException()
        self.owner = Item['owner']['S']

    def delete_item(self, TableName, Key, ConditionExpression, ExpressionAttributeNames, ExpressionAttributeValues):
        if self.owner != ExpressionAttributeValues[':owner']['S']:
            raise self.exceptions.ConditionalCheckFailedException()
        self.owner = None


class DeployLeaseTest(unittest.TestCase):

    def test_락_주인은_배포_접두어와_실행_번호다(self):
        self.assertEqual(deploy.lease_owner({'GITHUB_RUN_ID': '42', 'GITHUB_RUN_ATTEMPT': '2'}), 'github-deploy:42-2')

    def test_비어_있으면_잡고_내_락만_놓는다(self):
        dynamo = FakeDynamo()
        deploy.acquire_lease(dynamo, 'i-0743d492943fec320', 'github-deploy:1-1')
        self.assertEqual(dynamo.owner, 'github-deploy:1-1')

        deploy.release_lease(dynamo, 'i-0743d492943fec320', 'github-deploy:other')
        self.assertEqual(dynamo.owner, 'github-deploy:1-1')
        deploy.release_lease(dynamo, 'i-0743d492943fec320', 'github-deploy:1-1')
        self.assertIsNone(dynamo.owner)

    def test_예약_작업이_쥐고_있으면_기다리다_실패한다(self):
        dynamo = FakeDynamo(owner='arn:aws:states:ap-northeast-2:1:execution:sweetgirl-batch-lifecycle:x')
        with self.assertRaises(TimeoutError):
            deploy.acquire_lease(dynamo, 'i-0743d492943fec320', 'github-deploy:1-1', wait_seconds=0, poll_seconds=0)
        self.assertEqual(dynamo.puts, 1)


PREVIOUS = 'kimnayoungg/bbang-ggut-be@sha256:' + 'b' * 64
OLD_IMAGES = ['kimnayoungg/bbang-ggut-be@sha256:' + 'c' * 64, 'kimnayoungg/bbang-ggut-be@sha256:' + 'd' * 64]
HUB = {'username': 'hub-user', 'token': 'hub-token'}


class FakeDocker:
    """subprocess.run 대역 — docker images 는 주어진 목록을 돌려주고, 나머지는 기록만 한다."""

    def __init__(self, listed, fail_pull=False):
        self.listed = listed
        self.fail_pull = fail_pull
        self.calls = []

    def __call__(self, args, **kwargs):
        self.calls.append(list(args))
        if args[:2] == ['docker', 'images']:
            return subprocess.CompletedProcess(args, 0, stdout=''.join(f'{ref}\n' for ref in self.listed), stderr='')
        if args[:2] == ['docker', 'pull'] and self.fail_pull:
            raise subprocess.CalledProcessError(1, args)
        return subprocess.CompletedProcess(args, 0, stdout='', stderr='')


class RunnerInstallTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.base = Path(self.tmp.name)
        self.addCleanup(self.tmp.cleanup)

    def write(self, name, image):
        (self.base / name).write_text(json.dumps({'region': 'ap-northeast-2', 'parameter_prefix': PREFIX, 'image': image}))

    def test_현재와_다음_이미지만_남기고_pull_전에_지운다(self):
        self.write('config.json', PREVIOUS)
        self.write('config.json.next', IMAGE)
        docker = FakeDocker([PREVIOUS, *OLD_IMAGES, 'kimnayoungg/bbang-ggut-be@<none>'])

        runner.install_image(runner.load_next_config(self.base), HUB, base=self.base, run_command=docker)

        kinds = [call[1] for call in docker.calls]
        self.assertEqual(kinds, ['login', 'images', 'rmi', 'rmi', 'pull'])   # 정리가 pull 보다 먼저
        self.assertEqual([call[2] for call in docker.calls if call[1] == 'rmi'], OLD_IMAGES)
        self.assertEqual(docker.calls[-1], ['docker', 'pull', IMAGE])
        self.assertEqual(json.loads((self.base / 'config.json').read_text())['image'], IMAGE)
        self.assertFalse((self.base / 'config.json.next').exists())
        self.assertNotIn('hub-token', ' '.join(' '.join(call) for call in docker.calls))

    def test_pull_이_실패하면_config_json_은_현재_이미지_그대로다(self):
        self.write('config.json', PREVIOUS)
        self.write('config.json.next', IMAGE)
        docker = FakeDocker([PREVIOUS, *OLD_IMAGES], fail_pull=True)

        with self.assertRaises(subprocess.CalledProcessError):
            runner.install_image(runner.load_next_config(self.base), HUB, base=self.base, run_command=docker)

        self.assertEqual(json.loads((self.base / 'config.json').read_text())['image'], PREVIOUS)
        self.assertTrue((self.base / 'config.json.next').exists())

    def test_첫_설치는_현재_이미지_없이_다음_이미지만_남긴다(self):
        self.write('config.json.next', IMAGE)
        docker = FakeDocker(OLD_IMAGES)

        runner.install_image(runner.load_next_config(self.base), HUB, base=self.base, run_command=docker)

        self.assertEqual([call[2] for call in docker.calls if call[1] == 'rmi'], OLD_IMAGES)
        self.assertEqual(json.loads((self.base / 'config.json').read_text())['image'], IMAGE)

    def test_next_가_없으면_현재_config_로_재설치한다(self):
        self.write('config.json', PREVIOUS)
        docker = FakeDocker([PREVIOUS, *OLD_IMAGES])

        config = runner.load_next_config(self.base)
        runner.install_image(config, HUB, base=self.base, run_command=docker)

        self.assertEqual(config['image'], PREVIOUS)
        self.assertEqual([call[2] for call in docker.calls if call[1] == 'rmi'], OLD_IMAGES)
        self.assertEqual(json.loads((self.base / 'config.json').read_text())['image'], PREVIOUS)

    def test_digest_없는_줄과_남길_이미지는_지우지_않는다(self):
        listed = [IMAGE, PREVIOUS, 'kimnayoungg/bbang-ggut-be@<none>', *OLD_IMAGES]
        self.assertEqual(runner.images_to_remove(listed, {IMAGE, PREVIOUS}), OLD_IMAGES)
        self.assertEqual(runner.image_repository(IMAGE), 'kimnayoungg/bbang-ggut-be')


class RunnerArgumentsTest(unittest.TestCase):

    def test_작업_이름은_kebab_case_만_받는다(self):
        self.assertEqual(runner.container_args(['job', 'ranking-snapshot'])[:2], (['job', 'ranking-snapshot'], 'ranking-snapshot'))
        for bad in (['job'], ['job', 'a;rm -rf /'], ['job', 'Ranking'], ['job', 'a', 'b'], ['shell'], []):
            with self.assertRaises(ValueError, msg=bad):
                runner.container_args(bad)

    def test_dataops_명령은_스크립트_이름과_수집_제한을_받는다(self):
        self.assertEqual(runner.container_args(['dataops-nightly'])[0], ['dataops-nightly'])
        self.assertEqual(runner.container_args(['dataops-nightly', '6'])[0], ['dataops-nightly', '6'])
        command = ['dataops-nightly', '0.25', '20']
        docker, _ = runner.docker_run_args(IMAGE, '/tmp/app.env', '/tmp/firebase.json', '/opt/logs', command)
        self.assertEqual(docker[-4:], [IMAGE, *command])
        self.assertEqual(runner.container_args(['dataops', 'approve_fill_pending.py', '--max', '10'])[0],
                         ['dataops', 'approve_fill_pending.py', '--max', '10'])
        for bad in (['dataops-nightly', '6; reboot'], ['dataops-nightly', '0.25', '0'],
                    ['dataops-nightly', '0.25', '-1'], ['dataops-nightly', '0.25', '1.5'],
                    ['dataops-nightly', '0.25', '20; reboot'], ['dataops-nightly', '0.25', '20', 'extra'],
                    ['dataops', '../x.py'], ['dataops', 'run.sh'], ['dataops']):
            with self.assertRaises(ValueError, msg=bad):
                runner.container_args(bad)

    def test_docker_실행_인자(self):
        job, job_logs = runner.docker_run_args(IMAGE, '/tmp/x/app.env', '/tmp/x/firebase.json', '/opt/logs',
                                               ['job', 'ranking-snapshot'])
        nightly, nightly_logs = runner.docker_run_args(IMAGE, '/tmp/x/app.env', '/tmp/x/firebase.json', '/opt/logs',
                                                       ['dataops-nightly'])

        self.assertEqual(job[-3:], [IMAGE, 'job', 'ranking-snapshot'])
        self.assertIn('bbang-batch.job=ranking-snapshot', job)
        self.assertIn('--rm', job)
        self.assertNotIn('--stop-timeout', job)
        self.assertFalse(job_logs)
        self.assertTrue(nightly_logs)
        self.assertNotIn('--stop-timeout', nightly)
        self.assertIn('type=bind,source=/opt/logs,target=/app/dataops/dataops-logs', nightly)

    def test_kafka_run_gives_docker_time_to_drain_the_batch_and_kafka_workers(self):
        args, _ = runner.docker_run_args(IMAGE, '/tmp/app.env', '/tmp/firebase.json', '/opt/logs',
                                         ['dataops-nightly'], kafka_enabled=True)
        self.assertEqual(args[args.index('--stop-timeout') + 1], '75')


class NightlyEntrypointTest(unittest.TestCase):

    def test_실제_진입점이_건수_제한을_워커에_전달하고_잘못된_값을_거부한다(self):
        # 실제 Java/DB/수집 대신 프로세스 경계의 인자를 기록한다.
        entrypoint = Path(runner.__file__).with_name('entrypoint.sh')
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            python = root / 'python3'
            python.write_text('''#!/bin/bash
case "$1" in
    /app/jdbc_env.py|-c) exit 0 ;;
    scripts/weekly_refresh.py|scripts/freshness_cycle.py) printf '%s\\n' "$@" > "$DATAOPS_TEST_ARGUMENTS" ;;
    *) exit 99 ;;
esac
''')
            java = root / 'java'
            java.write_text('#!/bin/sh\nexec /bin/sleep 60\n')
            python.chmod(0o700)
            java.chmod(0o700)
            output = root / 'worker-arguments.txt'
            env = {**os.environ, 'PATH': str(root) + os.pathsep + os.environ['PATH'],
                   'DATAOPS_TEST_ARGUMENTS': str(output), 'DATAOPS_TEST_DIRECTORY': str(root)}
            # /app/dataops로의 이동만 격리 임시 디렉터리로 바꾼다.
            invocation = ['bash', '-c', 'cd() { builtin cd "$DATAOPS_TEST_DIRECTORY"; }; source "$@"',
                          'entrypoint-test', str(entrypoint), 'dataops-nightly', '0.25']
            result = subprocess.run([*invocation, '20'], env=env, capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(output.read_text().splitlines(), ['scripts/weekly_refresh.py', 'nightly',
                             '--crawl-hours', '0.25', '--server', 'http://127.0.0.1:8090', '--max-stores', '20'])
            full_env = {**env, 'DATAOPS_FULL_CYCLE_ENABLED': 'true'}
            result = subprocess.run([*invocation, '20'], env=full_env, capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(output.read_text().splitlines(), ['scripts/freshness_cycle.py', 'run',
                             '--crawl-hours', '0.25', '--server', 'http://127.0.0.1:8090', '--max-items', '20'])
            for selected_env, expected_hours in ((env, '6'), (full_env, '0.25')):
                result = subprocess.run(invocation[:-1], env=selected_env, capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(output.read_text().splitlines()[3], expected_hours)
            for arguments in (['0'], ['-1'], ['1.5'], ['20', 'extra']):
                with self.subTest(arguments=arguments):
                    result = subprocess.run([*invocation, *arguments], env=env,
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual(result.returncode, 64)


class RunnerParametersTest(unittest.TestCase):

    def test_kafka_is_enabled_only_for_refresh_with_automatic_apply(self):
        env = {key: 'value' for key in runner.DATAOPS_REQUIRED}
        env.update(DATAOPS_DB_URL='jdbc:postgresql://database/dataops?sslmode=require',
                   DATAOPS_AUTO_APPLY_DB_USERNAME='writer', DATAOPS_AUTO_APPLY_DB_PASSWORD='test',
                   DATAOPS_KAFKA_ENABLED='true', DATAOPS_KAFKA_BOOTSTRAP_SERVERS='broker:9092',
                   DATAOPS_KAFKA_TOPIC='automatic-apply')
        with self.assertRaisesRegex(ValueError, 'DATAOPS_KAFKA_GROUP_ID'):
            runner.execution_environment(env, ['dataops-nightly'])
        env['DATAOPS_KAFKA_GROUP_ID'] = 'apply-worker'
        self.assertEqual(runner.execution_environment(env, ['dataops-nightly'])['DATAOPS_KAFKA_ENABLED'], 'true')
        server = runner.execution_environment(env, ['dataops-server'])
        self.assertEqual(server['DATAOPS_KAFKA_ENABLED'], 'false')
        self.assertNotIn('DATAOPS_KAFKA_BOOTSTRAP_SERVERS', server)
        env['DATAOPS_AUTO_APPLY_ENABLED'] = 'false'
        with self.assertRaisesRegex(ValueError, 'requires automatic apply'):
            runner.execution_environment(env, ['dataops-nightly'])

    def test_image_sync_uses_dedicated_key_without_forwarding_admin_key(self):
        env = {key: 'value' for key in runner.DATAOPS_REQUIRED}
        env.update(DATAOPS_DB_URL='jdbc:postgresql://rds/dataops?sslmode=require',
                   DB_URL='jdbc:postgresql://rds/soboro', DATAOPS_PROD_DB_USERNAME='reader',
                   DATAOPS_PROD_DB_PASSWORD='test', DATA_GO_KR_SERVICE_KEY='test',
                   DATAOPS_AUTO_APPLY_DB_USERNAME='writer', DATAOPS_AUTO_APPLY_DB_PASSWORD='test',
                   DATAOPS_IMAGE_SYNC_ENABLED='true', ADMIN_API_KEY='old-admin-test-key')
        with self.assertRaises(ValueError): runner.execution_environment(env, ['dataops-cycle', 'run'])
        env.update(DATAOPS_IMAGE_SYNC_API_KEY='dedicated-image-test-key-32-characters', WAS_SERVER_URL='https://api.example.test')
        selected = runner.execution_environment(env, ['dataops-cycle', 'run'])
        self.assertNotIn('ADMIN_API_KEY', selected)
        self.assertEqual(selected['DATAOPS_IMAGE_SYNC_API_KEY'], env['DATAOPS_IMAGE_SYNC_API_KEY'])
        disabled = runner.execution_environment(env, ['job', 'example'])
        self.assertNotIn('DATAOPS_IMAGE_SYNC_API_KEY', disabled)
        self.assertEqual(disabled['DATAOPS_IMAGE_SYNC_ENABLED'], 'false')

    def test_전체_루프는_조회_계정을_요구하고_로컬_이관없이_원본을_영속_볼륨에_저장한다(self):
        env = {key: 'value' for key in runner.DATAOPS_REQUIRED}
        env.update(DATAOPS_DB_URL='jdbc:postgresql://rds/dataops?sslmode=require',
                   DATAOPS_FULL_CYCLE_ENABLED='true', DATAOPS_BASELINE_VERSION='20261105')
        with self.assertRaises(ValueError): runner.execution_environment(env, ['dataops-nightly'])
        env.update(DB_URL='jdbc:postgresql://rds/soboro?sslmode=require', DATAOPS_PROD_DB_USERNAME='reader',
                   DATAOPS_PROD_DB_PASSWORD='test', DATA_GO_KR_SERVICE_KEY='test',
                   DATAOPS_AUTO_APPLY_DB_USERNAME='dataops_writer', DATAOPS_AUTO_APPLY_DB_PASSWORD='test')
        self.assertEqual(runner.execution_environment(env, ['dataops-cycle'])['DATAOPS_PROD_DB_USERNAME'], 'reader')
        command = ['dataops-cycle', 'run', '--tracks', 'public', '--cycle-id', 'smoke']
        args, logs = runner.docker_run_args(IMAGE, '/tmp/app.env', '/tmp/firebase.json', '/opt/logs', command)
        self.assertTrue(logs)
        self.assertFalse(any('dataops-seed' in arg for arg in args))
        self.assertTrue(any('target=/app/dataops/dataops-logs' in arg for arg in args))
        self.assertEqual(args[-len(command):], command)
        env['DATAOPS_BASELINE_VERSION'] = '../other'
        with self.assertRaises(ValueError): runner.execution_environment(env, ['dataops-cycle'])

    def test_마이그레이션_계정은_마이그레이션_명령에만_전달한다(self):
        env = {'DATAOPS_DB_URL': 'jdbc:postgresql://db.internal/dataops?currentSchema=public&sslmode=require',
               'DATAOPS_DB_USERNAME': 'dataops_worker', 'DATAOPS_DB_PASSWORD': 'runtime', 'DATAOPS_API_KEY': 'api',
               'DATAOPS_MIGRATION_DB_USERNAME': 'dataops_migrator', 'DATAOPS_MIGRATION_DB_PASSWORD': 'ddl',
               'DB_PASSWORD': 'serving'}
        env.update(DATAOPS_AUTO_APPLY_DB_USERNAME='dataops_writer', DATAOPS_AUTO_APPLY_DB_PASSWORD='writer')
        migration = runner.execution_environment(env, ['dataops-migrate'])
        self.assertEqual(set(migration), {'DATAOPS_DB_URL'} | runner.MIGRATION_SECRETS)
        runtime = runner.execution_environment(env, ['dataops-nightly'])
        self.assertFalse(runner.MIGRATION_SECRETS & runtime.keys())
        self.assertFalse(runner.MIGRATION_SECRETS & runner.execution_environment(env, ['job', 'ranking-snapshot']).keys())

    def test_자동_반영은_별도_쓰기_계정_없이_조용히_수집만_하지_않는다(self):
        env = {key: 'value' for key in runner.DATAOPS_REQUIRED}
        env['DATAOPS_DB_URL'] = 'jdbc:postgresql://db/dataops?sslmode=require'
        with self.assertRaisesRegex(ValueError, 'DATAOPS_AUTO_APPLY_DB'):
            runner.execution_environment(env, ['dataops-nightly'])
        env.update(DATAOPS_AUTO_APPLY_DB_USERNAME='dataops_writer', DATAOPS_AUTO_APPLY_DB_PASSWORD='writer')
        self.assertEqual(runner.execution_environment(env, ['dataops-nightly'])['DATAOPS_AUTO_APPLY_ENABLED'], 'true')
        for command in (['job', 'ranking-snapshot'], ['dataops-server']):
            selected = runner.execution_environment(env, command)
            self.assertEqual(selected['DATAOPS_AUTO_APPLY_ENABLED'], 'false')
            self.assertNotIn('DATAOPS_AUTO_APPLY_DB_PASSWORD', selected)
        env['DATAOPS_AUTO_APPLY_ENABLED'] = 'false'
        self.assertNotIn('DATAOPS_AUTO_APPLY_DB_PASSWORD', runner.execution_environment(env, ['dataops-nightly']))

    def test_서비스_DB_또는_다른_스키마로_잘못_기동하지_않는다(self):
        env = {key: 'value' for key in runner.DATAOPS_REQUIRED | runner.MIGRATION_SECRETS}
        for url in ('jdbc:postgresql://db/soboro?currentSchema=dataops',
                    'jdbc:postgresql://db/dataops?currentSchema=other',
                    'jdbc:postgresql://db/dataops?user=sweetgirl'):
            env['DATAOPS_DB_URL'] = url
            for command in (['dataops-migrate'], ['dataops-nightly']):
                with self.assertRaises(ValueError):
                    runner.execution_environment(env, command)
        self.assertEqual(runner.container_args(['dataops-migrate']), (['dataops-migrate'], 'dataops-migrate', False))
        with self.assertRaises(ValueError):
            runner.container_args(['dataops-migrate', '--clean'])

    def test_허용한_이름만_읽고_필수값을_검사한다(self):
        env, firebase, hub = runner.load_parameters(FakeSsm(parameters(DATAOPS_API_KEY='k')), PREFIX)

        self.assertEqual(env['DATAOPS_API_KEY'], 'k')
        self.assertTrue(runner.REQUIRED <= env.keys())
        self.assertEqual(firebase['project_id'], 'p')
        self.assertEqual(hub['username'], 'kimnayoungg')

    def test_필수값이_없거나_SecureString_이_아니면_실패한다(self):
        values = parameters()
        del values[f'{PREFIX}/env/DB_URL']
        with self.assertRaisesRegex(ValueError, 'Missing runtime parameters'):
            runner.load_parameters(FakeSsm(values), PREFIX)
        with self.assertRaisesRegex(ValueError, 'SecureString'):
            runner.load_parameters(FakeSsm(parameters(), {f'{PREFIX}/env/DB_URL': 'String'}), PREFIX)

    def test_env_file_을_깨는_값은_거부한다(self):
        with self.assertRaisesRegex(ValueError, 'Invalid env-file value'):
            runner.load_parameters(FakeSsm(parameters(DATAOPS_API_KEY='a\nB=c')), PREFIX)

    def test_설정은_digest_고정_이미지와_batch_경로만_받는다(self):
        runner.validate_config({'region': 'ap-northeast-2', 'parameter_prefix': PREFIX, 'image': IMAGE})
        with self.assertRaises(ValueError):
            runner.validate_config({'region': 'ap-northeast-2', 'parameter_prefix': '/sweetgirl/prod/v2/was', 'image': IMAGE})


class JdbcEnvTest(unittest.TestCase):

    def test_Python_접속도_JDBC_TLS_정책을_유지한다(self):
        out = jdbc_env.exports({'DATAOPS_DB_URL': 'jdbc:postgresql://db:5432/dataops?currentSchema=public&sslmode=require'})
        self.assertIn('export DATAOPS_DB_NAME=dataops\n', out)
        self.assertIn('export DATAOPS_DB_SCHEMA=public\n', out)
        self.assertIn('export DATAOPS_DB_SSLMODE=require\n', out)
        with self.assertRaises(ValueError):
            jdbc_env.exports({'DATAOPS_DB_URL': 'jdbc:postgresql://db/dataops?sslmode=disable'})

    def test_JDBC_URL_을_Python_접속_변수로_푼다(self):
        out = jdbc_env.exports({
            'DATAOPS_DB_URL': 'jdbc:postgresql://db.internal:5432/soboro?currentSchema=dataops',
            'DATAOPS_DB_USERNAME': 'dataops_worker', 'DATAOPS_DB_PASSWORD': "p'w",
            'DB_URL': 'jdbc:postgresql://db.internal/soboro',
        })
        self.assertIn('export DATAOPS_DB_HOST=db.internal\n', out)
        self.assertIn('export DATAOPS_DB_SCHEMA=dataops\n', out)
        self.assertIn('export DATAOPS_DB_PASSWORD=\'p\'"\'"\'w\'\n', out)
        self.assertIn('export PROD_DB_PORT=5432\n', out)

    def test_값이_없으면_아무것도_내보내지_않고_이상한_URL_은_거부한다(self):
        self.assertEqual(jdbc_env.exports({}), '')
        with self.assertRaises(ValueError):
            jdbc_env.exports({'DB_URL': 'jdbc:postgresql://host/db;$(reboot)'})


if __name__ == '__main__':
    unittest.main()
