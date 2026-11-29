"""Spring Batch recovery Step: reuse retained evidence without taking new legacy leases."""
import sys
from refresh_item import watch_coordinator
import sync_worker

if __name__ == '__main__':
    watch_coordinator()
    sys.argv.append('--recovery-only')
    raise SystemExit(sync_worker.main())
