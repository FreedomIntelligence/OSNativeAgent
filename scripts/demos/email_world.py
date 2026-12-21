#!/usr/bin/env python3
"""Run an Email event timeline through the Android World runner.

This intentionally replaces only Email's fixture state and emits ordinary App
notifications. It never activates an Agent Session or calls a model.
"""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]
from osnativeworld.benchmark.android_email_world import EmailAndroidWorldAdapter
from osnativeworld.benchmark.dynamic_world import DynamicMobileWorldRunner, ScenarioManifest
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation, inspect_apks
from osnative_apps import bundled_apps

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial', required=True)
    p.add_argument('--scenario', type=Path, default=ROOT / 'apps/email/scenarios/live_search.json')
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--realtime', action='store_true', help='Dispatch declared times relative to a monotonic start; no Android clock changes')
    a = p.parse_args()
    a.output.mkdir(parents=True, exist_ok=False)
    report = {'verified': False, 'model_calls': 0, 'scope': 'Email only', 'dispatch': []}
    try:
        manifest = ScenarioManifest.load(a.scenario)
        if set(manifest.initial_state.get('apps', {})) != {'email'} or any(not mutation.target.startswith('apps.email.messages.') for t in manifest.transitions for mutation in t.mutations):
            raise ValueError('Timeline must own only Email')
        times = sorted({t.trigger.at_ms for t in manifest.transitions if t.trigger.at_ms is not None} | {c.at_ms for c in manifest.checkpoints})
        if not times or times[-1] - manifest.start_time_ms > 60_000:
            raise ValueError('Email runner requires a finite timeline of at most 60 seconds')
        with BenchmarkDeviceLease.acquire(serial=a.serial, run_id=a.output.name, runner='email-world'):
            report['admission'] = inspect_benchmark_installation(serial=a.serial)
            if not report['admission']['verified']:
                raise RuntimeError('Complete profile/health admission failed')
            email = next(item for item in bundled_apps() if item['id'] == 'email')
            report['email_installation'] = inspect_apks({email['package']: {**email, 'app_id': 'email', 'source': 'bundled_publication', 'artifact': email['apk']}}, serial=a.serial)
            if not report['email_installation']['verified']:
                raise RuntimeError('Published Email installation differs')
            adapter = EmailAndroidWorldAdapter(serial=a.serial)
            (a.output / 'before.json').write_text(json.dumps(adapter.snapshot(), ensure_ascii=False, indent=2) + '\n')
            with (a.output / 'email-before.tar').open('wb') as out:
                subprocess.run(['adb', '-s', a.serial, 'exec-out', 'run-as', email['package'], 'tar', '-cf', '-', '.'], stdout=out, check=True, timeout=30)
            runner = DynamicMobileWorldRunner(manifest, adapter, artifact_dir=a.output / 'world')
            runner.start()
            report['actual_android_clock_after_reset'] = subprocess.check_output(['adb', '-s', a.serial, 'shell', 'date', '+%s%3N'], text=True, timeout=15).strip()
            began = time.monotonic()
            for at in times:
                if a.realtime:
                    while time.monotonic() - began < (at - manifest.start_time_ms) / 1000:
                        time.sleep(min(0.5, max(0.01, (at - manifest.start_time_ms) / 1000 - (time.monotonic() - began))))
                runner.advance_to(at)
                report['dispatch'].append({'declared_time_ms': at, 'actual_elapsed_ms': round((time.monotonic() - began) * 1000)})
                if runner.status.value == 'failed':
                    raise RuntimeError('World transition/checkpoint failed')
            report['world'] = runner.evaluator_status()
            (a.output / 'final.json').write_text(json.dumps(adapter.snapshot(), ensure_ascii=False, indent=2) + '\n')
            report['postcheck'] = inspect_benchmark_installation(serial=a.serial)
            report['verified'] = report['world']['status'] == 'complete' and report['postcheck']['verified']
    except Exception as exc:
        report['error'] = f'{type(exc).__name__}: {exc}'
    (a.output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'verified': report['verified'], 'model_calls': 0, 'error': report.get('error'), 'output': str(a.output)}, ensure_ascii=False))
    return 0 if report['verified'] else 1

if __name__ == '__main__':
    raise SystemExit(main())
