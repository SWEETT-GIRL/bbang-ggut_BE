"""Production freshness CLI with local probes at external-I/O boundaries only."""
import os
from pathlib import Path
import sys
HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[2]
sys.path.insert(0,str(ROOT/'dataops/scripts'))
import spring_cycle
import freshness_cycle
import weekly_refresh

weekly_refresh.LOG_DIR=Path(os.environ['LOCAL_CYCLE_LOG_DIR'])
original=spring_cycle.invoke

def invoke(command,env,root):
    command=list(command)
    for index,value in enumerate(command):
        if value==str(spring_cycle.SCRIPTS/'cycle_stage.py'):
            command[index]=str(HERE/'stage_probe.py')
        if value==str(spring_cycle.SCRIPTS/'refresh_item.py'):
            command[index]=str(HERE.parent/'local-spring-batch/worker_probe.py')
    return original(command,env,root)

spring_cycle.invoke=invoke
raise SystemExit(freshness_cycle.main())
