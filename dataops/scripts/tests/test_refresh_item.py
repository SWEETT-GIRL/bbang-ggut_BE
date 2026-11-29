import json
import os
from pathlib import Path
import tempfile
import unittest
import sys
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refresh_item
from capture_spool import CaptureSpool


class RefreshItemTest(unittest.TestCase):
    def test_replay_preserves_capture_without_refetch_after_lost_ack(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}):
            request = dict(storeId=1, source='NAVER', externalId='2', observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            body = {**request, 'observedAt': '2026-11-29T00:00:00Z', 'payload': {'original': True}}
            CaptureSpool().retain(request['observationId'], body, {})
            receipt = {'captureId': request['observationId'], 'assessment': 'READY'}
            with patch.object(refresh_item.sync_worker, 'safe_server'), patch.object(refresh_item.sync_worker, 'fetch_place') as fetch, patch.object(refresh_item.sync_worker, 'submit_retained', return_value=receipt) as submit:
                refresh_item.execute('http://localhost', request, Path(directory)/'result.txt')
                fetch.assert_not_called()
                self.assertEqual(submit.call_args.args[1]['request'], body)
                self.assertEqual(json.loads((Path(directory)/'result.txt').read_text()), receipt)
                refresh_item.execute('http://localhost', request, Path(directory)/'result.txt')
                self.assertEqual(submit.call_count, 2)  # PENDING work reconciles even an existing local receipt.
                fetch.assert_not_called()

    def test_unusable_fetch_remains_incomplete_and_is_not_submitted(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}):
            request = dict(storeId=1, source='NAVER', externalId='2', observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            with patch.object(refresh_item.sync_worker, 'safe_server'), patch.object(refresh_item.sync_worker, 'fetch_place', return_value=refresh_item.sync_worker.FetchResult(None,True,'BLOCKED')), patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
                with self.assertRaises(RuntimeError): refresh_item.execute('http://localhost',request,Path(directory)/'result.txt')
                submit.assert_not_called()
                self.assertFalse((Path(directory)/'result.txt').exists())


if __name__ == '__main__': unittest.main()
