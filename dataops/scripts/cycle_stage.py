"""Execute one allowlisted Python stage under its Spring Batch coordinator."""
import json
from pathlib import Path
import runpy
import sys
from refresh_item import watch_coordinator

SCRIPTS = frozenset({'cloud_baseline.py', 'cloud_public_pull.py', 'localdata_new_delta.py',
    'localdata_new_verify.py', 'localdata_bread_check.py', 'localdata_new_confirmed.py',
    'cloud_candidates.py', 'localdata_status_delta.py', 'naver_bakery_sweep.py', 'naver_sweep_match.py'})


def main():
    manifest, name = sys.argv[1:]
    watch_coordinator()
    plan = json.loads(Path(manifest).read_text())
    stage = next(stage for stage in plan['stages'] if stage['name'] == name)
    if stage['script'] not in SCRIPTS:
        raise ValueError('Unsupported stage')
    script = Path(__file__).resolve().parent / stage['script']
    sys.argv = [str(script), *stage['arguments']]
    runpy.run_path(str(script), run_name='__main__')


if __name__ == '__main__':
    main()
