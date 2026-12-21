#!/usr/bin/env python3
"""Hide selected preinstalled launcher components; preserve packages and App data."""
from __future__ import annotations
import argparse
from contextlib import nullcontext
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.app_boundary import COMPONENT, INFRASTRUCTURE, parse_launchers, roster
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnative_apps import REGISTRY, read_registry

# Deliberate consumer-App list, NOT all non-roster packages. Framework services,
# keyboard helpers and new/user-installed Apps must never be disabled by default.
PREINSTALLED = frozenset({
    'com.google.android.youtube', 'com.android.chrome', 'com.android.browser',
    'com.google.android.googlequicksearchbox', 'com.google.android.gm',
    'com.google.android.apps.docs', 'com.google.android.apps.maps',
    'com.android.vending', 'com.google.android.apps.youtube.music',
    'com.google.android.videos', 'com.google.android.apps.tachyon',
    'com.google.android.apps.messaging', 'com.android.messaging',
    'com.google.android.contacts', 'com.android.contacts',
    'com.google.android.dialer', 'com.android.dialer',
    'com.google.android.deskclock', 'com.android.deskclock',
    'com.google.android.calendar', 'com.android.calendar',
    'com.android.camera2', 'com.android.stk', 'com.android.gallery3d',
})
PROTOCOL = 'osnative.preinstalled_launchers.v1'


def select_components(components, system_packages, protected):
    return sorted(c for c in components if c.split('/')[0] in (PREINSTALLED & system_packages) - protected)


def provision(serial, *, adb='adb', registry=REGISTRY, restore=None, dry_run=False, output):
    if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
        raise ValueError('Invalid Android serial')
    output = Path(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    # Reserve an immutable report before mutating anything, including on failure.
    with output.open('x') as stream:
        output.chmod(0o600)
        report = {'protocol': PROTOCOL, 'serial': serial, 'operation': 'restore' if restore else 'hide',
                  'dry_run': dry_run, 'model_calls': 0, 'verified': False,
                  'changed_components': [], 'attempted_components': []}
        def command(*args):
            result = subprocess.run([adb, '-s', serial, *args], capture_output=True, text=True, timeout=30)
            if result.returncode:
                raise RuntimeError(f"ADB {' '.join(args)} failed: {result.stderr.strip() or result.stdout.strip()}")
            return result.stdout.strip()
        def query():
            return parse_launchers(command('shell', 'cmd', 'package', 'query-activities', '--brief',
                                           '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER'))
        try:
            if command('shell', 'getprop', 'ro.kernel.qemu') != '1':
                raise ValueError('Launcher provisioning is limited to emulators')
            before = query()
            report['before'] = before
            if restore:
                saved = json.loads(Path(restore).read_text())
                if saved['protocol'] != PROTOCOL or saved['serial'] != serial or saved['operation'] != 'hide' or saved['dry_run']:
                    raise ValueError('Restore requires a hide report for this same device (not a dry-run)')
                # Include an uncertain last command after a timeout: readback
                # could not prove whether it reached Android; enable is idempotent.
                candidates = sorted(set(saved['attempted_components']))
                if any(not COMPONENT.fullmatch(c) or c.split('/')[0] not in PREINSTALLED for c in candidates):
                    raise ValueError('Invalid component in restore report')
                report['restores_report'] = str(Path(restore).resolve())
            else:
                packages = command('shell', 'pm', 'list', 'packages', '-s')
                system_packages = {line[8:] for line in packages.splitlines() if line.startswith('package:')}
                if not system_packages:
                    raise ValueError('System package query returned no packages; refusing to guess')
                protected = roster() | INFRASTRUCTURE | {a['package'] for a in read_registry(registry)['apps']}
                candidates = select_components(before, system_packages, protected)
                report['protected_packages'] = sorted(protected)
                report['system_packages'] = sorted(system_packages)
            report['selected_components'] = candidates
            if not dry_run:
                for component in candidates:
                    report['attempted_components'].append(component)
                    command('shell', 'su', '0', 'pm', 'enable' if restore else 'disable', '--user', '0', shlex.quote(component))
                    report['changed_components'].append(component)
            after = query() if not dry_run else before
            report['after'] = after
            remaining = (set(candidates) - set(after)) if restore else (set(candidates) & set(after))
            if remaining and not dry_run:
                raise ValueError('Launcher state readback failed: ' + ', '.join(sorted(remaining)))
            report['verified'] = True
        except BaseException as exc:
            report['error'] = f'{type(exc).__name__}: {exc}'
            raise
        finally:
            json.dump(report, stream, ensure_ascii=False, indent=2)
            stream.write('\n')
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--dry-run', action='store_true', help='Inspect and report only; no component changes')
    parser.add_argument('--restore', type=Path, help='Enable components changed by a prior hide report on this device')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--lease-held', action='store_true', help='Caller already owns this device lease')
    args = parser.parse_args(argv)
    if args.lease_held and os.environ.get('OSA_DEPLOY_LEASE_HELD') != args.serial:
        parser.error('--lease-held requires the matching caller lease marker')
    output = args.output or ROOT / '.agent/audits' / ('preinstalled-launchers-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')) / 'report.json'
    try:
        with (nullcontext() if args.lease_held else BenchmarkDeviceLease.acquire(serial=args.serial, run_id=output.parent.name, runner='preinstalled-launchers')):
            report = provision(args.serial, adb=args.adb, restore=args.restore, dry_run=args.dry_run, output=output)
    except (ValueError, OSError, RuntimeError, subprocess.SubprocessError) as exc:
        parser.exit(1, f'ERROR: {exc}; report: {output}\n')
    print(json.dumps({'operation': report['operation'], 'dry_run': args.dry_run,
                      'selected_components': report['selected_components'], 'report': str(output)}, ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
