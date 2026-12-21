#!/usr/bin/env python3
"""Prepare Android phones independently of capture, scoring and model services."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]

from prepare_worker_avds import prepare as prepare_avds
from run_worker_pool import load_pool
from osnativeworld.worker_queue import save


def prepare(config, output, *, dry_run=False, app_setup='auto'):
    config, output = Path(config).resolve(), Path(output).resolve()
    _, _, workers = load_pool(config, output.parent / 'capture')
    sdk = os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME') or Path.home() / 'Android/Sdk'
    avd_home = os.environ.get('ANDROID_AVD_HOME') or Path(os.environ.get('ANDROID_USER_HOME', Path.home() / '.android')) / 'avd'
    avds = prepare_avds(config, sdk=sdk, avd_home=avd_home, dry_run=dry_run)
    if dry_run:
        return {'avds': avds, 'workers': len(workers), 'model_calls': 0, 'devices_started': 0}
    reports = []
    for worker in workers:
        settings = output / (worker['id'] + '.config.json')
        report = output / (worker['id'] + '.json')
        save(settings, worker['config'].public_dict())
        print('Preparing phone: ' + worker['id'], flush=True)
        subprocess.run([sys.executable, str(ROOT / 'scripts/start_osnative.py'), '--config', str(settings),
            '--avd', worker['avd'], '--headless', '--prepare-only', '--app-setup', app_setup,
            '--device-report', str(report)], cwd=ROOT, check=True)
        ready = json.loads(report.read_text())
        if ready.get('verified') is not True or ready.get('serial') != worker['config'].serial:
            raise ValueError('Phone preparation did not produce a verified report: ' + worker['id'])
        reports.append({'worker': worker['id'], 'serial': worker['config'].serial,
                        'report': report.name, 'app_setup': ready.get('app_setup')})
    result = {'status': 'ready', 'workers': reports, 'model_calls': 0,
              'scope': 'Android and Apps only; runtimes are connected by capture'}
    save(output / 'summary.json', result)
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--app-setup', choices=['auto', 'check', 'install'], default='auto')
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args(argv)
    print(json.dumps(prepare(args.config, args.output, dry_run=args.dry_run,
                            app_setup=args.app_setup), ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit('ERROR: ' + str(error)) from error
