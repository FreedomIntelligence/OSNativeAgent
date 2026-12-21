#!/usr/bin/env python3
"""Check benchmark APK versions without installing, resetting or calling a model."""
import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        parser.error('use a new output file')
    with BenchmarkDeviceLease.acquire(serial=args.serial, run_id=args.output.stem, runner='apk-preflight'):
        report = inspect_benchmark_installation(serial=args.serial, adb_path=args.adb)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('x') as stream:
        args.output.chmod(0o600)
        json.dump(report, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
    print(json.dumps({'verified': report['verified'], 'serial': args.serial, 'model_calls': 0,
                      'failures': [row['package'] for row in report['checks'] if not row['verified']],
                      'android_health_errors': report.get('android_health', {}).get('errors', []),
                      'error': report.get('error'), 'output': str(args.output)}, ensure_ascii=False))
    return 0 if report['verified'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
