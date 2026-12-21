#!/usr/bin/env python3
"""Read-only Android framework gate. Does not reset, repair, or call models."""
import argparse
import json
import subprocess
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.device_health import inspect_android_health
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--stability-window', type=float, default=8)
    parser.add_argument('--lease-held', action='store_true', help='Internal caller already holds the device lease')
    args = parser.parse_args()
    if args.output.exists():
        parser.error('use a new output file')
    def check():
        result = inspect_android_health(serial=args.serial, adb_path=args.adb,
                                        stability_window_s=args.stability_window)
        if not result['verified']:
            # Keep the real failure before the launcher's owned-emulator cleanup.
            evidence = args.output.with_suffix('.evidence')
            evidence.mkdir(parents=True, mode=0o700)
            commands = {
                'processes.txt': ['shell', 'dumpsys', 'activity', 'processes'],
                'window.txt': ['shell', 'dumpsys', 'window'],
                'events.txt': ['logcat', '-d', '-b', 'events', '-v', 'brief'],
                'anr.tar': ['exec-out', 'su', '0', 'tar', '-C', '/data', '-cf', '-', 'anr'],
            }
            for name, command in commands.items():
                try:
                    reply = subprocess.run([args.adb, '-s', args.serial, *command],
                                           capture_output=True, timeout=30)
                    (evidence / name).write_bytes(reply.stdout)
                except (OSError, subprocess.TimeoutExpired):
                    (evidence / (name + '.unreadable')).touch()
            result['failure_evidence'] = str(evidence)
        return result
    if args.lease_held:
        result = check()
    else:
        with BenchmarkDeviceLease.acquire(serial=args.serial, run_id=args.output.stem, runner='framework-health'):
            result = check()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('x') as out:
        args.output.chmod(0o600)
        json.dump(result, out, indent=2)
        out.write('\n')
    print(json.dumps(result))
    return 0 if result['verified'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
