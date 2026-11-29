"""Count provenance across failed/repeated runs; no live database or collection."""
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from batch_execution import WorkflowRun, atomic_json, read_records
import freshness_cycle as cycle
import weekly_refresh as weekly
import spring_cycle
from batch_execution import metrics

ITEMS = dict(attempted=20, changed=7, unchanged=10, partial=1, held=1, failed=1)


class InvocationCountsTest(unittest.TestCase):
    def test_refresh_forwards_bounded_collection_options_and_keeps_defaults(self):
        with patch.object(spring_cycle, 'java_command', return_value=['java']), \
                patch.object(spring_cycle, 'invoke', return_value=1) as invoke:
            for chunk, workers in ((5,1),(10,4)):
                self.args.chunk_size, self.args.collection_workers = chunk, workers
                spring_cycle.refresh(self.root / f'options-{workers}', self.args, {'DATAOPS_AUTO_APPLY_ENABLED':'true'})
                command = invoke.call_args.args[0]
                self.assertEqual(command[command.index('--chunk-size')+1], str(chunk))
                self.assertEqual(command[command.index('--collection-workers')+1], str(workers))

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.logs = self.root / 'weekly'
        env = patch.dict(os.environ, {'DATAOPS_INVOCATION_ID': str(uuid4()), 'DATAOPS_PUSHGATEWAY_URL': '',
                                     'DATAOPS_AUTO_APPLY_ENABLED':'true', 'DATAOPS_CAPTURE_DIR': str(self.root/'captures')})
        env.start(); self.addCleanup(env.stop)
        log = patch.object(weekly, 'LOG_DIR', self.logs)
        log.start(); self.addCleanup(log.stop)
        self.args = SimpleNamespace(datasets=['bakeries'], queries=['빵집'], max_regions=5,
                                    max_items=20, server='http://127.0.0.1:8090', crawl_hours=.25)

    def invoke_refresh(self, code, items=None, reused=False):
        def worker(command, env, root):
            if items is not None:
                summary = root / 'spring-refresh/summary.json'
                atomic_json(summary, dict(items=items, itemsCurrent={key:0 for key in items} if reused else items,
                    reusedCompletedExecution=reused, jobStatus='COMPLETED' if code == 0 else 'FAILED'))
            return code
        with patch.object(spring_cycle, 'java_command', return_value=['java']), patch.object(spring_cycle, 'invoke', side_effect=worker):
            return cycle.execute_track('refresh', self.root / 'cycle', None, None, self.args, None)

    def test_invocation_prefix_is_validated_and_preserves_journal_reading(self):
        run = WorkflowRun(self.logs, 'nightly')
        with run: run.finish(0)
        identity = os.environ['DATAOPS_INVOCATION_ID']
        self.assertTrue(run.path.name.startswith(identity + '_'))
        self.assertEqual(read_records(self.logs / 'runs')[0][0]['invocation_id'], identity)
        with patch.dict(os.environ, {'DATAOPS_INVOCATION_ID': '../secret'}):
            local = WorkflowRun(self.logs, 'nightly')
            self.assertNotIn('invocation_id', local.record)
            self.assertEqual(local.path.parent, self.logs / 'runs')

    def test_item_failures_override_process_zero_and_failed_retry_has_no_old_counts(self):
        self.assertEqual(self.invoke_refresh(0, ITEMS), 1)
        self.assertEqual(self.invoke_refresh(1), 1)
        records = read_records(self.logs / 'runs')[0]
        self.assertEqual({key:records[0]['items_current'][key] for key in ITEMS}, ITEMS)
        self.assertNotIn('items_current', records[1])
        self.assertEqual(records[1]['items']['attempted'], 20)  # Explicit cycle artifact only.
        self.assertEqual(records[1]['status'], 'FAILED')

    def test_success_without_a_new_summary_cannot_reuse_old_cycle_result(self):
        self.invoke_refresh(1, ITEMS)
        with self.assertRaisesRegex(ValueError, 'this attempt summary'):
            self.invoke_refresh(0)
        record = read_records(self.logs / 'runs')[0][-1]
        self.assertEqual(record['status'], 'FAILED')
        self.assertNotIn('items_current', record)

    def test_completed_cycle_validation_preserves_actual_last_success(self):
        healthy = {**ITEMS, 'failed': 0, 'unchanged': 11}
        self.assertEqual(self.invoke_refresh(0, healthy), 0)
        before = metrics(self.logs/'runs', 'freshness-refresh')
        parent = WorkflowRun(self.logs, 'freshness-cycle')
        with parent:
            self.assertEqual(self.invoke_refresh(0, healthy, reused=True), 0)
            parent.finish(0)
        self.assertEqual(parent.record['skipped_tracks'], ['refresh'])
        after = metrics(self.logs/'runs', 'freshness-refresh')
        key = 'bbang_dataops_workflow_last_success_timestamp_seconds '
        self.assertEqual([line for line in before.splitlines() if line.startswith(key)],
                         [line for line in after.splitlines() if line.startswith(key)])

    def test_legacy_nightly_captures_partial_counts_and_marks_item_failures(self):
        def worker(script, *arguments):
            atomic_json(Path(arguments[arguments.index('--summary') + 1]), ITEMS)
            return 0, []
        execution = WorkflowRun(self.logs, 'nightly')
        with execution, patch.object(weekly, 'run_script', side_effect=worker):
            code, _ = weekly.crawl(self.args.server, .25, 20)
            execution.finish(code)
        self.assertEqual(code, 1)
        self.assertEqual(execution.record['items_current'], ITEMS)

    def test_verified_empty_worklist_is_a_completed_noop(self):
        empty = {key: 0 for key in ITEMS}
        self.assertEqual(self.invoke_refresh(0, empty), 0)
        record = read_records(self.logs / 'runs')[0][0]
        self.assertEqual(record['status'], 'COMPLETED')
        self.assertEqual({key:record['items_current'][key] for key in empty}, empty)
        self.assertIn('menu_source_not_provided', record['items_current'])
