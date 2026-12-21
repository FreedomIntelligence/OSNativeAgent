#!/usr/bin/env python3
"""Inject a registered scenario's initial phone state without running a model."""
from __future__ import annotations
import argparse
from contextlib import nullcontext
from datetime import datetime, timezone
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation
from osnativeworld.benchmark.osnative_live import AgentClient
from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
from osnativeworld.benchmark.scenario_v2 import ScenarioV2
from osnativeworld.benchmark.user_world import load_user_world_fixture
from run_osnative_benchmark import select, write, runner, inspect_current_device
from osnative_diagnostics import device_failure


def require_idle(status, identity):
    if status.get('android_connected') is not True or status.get('device_identity') != identity:
        raise ValueError('Runtime is not connected to the selected Android instance')
    if status.get('agent_enabled') is not False:
        raise ValueError('Disable Agent activation before phone init; use a fresh idle phone prepared by osnative start')
    if status.get('session_count') != 0 or status.get('monitor_count') != 0:
        raise ValueError('Phone init requires an empty idle Agent; preserve active work before initialization')


def initialize(job, serial, output, deployment='ondevice'):
    output.mkdir(parents=True, exist_ok=False)
    write(output / 'scenario.json', job['scenario'])
    write(output / 'measurement-contract.json', job['measurement'])
    report = {'protocol': 'osnative.phone_initialization.v1', 'serial': serial,
              'scenario_sha256': job['source_sha256'], 'user_fixture_sha256': job['user_fixture_sha256'],
              'model_calls': 0, 'passed': False}
    world = None
    try:
        with BenchmarkDeviceLease.acquire(serial=serial, run_id=output.name, runner='osnative-phone-init'):
            report['device_before'] = inspect_current_device(serial)
            if not report['device_before']['verified']:
                raise ValueError('Device check failed; refusing RESET: ' + device_failure(report['device_before']) + f'; report: {output / "report.json"}')
            with (OnDeviceRuntime(serial) if deployment == 'ondevice' else nullcontext()) as device:
                client = device.client if device else AgentClient()
                response = client.status()
                if response.status_code != 200:
                    raise ValueError('Cannot read Agent status')
                identity = runner._read_android_device_identity(serial=serial, adb_path='adb')
                require_idle(response.body, identity)
                fixture, fixture_path = load_user_world_fixture(ScenarioV2.from_mapping(job['scenario']).user_world.fixture_id)
                scenario = ScenarioV2.from_mapping(job['scenario']).bind_user_world(fixture)
                report['user_profile_provision'] = runner._provision_android_user_world(fixture, serial=serial, adb_path='adb')
                world = runner.CalibrationLiveTransport(case_id=scenario.scenario_id, session_id='phone-init-' + output.name,
                                                       serial=serial, user_world_path=fixture_path)
                world.configure_measurement(scenario)
                world.reset(scenario.initial_scene)
                snapshot = world.readback()  # Includes required field validation and actual RESET clock.
                write(output / 'initial-readback.json', snapshot)
                report['device_after'] = inspect_current_device(serial)
                if not report['device_after']['verified']:
                    raise ValueError('Device check failed after RESET: ' + device_failure(report['device_after']) + f'; report: {output / "report.json"}')
                report['passed'] = True
    except BaseException as exc:
        report['error'] = f'{type(exc).__name__}: {exc}'
        raise
    finally:
        if world is not None:
            report['receipts'] = world.receipts
        write(output / 'report.json', report)
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['init'])
    parser.add_argument('--scene', required=True)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--deployment', choices=['host', 'ondevice'], default='ondevice')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args(argv)
    job = select('scene', scene=args.scene)[0]
    if args.dry_run:
        print(f"Validated initial state + measurement: {job['source']} (no device/model calls)")
        return 0
    output = args.output or ROOT / '.agent/audits' / ('phone-init-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ'))
    initialize(job, args.serial, output.resolve(), args.deployment)
    print(f'Phone initial state verified. Evidence: {output}')
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (ValueError, OSError, RuntimeError) as exc:
        raise SystemExit(f'ERROR: {exc}') from exc
