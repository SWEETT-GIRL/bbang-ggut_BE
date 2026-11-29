"""외부 호출과 DB 초기화 없이 실험 증거 판정을 검증한다."""
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('cycle_harness',HERE/'run.py')
cycle=importlib.util.module_from_spec(spec);spec.loader.exec_module(cycle)
spec=importlib.util.spec_from_file_location('full_cli_harness',HERE/'verify_cli.py')
cli=importlib.util.module_from_spec(spec);spec.loader.exec_module(cli)


class CycleEvidenceTest(unittest.TestCase):
    def test_missing_and_zombie_workers_are_stopped_but_live_workers_hit_deadline(self):
        for result in (SimpleNamespace(returncode=1,stdout=''),SimpleNamespace(returncode=0,stdout='Z+')):
            with patch.object(cycle.subprocess,'run',return_value=result): cycle.wait_worker_stopped(123)
        with patch.object(cycle.subprocess,'run',return_value=SimpleNamespace(returncode=0,stdout='S')), \
                patch.object(cycle.time,'monotonic',side_effect=[0,0,6]),patch.object(cycle.time,'sleep'):
            with self.assertRaisesRegex(AssertionError,'remains alive'): cycle.wait_worker_stopped(123)

    def test_wrong_closure_status_cannot_pass_with_correct_identity(self):
        proposal=dict(store_id=103,status='PENDING',new_value=dict(status='DELETED',mgmtNo='CLOSE-1',evidence='HTTP_ABSENT'))
        cycle.verify_closure_proposal([proposal])
        proposal['new_value']['status']='ACTIVE'
        with self.assertRaises(AssertionError): cycle.verify_closure_proposal([proposal])

    def test_unknown_scenario_is_rejected_before_fixture_setup(self):
        with tempfile.TemporaryDirectory() as directory,patch.object(cycle.baseline,'guard') as guard:
            output=Path(directory)/'must-not-exist'
            with patch.object(sys,'argv',['run.py','--output',str(output),'--scenarios','after_aply']):
                with self.assertRaises(SystemExit) as failure: cycle.main()
            self.assertEqual(failure.exception.code,2)
            guard.assert_not_called()
            self.assertFalse(output.exists())

    def test_after_apply_requires_the_actual_boundary_and_confirmed_receipt(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            receipt={'automaticApply':dict(applied=1,alreadyApplied=0,failed=0,unknown=0)}
            marker=dict(boundary='after_apply',receipt=receipt)
            (root/'crash.json').write_text(json.dumps(marker));cli.verify_after_apply_fault(root)
            for invalid in (dict(boundary='after_spool',receipt=receipt),dict(boundary='after_apply'),
                            dict(boundary='after_apply',receipt={'automaticApply':dict(applied=1,alreadyApplied=0,failed=0,unknown=1)})):
                (root/'crash.json').write_text(json.dumps(invalid))
                with self.assertRaises(AssertionError):cli.verify_after_apply_fault(root)
