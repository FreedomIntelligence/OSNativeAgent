#!/usr/bin/env python3
"""Prepare one personal phone, with explicit build/install/connection stages."""
from __future__ import annotations
import argparse
from datetime import datetime, timezone
import json
import os
import re
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation, inspect_available_phone
from osnative_apps import build_phone, install_registered, prepare_phone, bundled_apps
from osnative_diagnostics import device_failure
from experiment_config import load_experiment, experiment_environment
from runtime_target import require_runtime_target
from osnativeworld.benchmark.execution_policy import validation_policy
from osnativeworld.worker_queue import save
from urllib.parse import urlparse


def prepare_ondevice_runtime(serial, env):
    """Install once, then operate the selected phone's independent runtime."""
    from osnativeworld.benchmark.ondevice_runtime import DEVICE_RUNTIME
    installed = subprocess.run(['adb', '-s', serial, 'shell', 'su', '0', 'test', '-f',
                                DEVICE_RUNTIME + '/start.mjs'], env=env, capture_output=True)
    if installed.returncode:
        subprocess.run(['bash', 'scripts/android/package_runtime_ondevice.sh', '--serial', serial],
                       cwd=ROOT, env=env, check=True)
        subprocess.run(['bash', 'scripts/android/deploy_runtime_ondevice.sh', '--serial', serial,
                        '--installation-clock', '--skip-agent', '--no-query'], cwd=ROOT, env=env, check=True)
    else:
        from ondevice_runtime_sync import sync_ondevice_runtime_code
        from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
        result = sync_ondevice_runtime_code(OnDeviceRuntime(serial), ROOT,
                                           lease_held=env.get('OSA_DEPLOY_LEASE_HELD') == serial)
        print('Runtime code ' + ('updated' if result['updated'] else 'already current')
              + '; device state and dependencies preserved', flush=True)
    gate = env.get('OSA_RATE_LIMIT_URL')
    if not gate:
        return ['--clear-request-gate']
    parsed = urlparse(gate)
    if parsed.hostname not in {'127.0.0.1', 'localhost'} or parsed.port is None:
        raise ValueError('Device worker gate requires an explicit local port')
    subprocess.run(['adb', '-s', serial, 'reverse', f'tcp:{parsed.port}', f'tcp:{parsed.port}'],
                   env=env, check=True)
    return ['--request-gate-url', gate, '--request-gate-id', env['OSA_RATE_LIMIT_ID']]


def _start(*, headless=False, registered_apps=False, keep_preinstalled=False, build_apps=False, restart_runtime=False, config=None, avd=None, device_report=None, app_setup='auto', prepare_only=False):
    config = config or load_experiment()
    serial = config.serial
    match = re.fullmatch(r'emulator-([0-9]+)', serial)
    if match is None:
        raise ValueError('Automatic start requires an API 37 emulator serial, for example emulator-5556')
    port = int(match.group(1))
    if port < 5554 or port > 5682 or port % 2:
        raise ValueError('Emulator port must be even and between 5554 and 5682')
    if app_setup not in {'auto', 'check', 'install'}:
        raise ValueError('App setup must be auto, check or install')
    if build_apps and app_setup == 'check':
        raise ValueError('--build-apps cannot be combined with --app-setup check')
    if not prepare_only and config.deployment == 'host':
        require_runtime_target(serial, os.environ.get('DSH_HOME'))
    report_dir = ROOT / '.agent/audits' / ('setup-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ'))
    report_dir.mkdir(parents=True, mode=0o700)
    with BenchmarkDeviceLease.acquire(serial=serial, run_id=report_dir.name, runner='osnative-start'):
        env = {**os.environ, 'OSA_DEPLOY_LEASE_HELD': serial, 'OSNATIVE_VALIDATION': config.validation}
        print('[1/4] Starting Android emulator and checking rendering/framework health', flush=True)
        subprocess.run(['bash', 'scripts/start_emulator.sh', '--port', str(port), '--detach', *(['--name', avd] if avd else []), *([] if headless else ['--window'])], cwd=ROOT, env=env, check=True)
        additional = [app['package'] for app in bundled_apps(check_apks=False)]
        existing = inspect_available_phone(serial=serial, adb_path='adb', additional_packages=additional)
        if existing.get('error'):
            raise ValueError('Phone is unavailable: ' + existing['error'])
        install = app_setup == 'install' or build_apps or (app_setup == 'auto' and not existing['verified'])
        if not existing['verified'] and not install:
            if device_report is not None:
                save(Path(device_report), existing)
            raise ValueError('Required Apps are missing; prepare this phone with --prepare-only --app-setup auto')
        if install:
            if build_apps:
                print('[2/4] Building phone Apps and Agent APKs with Gradle', flush=True)
                build_phone()
            else:
                print('[2/4] Preparing APKs for phone setup', flush=True)
                prepare_phone()
            print('[3/4] Installing Apps and Agent (preserving App data)', flush=True)
            for profile in ['osnative-18', 'agent-base', 'bundled-apps']:
                subprocess.run(['bash', 'scripts/install_apks.sh', '--serial', serial, '--profile', profile, '--no-build', *(['--keep-preinstalled'] if keep_preinstalled else [])], cwd=ROOT, env=env, check=True)
        else:
            print('[2/4] Required Apps already present; reusing this phone', flush=True)
            print('[3/4] App build and installation skipped', flush=True)
        if registered_apps:
            local = install_registered(serial, ['all'])
            (report_dir / 'local-apps.json').write_text(json.dumps(local, indent=2) + '\n')
        if not prepare_only:
            print('[4/4] Connecting runtime and verifying phone', flush=True)
            device_options = (['--deployment', 'ondevice', '--sync-model-env', *prepare_ondevice_runtime(serial, env)]
                              if config.deployment == 'ondevice' else [])
            subprocess.run(['bash', 'scripts/initialize_agent.sh', '--serial', serial, '--no-build-install', '--leave-disabled',
                            *device_options, *(['--restart-runtime'] if restart_runtime else []),
                            *(['--model', config.agent_model] if config.agent_model else [])], cwd=ROOT, env=env, check=True)
        else:
            print('[4/4] Verifying prepared phone (no runtime or model calls)', flush=True)
        report = inspect_benchmark_installation(serial=serial, adb_path='adb')
        report['app_setup'] = {'policy': app_setup, 'action': 'installed' if install else 'reused'}
        report['runtime_connected'] = not prepare_only
        (report_dir / 'device.json').write_text(json.dumps(report, indent=2, ensure_ascii=False) + '\n')
        if device_report is not None:
            save(Path(device_report), report)
        if not report['verified']:
            raise ValueError(f'Device verification failed: {device_failure(report)}; report: {report_dir}/device.json')
    print(f'Ready. Device report: {report_dir}/device.json')
    if not prepare_only:
        print('Open OS-native Agent, enable it and enter a task. Selected preinstalled launchers follow the installation policy; see its saved report.')


def start(**options):
    config = options.pop('config', None) or load_experiment()
    with experiment_environment(config):
        return _start(config=config, **options)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--headless', action='store_true')
    parser.add_argument('--serial', help='Override the device in the experiment configuration')
    parser.add_argument('--avd', help='AVD name for a cold boot; defaults to the AVD prepared by setup')
    parser.add_argument('--device-report', type=Path, help='Save the phone installation and readiness report')
    parser.add_argument('--app-setup', choices=['auto', 'check', 'install'], default='auto',
                        help='Reuse installed Apps; auto prepares an incomplete phone, check never installs, install refreshes APKs')
    parser.add_argument('--prepare-only', action='store_true', help='Prepare the phone without connecting a runtime or calling models')
    parser.add_argument('--config', type=Path, help='Experiment JSON used for model and device selection')
    parser.add_argument('--deployment', choices=['host', 'ondevice'], help='Override the default on-device runtime')
    parser.add_argument('--model', dest='agent_model')
    parser.add_argument('--validation', choices=['standard', 'audit'])
    parser.add_argument('--activation-mode', choices=['standard', 'rolling'])
    parser.add_argument('--restart-runtime', action='store_true', help='Restart the managed runtime to apply changed model/observation settings; use only when idle')
    parser.add_argument('--build-apps', action='store_true', help='Build APKs from source before installation')
    parser.add_argument('--registered-apps', action='store_true', help='Also install locally registered Apps')
    parser.add_argument('--keep-preinstalled', action='store_true', help='Skip preinstalled launcher hiding; does not restore previously hidden entries')
    args = parser.parse_args()
    config = load_experiment(args.config, serial=args.serial, deployment=args.deployment,
                             agent_model=args.agent_model, validation=args.validation, activation_mode=args.activation_mode)
    with validation_policy(config.validation):
        start(headless=args.headless, registered_apps=args.registered_apps, keep_preinstalled=args.keep_preinstalled, build_apps=args.build_apps, restart_runtime=args.restart_runtime, config=config, avd=args.avd, device_report=args.device_report, app_setup=args.app_setup, prepare_only=args.prepare_only)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        raise SystemExit(f'ERROR: {exc}') from exc
