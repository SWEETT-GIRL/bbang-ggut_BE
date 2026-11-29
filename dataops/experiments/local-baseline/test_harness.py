"""Safety and evidence checks, independent of the destructive fixture reset."""
from contextlib import contextmanager
import json
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import make_fixture
import run


class ExperimentSafetyTest(unittest.TestCase):
    def test_pinned_input_matches_generator_and_expected_protected_cases(self):
        self.assertEqual(run.FIXTURE, make_fixture.fixture())
        self.assertEqual(len({r['store_id'] for r in run.ROWS}), 20)
        for row in run.ROWS:
            self.assertEqual(row['initial_phone'] == row['expected_phone'], row['kind'] == 'structure_changed')
        self.assertEqual(sum(r['kind'] == 'not_provided' for r in run.ROWS), 2)

    def test_unlabelled_container_is_rejected_before_any_database_connection(self):
        with patch.object(run, 'command', return_value=json.dumps([{'Config': {'Labels': {}}}])), patch.object(run, 'connect') as connect:
            with self.assertRaisesRegex(RuntimeError, 'Unlabelled'):
                run.guard()
            connect.assert_not_called()

    def test_non_loopback_published_port_is_rejected_before_any_database_connection(self):
        info = {'Config': {'Labels': {'bbang.dataops.experiment': 'local-baseline-v01'}},
                'NetworkSettings': {'Ports': {'5432/tcp': [{'HostIp': '0.0.0.0', 'HostPort': '25439'}]}}}
        with patch.object(run, 'command', return_value=json.dumps([info])), patch.object(run, 'connect') as connect:
            with self.assertRaisesRegex(RuntimeError, 'port binding'):
                run.guard()
            connect.assert_not_called()

    def test_arbitrary_database_name_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Unknown experiment'):
            run.connect('production')

    def test_external_source_is_rejected_without_creating_worker_output(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / 'worker'
            result = subprocess.run([sys.executable, str(run.HERE / 'worker.py'), '--source', 'https://example.com',
                                     '--server', 'http://127.0.0.1:1', '--output', str(destination)],
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 2)
            self.assertIn('loopback', result.stderr)
            self.assertFalse(destination.exists())

    def test_child_executes_frozen_worker_and_rejects_hash_mismatch(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            harness=root/'baseline-source/dataops/experiments/local-baseline/worker.py'
            source=root/'baseline-source/dataops/scripts/sync_worker.py'
            harness.parent.mkdir(parents=True);source.parent.mkdir(parents=True)
            source.write_text("VALUE = 'frozen'\n")
            harness.write_text("from pathlib import Path\nimport sys\nsys.path.insert(0,str(Path(__file__).resolve().parents[3]/'dataops/scripts'))\nimport sync_worker\ndef main():\n    print(sync_worker.VALUE)\n    return 0\n")
            (root/'sync_worker.py').write_text("raise AssertionError('Working copy was imported')\n")
            expected=hashlib.sha256(source.read_bytes()).hexdigest()
            evidence=root/'source.json'
            command=[sys.executable,'-c',run.WORKER_BOOTSTRAP,str(harness),expected,str(evidence)]
            result=subprocess.run(command,cwd=root,capture_output=True,text=True)
            self.assertEqual(result.returncode,0,result.stderr)
            self.assertEqual(result.stdout.strip(),'frozen')
            self.assertEqual(json.loads(evidence.read_text())['source'],str(source.resolve()))
            source.write_text("VALUE = 'changed'\n")
            result=subprocess.run(command,cwd=root,capture_output=True,text=True)
            self.assertNotEqual(result.returncode,0)
            self.assertIn('does not match pinned baseline',result.stderr)

    def test_process_success_is_not_sufficient_for_complete_business_result(self):
        result = {'returncode': 0, 'database': {'mismatches': [], 'missing_capture_store_ids': [9000009]}}
        with self.assertRaisesRegex(AssertionError, 'Unfinished'):
            run.verify_final(result)


if __name__ == '__main__':
    unittest.main()
