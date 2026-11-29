import json
from pathlib import Path
import sys
import tempfile
import unittest
import os
import stat
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import jsonl_checkpoint
from jsonl_checkpoint import recover_tail, append_line, open_checkpoint


class JsonlCheckpointTest(unittest.TestCase):
    def test_interrupted_tail_is_preserved_then_next_record_is_readable(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'checkpoint.jsonl'
            path.write_bytes(b'{"id":1}\n{"id":')
            recover_tail(path)
            with path.open('a') as stream: append_line(stream, '{"id":2}')
            self.assertEqual([json.loads(line) for line in path.read_text().splitlines()], [{'id':1},{'id':2}])
            self.assertEqual(next(path.parent.glob('*.interrupted-*')).read_bytes(), b'{"id":')

    def test_committed_corruption_is_rejected_and_valid_unterminated_tail_is_retained(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'checkpoint.jsonl'
            path.write_bytes(b'{"id":1}\nBROKEN\n')
            with self.assertRaisesRegex(ValueError,'committed'): recover_tail(path)
            path.write_bytes(b'{"id":1}')
            recover_tail(path)
            self.assertEqual(path.read_bytes(), b'{"id":1}\n')

    def test_evidence_directory_is_synced_before_original_is_truncated(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'checkpoint.jsonl'
            original = b'{"id":1}\n{"id":'
            path.write_bytes(original)
            def failed_sync(parent):
                self.assertEqual(path.read_bytes(), original)
                self.assertEqual(next(parent.glob('*.interrupted-*')).read_bytes(), b'{"id":')
                raise OSError('directory sync failed')
            with patch.object(jsonl_checkpoint,'sync_directory',side_effect=failed_sync):
                with self.assertRaisesRegex(OSError,'directory sync failed'): recover_tail(path)
            self.assertEqual(path.read_bytes(), original)
            recover_tail(path)
            self.assertEqual(path.read_bytes(), b'{"id":1}\n')

    def test_new_filename_is_synced_once_before_appends_and_failed_creation_can_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'checkpoint.jsonl'
            with patch.object(jsonl_checkpoint,'sync_directory',side_effect=OSError('creation sync failed')):
                with self.assertRaisesRegex(OSError,'creation sync failed'):
                    with open_checkpoint(path) as stream: self.fail('Acknowledged an unsynced filename')
            events = []
            original = os.fsync
            def sync(descriptor):
                events.append('directory' if stat.S_ISDIR(os.fstat(descriptor).st_mode) else 'file')
                original(descriptor)
            with patch.object(jsonl_checkpoint.os,'fsync',side_effect=sync):
                with open_checkpoint(path) as stream:
                    self.assertEqual(events,['file','directory'])
                    append_line(stream,'{"id":1}')
                    append_line(stream,'{"id":2}')
                self.assertEqual(events,['file','directory','file','file'])
            self.assertEqual(path.read_text(),'{'+'"id":1}\n{"id":2}\n')
