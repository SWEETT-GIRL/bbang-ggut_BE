import os
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import menu_image_sync as images


def response(body, code=200):
    result = Mock(status_code=code)
    result.json.return_value = body
    return result


class MenuImageSyncTest(unittest.TestCase):
    def setUp(self):
        self.environment = patch.dict(os.environ, {
            'DATAOPS_IMAGE_SYNC_ENABLED': 'true', 'DATAOPS_IMAGE_SYNC_API_KEY': 'image-test-key-' + 'x' * 32,
            'WAS_SERVER_URL': 'http://127.0.0.1:8080', 'DATAOPS_API_KEY': 'local-only-dataops-key',
            'ADMIN_API_KEY': 'different-admin-key'})
        self.environment.start()
        self.addCleanup(self.environment.stop)
        self.request = {'requestId': 'same-request', 'menuId': 10, 'sourceUrls': ['https://ldb-phinf.pstatic.net/photo']}
        self.plan = {'data': {'captureId': 'capture', 'requests': [self.request], 'holds': [], 'reason': None}}

    def receipt(self, state, **changes):
        return {'requestId': 'same-request', 'menuId': 10, 'status': state, 'reason': None,
                'prepared': 1, 'ready': int(state == 'COMPLETED'), 'cleanupPending': 0, **changes}

    @patch.object(images.requests, 'get')
    @patch.object(images.requests, 'post')
    def test_timeout_and_restart_use_same_request_and_wait_for_cleanup(self, post, get):
        post.side_effect = [response(self.plan), response(self.receipt('WAITING'), 202)]
        get.return_value = response(self.receipt('WAITING'))
        with self.assertRaisesRegex(RuntimeError, 'pending'):
            images.synchronize('http://localhost:18080', 'capture', timeout_seconds=0)
        first = post.call_args_list[1].kwargs['json']
        post.reset_mock()
        post.side_effect = [response(self.plan), response(self.receipt('CLEANUP', cleanupPending=1), 202)]
        get.return_value = response(self.receipt('COMPLETED'))
        result = images.synchronize('http://localhost:18080', 'capture', timeout_seconds=0)
        self.assertEqual(first, post.call_args_list[1].kwargs['json'])
        self.assertEqual(1, result['completed'])
        self.assertEqual(0, result['pending'])
        self.assertNotIn('X-DataOps-Image-Key', post.call_args_list[0].kwargs['headers'])
        self.assertNotIn('X-Dataops-Key', post.call_args_list[1].kwargs['headers'])
        self.assertFalse(post.call_args_list[1].kwargs['allow_redirects'])

    @patch.object(images.requests, 'post')
    def test_completed_duplicate_is_reused_without_polling(self, post):
        post.side_effect = [response(self.plan), response(self.receipt('COMPLETED'), 202)]
        with patch.object(images.requests, 'get') as get:
            self.assertEqual(1, images.synchronize('http://localhost:18080', 'capture')['completed'])
            get.assert_not_called()

    @patch.object(images.requests, 'post')
    def test_missing_images_are_reported_separately_from_structural_holds(self, post):
        post.return_value = response({'data': {'captureId': 'capture', 'requests': [], 'reason': None,
            'holds': [{'menuId': 10, 'reason': 'IMAGE_NOT_PROVIDED'}, {'menuId': 11, 'reason': 'IMAGE_STRUCTURE_CHANGED'}]}})
        result = images.synchronize('http://localhost:18080', 'capture')
        self.assertEqual((1, 1, 0), (result['notProvided'], result['held'], result['requested']))

    @patch.object(images.requests, 'post')
    def test_foreign_receipt_and_redirect_are_rejected(self, post):
        post.side_effect = [response(self.plan), response(self.receipt('COMPLETED', menuId=99), 202)]
        with self.assertRaises(ValueError):
            images.synchronize('http://localhost:18080', 'capture')
        post.side_effect = [response(self.plan), response({}, 302)]
        with self.assertRaises(RuntimeError):
            images.synchronize('http://localhost:18080', 'capture')

    @patch.object(images.requests, 'get')
    @patch.object(images.requests, 'post')
    def test_store_and_menu_receipts_are_both_confirmed_before_checkpoint(self, post, get):
        store = {'requestId': 'store-request', 'storeId': 1, 'sourceUrls': ['https://ldb-phinf.pstatic.net/store'], 'replaceMissing': False}
        self.plan['data']['storeRequests'] = [store]
        self.plan['data']['storeHolds'] = []
        store_receipt = {'requestId': 'store-request', 'storeId': 1, 'status': 'CLEANUP', 'prepared': 1, 'ready': 1, 'cleanupPending': 1}
        post.side_effect = [response(self.plan), response(self.receipt('COMPLETED'), 202), response(store_receipt, 202)]
        get.return_value = response(store_receipt)
        with self.assertRaisesRegex(RuntimeError, 'pending'):
            images.synchronize('http://localhost:18080', 'capture', timeout_seconds=0)
        self.assertTrue(post.call_args_list[2].args[0].endswith('/store-images'))
        post.side_effect = [response(self.plan), response(self.receipt('COMPLETED'), 202), response(store_receipt, 202)]
        get.return_value = response(dict(store_receipt, status='COMPLETED', cleanupPending=0))
        result = images.synchronize('http://localhost:18080', 'capture', timeout_seconds=0)
        self.assertEqual(2, result['completed'])
        self.assertEqual(1, result['byTarget']['store']['completed'])
        self.assertEqual(1, result['byTarget']['menu']['completed'])

    @patch.object(images.requests, 'post')
    def test_store_missing_and_partial_holds_are_counted_separately(self, post):
        post.return_value = response({'data': {'captureId': 'capture', 'requests': [], 'holds': [],
            'storeRequests': [], 'storeHolds': [{'storeId': 1, 'reason': 'IMAGE_NOT_PROVIDED'},
                                               {'storeId': 2, 'reason': 'STORE_IMAGE_LIST_PARTIAL'}]}})
        result = images.synchronize('http://localhost:18080', 'capture')
        self.assertEqual(1, result['byTarget']['store']['notProvided'])
        self.assertEqual(1, result['byTarget']['store']['held'])

    @patch.object(images.requests, 'post')
    def test_stale_capture_without_saved_plan_is_never_acknowledged(self, post):
        post.return_value = response({'data': {'captureId': 'capture', 'requests': [], 'holds': [], 'reason': 'STALE_OBSERVATION'}})
        with self.assertRaisesRegex(RuntimeError, 'Stale image observation'):
            images.synchronize('http://localhost:18080', 'capture')

    @patch.object(images.requests, 'post')
    def test_foreign_store_receipt_is_rejected(self, post):
        self.plan['data']['requests'] = []
        self.plan['data']['storeRequests'] = [{'requestId': 'store-request', 'storeId': 1, 'sourceUrls': []}]
        post.side_effect = [response(self.plan), response({'requestId': 'store-request', 'storeId': 2, 'status': 'COMPLETED',
                                                          'prepared': 0, 'ready': 0, 'cleanupPending': 0}, 202)]
        with self.assertRaises(ValueError):
            images.synchronize('http://localhost:18080', 'capture')

    def test_disabled_and_invalid_configuration(self):
        with patch.dict(os.environ, {'DATAOPS_IMAGE_SYNC_ENABLED': 'false'}):
            self.assertIsNone(images.synchronize('http://localhost:18080', 'capture'))
        for url in ('http://external.example', 'https://user:pass@example.com', 'https://example.com?key=x'):
            with patch.dict(os.environ, {'WAS_SERVER_URL': url}):
                with self.assertRaises(ValueError): images.configuration()
        with patch.dict(os.environ, {'DATAOPS_IMAGE_SYNC_API_KEY': 'short'}):
            with self.assertRaises(ValueError): images.configuration()


if __name__ == '__main__':
    unittest.main()
