import importlib.util
import json
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('throughput_isolation', Path(__file__).with_name('isolation.py'))
isolation = importlib.util.module_from_spec(spec)
spec.loader.exec_module(isolation)


class DatabaseIsolationTest(unittest.TestCase):
    def baseline(self):
        return SimpleNamespace(PASSWORD='synthetic-only', MARKER='disposable',
            clean_env=lambda: {'DATAOPS_DB_URL':'jdbc:postgresql://127.0.0.1:25439/dataops',
                              'DB_URL':'jdbc:postgresql://127.0.0.1:25439/soboro'})

    def test_wrong_container_or_binding_is_rejected_before_database_access(self):
        for label, address, port in (('other','127.0.0.1','25481'),
                                    (isolation.LABEL,'0.0.0.0','25481'),
                                    (isolation.LABEL,'127.0.0.1','25439')):
            info = {'Config':{'Labels':{'bbang.dataops.experiment':label}},
                    'NetworkSettings':{'Ports':{'5432/tcp':[{'HostIp':address,'HostPort':port}]}}}
            baseline = self.baseline()
            isolation.configure(baseline)
            with patch.object(isolation.subprocess,'check_output',return_value=json.dumps([info])), \
                    patch.object(isolation.psycopg2,'connect') as connect:
                with self.assertRaises(RuntimeError):
                    baseline.guard()
                connect.assert_not_called()

    def test_server_environment_and_database_adapter_share_only_the_dedicated_port(self):
        baseline = self.baseline()
        isolation.configure(baseline)
        self.assertEqual(baseline.clean_env()['DATAOPS_DB_URL'],'jdbc:postgresql://127.0.0.1:25481/dataops')
        self.assertEqual(baseline.clean_env()['DB_URL'],'jdbc:postgresql://127.0.0.1:25481/soboro')
        with patch.object(isolation.psycopg2,'connect') as connect:
            with self.assertRaises(ValueError):
                baseline.connect('postgres')
            connect.assert_not_called()
            baseline.connect('dataops')
            self.assertEqual(connect.call_args.kwargs['port'],25481)
            self.assertEqual(connect.call_args.kwargs['host'],'127.0.0.1')


if __name__ == '__main__':
    unittest.main()
