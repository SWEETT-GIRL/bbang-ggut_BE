"""Durable append checkpoints; preserve and remove only an interrupted final record."""
import hashlib
import json
import os
from pathlib import Path


def recover_tail(path):
    path = Path(path)
    if not path.exists(): return
    # Scan without loading a national sweep into memory.
    with path.open('rb+') as stream:
        while True:
            start = stream.tell()
            line = stream.readline()
            if not line: return
            try:
                json.loads(line)
            except (json.JSONDecodeError, UnicodeDecodeError):
                if line.endswith(b'\n') or stream.read(1):
                    raise ValueError('Corrupt committed JSONL record: ' + path.name)
                evidence = path.with_name(path.name + '.interrupted-' + hashlib.sha256(line).hexdigest()[:16])
                with evidence.open('wb') as backup:
                    backup.write(line); backup.flush(); os.fsync(backup.fileno())
                stream.truncate(start); stream.flush(); os.fsync(stream.fileno())
                return
            if not line.endswith(b'\n'):
                stream.write(b'\n'); stream.flush(); os.fsync(stream.fileno())
                return


def append_line(stream, line):
    json.loads(line)  # A malformed checkpoint must never be acknowledged.
    stream.write(line.rstrip('\n') + '\n')
    stream.flush()
    os.fsync(stream.fileno())
