#!/usr/bin/env python3
"""Validate task measurement declarations or a saved report without model calls."""
import argparse,json
from pathlib import Path
import sys
ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]

from osnativeworld.benchmark.bundle import load_json
from osnativeworld.benchmark.measurement_contract import SUITE, validate_entry, for_scenario, inspect_export
from osnativeworld.benchmark.scenario_v2 import load_scenario_v2
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--suite',type=Path,default=SUITE)
    p.add_argument('--report',type=Path)
    p.add_argument('--output',type=Path,required=True)
    args=p.parse_args()
    suite=load_json(args.suite);checks=[]
    for entry in suite['scenarios']:
        checks.append(validate_entry(entry,load_json(ROOT/entry['path'])))
    result={'verified':True,'scenarios':len(checks),'tasks':sum(c['tasks'] for c in checks),'model_calls':0}
    if args.report:
        report=json.loads(args.report.read_text())
        entry=next(e for e in suite['scenarios'] if e['id']==report['scenario_id'])
        contract=for_scenario(load_scenario_v2(ROOT/entry['path']),args.suite)
        result['export']=inspect_export(contract,report['evidence']['evaluator_only_stage_snapshots'])
        result['verified']=result['export']['verified']
    args.output.parent.mkdir(parents=True,exist_ok=True)
    with args.output.open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
    print(json.dumps({k:v for k,v in result.items() if k!='export'},ensure_ascii=False))
    return 0 if result['verified'] else 1
if __name__=='__main__':raise SystemExit(main())
