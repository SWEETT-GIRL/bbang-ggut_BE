import json
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refresh_item
from capture_spool import CaptureSpool


class ParallelCollectionTest(unittest.TestCase):
    def request(self, store):
        return dict(storeId=store, source='NAVER', externalId=str(store), observationId=str(uuid4()), attemptSeq=1)

    def test_network_waits_overlap_but_each_durable_original_keeps_its_identity(self):
        barrier = threading.Barrier(4, timeout=5)

        def fetch(external):
            barrier.wait()
            return refresh_item.sync_worker.FetchResult({'store': external}, False, 'SUCCESS')

        with tempfile.TemporaryDirectory() as root, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': root}), \
                patch.object(refresh_item.sync_worker, 'safe_server'), \
                patch.object(refresh_item.sync_worker, 'REQUEST_INTERVAL_SECONDS', 0), \
                patch.object(refresh_item.sync_worker, 'fetch_place', side_effect=fetch), \
                patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
            requests = [self.request(store) for store in range(1, 5)]
            with ThreadPoolExecutor(max_workers=4) as executor:
                pending = [executor.submit(refresh_item.execute, 'http://localhost', request,
                           Path(root) / f"receipt-{request['storeId']}.txt", phase='collect') for request in requests]
                for result in pending:
                    result.result(timeout=10)
            spool = CaptureSpool(root)
            for request in requests:
                record = spool.read(spool.path(request['observationId']))
                self.assertEqual(record['request']['payload'], {'store': request['externalId']})
                self.assertEqual(record['state'], 'PENDING')
                receipt = json.loads((Path(root) / f"receipt-{request['storeId']}.txt").read_text())
                self.assertEqual(receipt['requestDigest'], record['request_digest'])
            submit.assert_not_called()

    def test_concurrent_same_capture_reuses_first_durable_original(self):
        barrier = threading.Barrier(2, timeout=5)
        def fetch(external):
            index = barrier.wait()
            return refresh_item.sync_worker.FetchResult({'result': index}, False, 'SUCCESS')
        with tempfile.TemporaryDirectory() as root, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': root}), \
                patch.object(refresh_item.sync_worker, 'safe_server'), \
                patch.object(refresh_item.sync_worker, 'REQUEST_INTERVAL_SECONDS', 0), \
                patch.object(refresh_item.sync_worker, 'fetch_place', side_effect=fetch):
            request = self.request(1)
            with ThreadPoolExecutor(max_workers=2) as executor:
                pending = [executor.submit(refresh_item.execute, 'http://localhost', request,
                           Path(root) / f'receipt-{index}.txt', phase='collect') for index in range(2)]
                for result in pending:
                    result.result(timeout=10)
            self.assertEqual(len(list(Path(root).glob('*.json'))), 1)
            self.assertEqual((Path(root) / 'receipt-0.txt').read_text(), (Path(root) / 'receipt-1.txt').read_text())

    def test_concurrent_saves_respect_shared_quota_and_keep_previous_capture(self):
        with tempfile.TemporaryDirectory() as root:
            first = CaptureSpool(root, max_bytes=100000)
            body = {**self.request(1), 'payload': {'value': 'x' * 100}}
            record = first.retain(body['observationId'], body, {})
            size = first.path(record['capture_id']).stat().st_size
            barrier = threading.Barrier(2, timeout=5)
            def save(store):
                spool = CaptureSpool(root, max_bytes=size * 2 + 20)
                request = {**self.request(store), 'payload': {'value': 'x' * 100}}
                barrier.wait()
                try:
                    with spool.exclusive(timeout_seconds=1):
                        spool.retain(request['observationId'], request, {})
                    return 'saved'
                except OSError:
                    return 'full'
            with ThreadPoolExecutor(max_workers=2) as executor:
                results = list(executor.map(save, [2, 3]))
            self.assertCountEqual(results, ['saved', 'full'])
            self.assertEqual(first.read(first.path(record['capture_id'])), record)

    def test_lock_wait_is_bounded_and_original_default_remains_fail_fast(self):
        with tempfile.TemporaryDirectory() as root:
            with CaptureSpool(root).exclusive():
                for timeout in (0, 0.02):
                    with self.assertRaisesRegex(RuntimeError, 'another capture worker'):
                        with CaptureSpool(root).exclusive(timeout_seconds=timeout):
                            self.fail('Overlapping exclusive lock')


if __name__ == '__main__':
    unittest.main()
