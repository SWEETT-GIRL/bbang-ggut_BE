import json
from pathlib import Path
import sys
import tempfile
import unittest
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from jsonl_checkpoint import recover_tail, append_line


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
