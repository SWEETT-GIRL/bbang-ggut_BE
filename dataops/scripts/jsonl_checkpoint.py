"""Durable append checkpoints; preserve and remove only an interrupted final record."""
from contextlib import contextmanager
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
                sync_directory(path.parent)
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


def sync_directory(directory):
    descriptor = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


@contextmanager
def open_checkpoint(path):
    path = Path(path)
    with path.open('a', encoding='utf-8') as stream:
        # 기록을 완료로 인정하기 전에 파일 이름까지 디스크에 확정한다. 최초 생성에 실패한
        # 경우도 다시 동기화한다. 파일이 존재한다고 이름의 영속성이 보장되지는 않는다.
        stream.flush()
        os.fsync(stream.fileno())
        sync_directory(path.parent)
        yield stream  # 이후 추가 기록은 파일만 동기화한다.
