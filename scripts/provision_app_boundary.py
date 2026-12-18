#!/usr/bin/env python3
"""Inspect/normalize the common phone App roster without resetting user data."""
from pathlib import Path
import argparse,json,sys,os
from contextlib import nullcontext
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'src'))
from osnativeworld.benchmark.app_boundary import inspect_app_boundary
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease

def main():
 p=argparse.ArgumentParser(description=__doc__)
 p.add_argument('--serial',required=True);p.add_argument('--adb',default='adb')
 p.add_argument('--profile',choices=['osnative-18','dynamicworld-13'],default='osnative-18')
 p.add_argument('--lease-held',action='store_true',help='Caller already owns this device lease')
 p.add_argument('--normalize',action='store_true');p.add_argument('--output',type=Path)
 a=p.parse_args()
 if a.lease_held and os.environ.get('OSA_DEPLOY_LEASE_HELD') != a.serial:
  p.error('--lease-held requires the matching caller lease marker')
 with (nullcontext() if a.lease_held else BenchmarkDeviceLease.acquire(serial=a.serial,run_id='app-boundary',runner='shared-environment')):
  result=inspect_app_boundary(serial=a.serial,adb_path=a.adb,profile=a.profile,normalize=a.normalize)
 if a.output:
  a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps(result,indent=2)+'\n')
 print(json.dumps(result,indent=2));return 0 if result['verified'] else 1
if __name__=='__main__':raise SystemExit(main())
