import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import sync_worker as worker
from capture_spool import CaptureSpool


class AutomaticApplyTest(unittest.TestCase):
    def record(self, spool):
        return spool.retain('7ba801cd-c154-4b7f-93d4-0dc600657c50', {'storeId': 1, 'source': 'NAVER', 'payload': {},
                            'externalId': '123', 'observationId': '7ba801cd-c154-4b7f-93d4-0dc600657c50',
                            'observedAt': '2026-11-27T00:00:00Z'}, {'kind': 'SUCCESS'})

    def receipt(self, **counts):
        return {'captureId': '7ba801cd-c154-4b7f-93d4-0dc600657c50', 'applied': 1, 'alreadyApplied': 0, 'held': 0,
                'failed': 0, 'unknown': 0, **counts}

    def test_apply_timeout_retains_identity_then_resumes_before_new_crawl(self):
        with tempfile.TemporaryDirectory() as root:
            spool = CaptureSpool(Path(root) / 'captures')
            record = self.record(spool)
            response = Mock(status_code=200)
            response.json.return_value = {'data': self.receipt(applied=0, alreadyApplied=1)}
            with patch.object(worker, 'submit_snapshot', return_value={'captureId': '7ba801cd-c154-4b7f-93d4-0dc600657c50', 'assessment': 'READY', 'changed': True}), \
                 patch.object(worker.requests, 'post', side_effect=worker.requests.Timeout()):
                self.assertEqual(worker.run('http://unused', 1, 1, 0, 0, spool=spool, auto_apply=True), 1)
            self.assertEqual(len(list(spool.pending())), 1)
            with patch.object(worker, 'submit_snapshot', return_value={'captureId': '7ba801cd-c154-4b7f-93d4-0dc600657c50', 'assessment': 'READY', 'changed': True}), \
                 patch.object(worker.requests, 'post', return_value=response) as post, \
                 patch.object(worker, 'fetch_due', return_value=[]):
                summary = Path(root) / 'summary.json'
                self.assertEqual(worker.run('http://unused', 1, 1, 0, 0, spool=spool, summary_path=summary, auto_apply=True), 0)
            self.assertEqual(list(spool.pending()), [])
            self.assertIn('/7ba801cd-c154-4b7f-93d4-0dc600657c50/auto-apply', post.call_args.args[0])
            self.assertEqual(json.loads(summary.read_text())['auto_apply_already_applied'], 1)

    def test_unknown_is_recorded_and_exits_nonzero_without_retrying_it(self):
        with tempfile.TemporaryDirectory() as root:
            spool = CaptureSpool(Path(root) / 'captures')
            self.record(spool)
            response = Mock(status_code=200)
            response.json.return_value = {'data': self.receipt(applied=0, unknown=1)}
            with patch.object(worker, 'submit_snapshot', return_value={'captureId': '7ba801cd-c154-4b7f-93d4-0dc600657c50', 'assessment': 'READY', 'changed': True}), \
                 patch.object(worker.requests, 'post', return_value=response), \
                 patch.object(worker, 'fetch_due', return_value=[]):
                self.assertEqual(worker.run('http://unused', 1, 1, 0, 0, spool=spool, auto_apply=True), 1)
            self.assertEqual(list(spool.pending()), [])

    def test_exclusion_receipt_is_counted_without_writes_or_holds(self):
        with tempfile.TemporaryDirectory() as root:
            spool = CaptureSpool(Path(root) / 'captures')
            self.record(spool)
            response = Mock(status_code=200)
            response.json.return_value = {'data': self.receipt(applied=0, excluded=2, items=[
                {'status': 'EXCLUDED', 'reason': 'BEVERAGE_MENU_EXCLUDED'},
                {'status': 'EXCLUDED', 'reason': 'MIXED_MENU_SET_EXCLUDED'}])}
            with patch.object(worker, 'submit_snapshot', return_value={'captureId': self.receipt()['captureId'], 'assessment': 'READY'}), \
                 patch.object(worker.requests, 'post', return_value=response), \
                 patch.object(worker, 'fetch_due', return_value=[]):
                summary = Path(root) / 'summary.json'
                self.assertEqual(worker.run('http://unused', 1, 1, 0, 0, spool=spool, summary_path=summary, auto_apply=True), 0)
            counts = json.loads(summary.read_text())
            self.assertEqual(counts['auto_apply_excluded'], 2)
            self.assertEqual(counts['auto_apply_held'], 0)
            self.assertEqual(counts['auto_apply_applied'], 0)

    def test_invalid_exclusion_total_never_acknowledges(self):
        with tempfile.TemporaryDirectory() as root:
            spool = CaptureSpool(Path(root) / 'captures')
            record = self.record(spool)
            response = Mock(status_code=200)
            for count in (None, -1, True, 0, '1'):
                response.json.return_value = {'data': self.receipt(excluded=count, items=[{'status': 'EXCLUDED'}])}
                with patch.object(worker, 'submit_snapshot', return_value={}), patch.object(worker.requests, 'post', return_value=response):
                    with self.assertRaises(ValueError): worker.submit_retained('unused', record, auto_apply=True)
            self.assertEqual(len(list(spool.pending())), 1)

    def test_missing_capability_never_silently_falls_back_to_collection_only(self):
        response = Mock()
        response.json.return_value = {'data': {'captureProtocol': 1, 'wholeObservationHold': True,
                                              'menuScopedHold': True, 'writesEnabled': False}}
        with patch.object(worker.requests, 'get', return_value=response):
            with self.assertRaises(RuntimeError): worker.safe_server('http://unused', auto_apply=True)

    def test_capture_mismatch_does_not_acknowledge(self):
        with tempfile.TemporaryDirectory() as root:
            spool = CaptureSpool(Path(root) / 'captures')
            record = self.record(spool)
            response = Mock(status_code=200)
            response.json.return_value = {'data': self.receipt(captureId='another')}
            with patch.object(worker, 'submit_snapshot', return_value={'captureId': '7ba801cd-c154-4b7f-93d4-0dc600657c50', 'assessment': 'PARTIAL'}), \
                 patch.object(worker.requests, 'post', return_value=response):
                with self.assertRaises(ValueError): worker.submit_retained('http://unused', record, auto_apply=True)
            self.assertEqual(len(list(spool.pending())), 1)

    def test_queued_result_is_polled_without_reposting(self):
        receipt = self.receipt()
        queued = Mock(status_code=202)
        queued.json.return_value = {'data': {'captureId': receipt['captureId'], 'status': 'QUEUED'}}
        complete = Mock(status_code=200)
        complete.json.return_value = {'data': receipt}
        with patch.object(worker.requests, 'post', return_value=queued) as post, \
             patch.object(worker.requests, 'get', side_effect=[queued, complete]) as get, \
             patch.object(worker.time, 'sleep'):
            self.assertEqual(worker.await_auto_apply('http://unused', receipt['captureId']), receipt)
        post.assert_called_once()
        self.assertEqual(get.call_count, 2)
