"""복구 비교가 성공 종료와 실제 완료, 확정 진행과 외부 반영을 혼동하지 않는지 검사한다."""
import argparse
import copy
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('chunk_comparison', Path(__file__).with_name('compare.py'))
comparison = importlib.util.module_from_spec(spec)
spec.loader.exec_module(comparison)


def step(execution, identifier, read, write, commits):
    return dict(step_execution_id=identifier, job_execution_id=execution, step_name='refresh-items',
                status='COMPLETED', **dict.fromkeys(comparison.COUNTERS, 0)) | dict(
                    read_count=read, write_count=write, commit_count=commits)


def completed_state():
    return dict(summary=dict(processingModel='CHUNK', steps=[dict(name='refresh-items', checkpoint_ordinal=20)]),
                chunk_progress=dict(persisted_totals=dict.fromkeys(comparison.COUNTERS, 0) | dict(
                    read_count=20, write_count=20, commit_count=4), committed_work_items=20))


class ComparisonEvidenceTest(unittest.TestCase):
    def test_chunk_size_matches_coordinator_limits(self):
        self.assertEqual(comparison.positive_chunk_size('1'), 1)
        self.assertEqual(comparison.positive_chunk_size('100'), 100)
        for value in ('0', '101'):
            with self.subTest(value=value), self.assertRaises(argparse.ArgumentTypeError):
                comparison.positive_chunk_size(value)

    def test_source_snapshot_keeps_new_untracked_java_and_worker_and_rejects_missing_evidence(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)/'source'
            output = Path(directory)/'evidence'
            paths = ('batch/build/libs/batch.jar',
                     'batch/src/main/java/sweetgirl/dataops/refresh/RefreshItemReader.java',
                     'dataops/scripts/refresh_item.py',
                     'dataops/experiments/local-spring-batch/worker_probe.py')
            for relative in paths:
                path = root/relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(relative)
            jar = root/paths[0]
            with patch.object(comparison.baseline, 'ROOT', root):
                comparison.baseline.preserve_sources(output, jar)
                evidence = comparison.current_source_evidence(output, jar)
                self.assertEqual(evidence['required_file_count'], 4)
                manifest_path = output/evidence['path']
                hashes = json.loads(manifest_path.read_text())
                self.assertIn(paths[1], hashes)
                del hashes[paths[1]]
                manifest_path.write_text(json.dumps(hashes))
                with self.assertRaisesRegex(AssertionError, 'Measured source missing'):
                    comparison.current_source_evidence(output, jar)

    def test_restarts_aggregate_one_instance_and_fresh_empty_run_does_not_inherit_old_counts(self):
        batch = dict(executions=[dict(job_instance_id=1, job_execution_id=10),
                                dict(job_instance_id=1, job_execution_id=11)],
                     steps=[step(10, 100, 5, 5, 1), step(11, 101, 15, 15, 3)],
                     items=[dict(run_id='original', outcome='READY') for _ in range(20)],
                     contexts=[dict(step_execution_id=100, short_context='checkpoint5'),
                               dict(step_execution_id=101, short_context='checkpoint20')])
        resumed = comparison.chunk_progress(batch, 'original')
        self.assertEqual(resumed['persisted_totals']['write_count'], 20)
        self.assertEqual(resumed['execution_ids'], [10, 11])
        batch['executions'].append(dict(job_instance_id=2, job_execution_id=12))
        batch['steps'].append(step(12, 102, 0, 0, 1))
        batch['contexts'].append(dict(step_execution_id=102, short_context='checkpoint0'))
        fresh = comparison.chunk_progress(batch, 'new')
        self.assertEqual(fresh['persisted_totals']['write_count'], 0)
        self.assertEqual(fresh['committed_work_items'], 0)
        self.assertEqual([row['step_execution_id'] for row in fresh['contexts']], [102])

    def test_killed_chunk_can_have_external_effects_ahead_of_persisted_progress_without_rollback_counter(self):
        interrupted = dict(chunk_progress=dict(persisted_totals=dict(read_count=5, write_count=5, rollback_count=0),
                                               committed_work_items=5), database=dict(capture_count=8))
        comparison.verify_chunk_interruption(interrupted, 'after_apply', 5)
        interrupted['database']['capture_count'] = 5
        comparison.verify_chunk_interruption(interrupted, 'after_spool', 5)
        interrupted['chunk_progress']['committed_work_items'] = 7
        with self.assertRaises(AssertionError):
            comparison.verify_chunk_interruption(interrupted, 'after_spool', 5)

    def test_checkpoint_at_end_does_not_hide_missing_writer_results(self):
        state = completed_state()
        comparison.verify_chunk_completion(state)
        state['chunk_progress']['persisted_totals']['write_count'] = 18
        with self.assertRaises(AssertionError):
            comparison.verify_chunk_completion(state)

    def test_policy_hold_cannot_be_silently_counted_as_filtered_completion(self):
        state = completed_state()
        state['chunk_progress']['persisted_totals']['filter_count'] = 2
        with self.assertRaises(AssertionError):
            comparison.verify_chunk_completion(state)

    def test_phase_statistics_report_unfinished_data_even_when_process_returned_success(self):
        first = dict(seconds=2.0, returncode=0, fetch_calls=12, snapshot_posts=13, auto_apply_posts=12,
                     database=dict(capture_count=18, effect_count=30, missing_capture_store_ids=[9000009, 9000010],
                                   duplicate_effect_count=0, mismatches=[dict(store_id=9000009)]))
        second = copy.deepcopy(first)
        second['seconds'] = 4.0
        summary = comparison.phase_statistics([first, second])
        self.assertEqual(summary['median_seconds'], 3.0)
        self.assertEqual(summary['observed']['missing_store_count']['median'], 2)
        self.assertEqual(summary['observed']['mismatch_count']['maximum'], 1)
        self.assertNotIn('persisted_write_count', summary['observed'])


if __name__ == '__main__':
    unittest.main()
