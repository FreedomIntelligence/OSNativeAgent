"""Device selection must reach every startup action without touching other phones."""
from contextlib import nullcontext
import io
import json
import os
from pathlib import Path
import subprocess
from urllib import error

import pytest

import runtime_target
import start_osnative
from experiment_config import load_experiment

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('deployment', ['host', 'ondevice'])
def test_start_routes_selected_emulator_and_avd_through_all_steps(tmp_path, monkeypatch, deployment):
    calls = []
    monkeypatch.setattr(start_osnative, 'ROOT', tmp_path)
    monkeypatch.setattr(start_osnative, 'require_runtime_target', lambda serial, state: calls.append(('target', serial)))
    monkeypatch.setattr(start_osnative, 'prepare_ondevice_runtime', lambda serial, env: ['--clear-request-gate'])
    monkeypatch.setattr(start_osnative.BenchmarkDeviceLease, 'acquire', lambda **kw: nullcontext())
    monkeypatch.setattr(start_osnative, 'prepare_phone', lambda: None)
    monkeypatch.setattr(start_osnative, 'inspect_available_phone', lambda **kw: {'verified': False})
    monkeypatch.setattr(start_osnative, 'inspect_benchmark_installation', lambda **kw: {'verified': True, 'serial': kw['serial']})
    def run(args, **kwargs):
        assert kwargs['env']['OSA_DEPLOY_LEASE_HELD'] == 'emulator-5560'
        calls.append(args)
    monkeypatch.setattr(start_osnative.subprocess, 'run', run)
    report = tmp_path / 'experiment/device-ready.json'
    start_osnative.start(config=load_experiment(serial='emulator-5560', deployment=deployment), avd='My_AVD', headless=True, device_report=report)
    saved = json.loads(report.read_text())
    assert saved['verified'] and saved['serial'] == 'emulator-5560'
    assert saved['app_setup']['action'] == 'installed'
    if deployment == 'host':
        assert calls.pop(0) == ('target', 'emulator-5560')
    assert calls[0] == ['bash', 'scripts/start_emulator.sh', '--port', '5560', '--detach', '--name', 'My_AVD']
    for command in calls[1:]:
        assert command[command.index('--serial') + 1] == 'emulator-5560'
    assert ('--sync-model-env' in calls[-1]) == (deployment == 'ondevice')


def test_runtime_target_conflict_is_reported_before_mutation(tmp_path, monkeypatch):
    class Opener:
        def open(self, request, timeout):
            return io.BytesIO(json.dumps({'appfunctions_bridge': {'serial': 'emulator-5554'}}).encode())
    monkeypatch.setattr(runtime_target.request, 'build_opener', lambda *a: Opener())
    runtime_target.require_runtime_target('emulator-5554', tmp_path)
    with pytest.raises(ValueError, match='bound to emulator-5554, not emulator-5556'):
        runtime_target.require_runtime_target('emulator-5556', tmp_path)
    class Absent:
        def open(self, *a, **kw):
            raise error.URLError(ConnectionRefusedError())
    monkeypatch.setattr(runtime_target.request, 'build_opener', lambda *a: Absent())
    runtime_target.require_runtime_target('emulator-5556', tmp_path)


@pytest.mark.parametrize('policy,present', [('auto', True), ('check', True), ('auto', False), ('check', False)])
def test_phone_preparation_reuses_apps_and_never_connects_runtime(tmp_path, monkeypatch, policy, present):
    calls = []
    monkeypatch.setattr(start_osnative, 'ROOT', tmp_path)
    monkeypatch.setattr(start_osnative.BenchmarkDeviceLease, 'acquire', lambda **kw: nullcontext())
    monkeypatch.setattr(start_osnative, 'require_runtime_target', lambda *a: pytest.fail('Preparation must not inspect runtime'))
    monkeypatch.setattr(start_osnative, 'inspect_available_phone', lambda **kw: {'verified': present})
    monkeypatch.setattr(start_osnative, 'inspect_benchmark_installation', lambda **kw: {'verified': True, 'serial': kw['serial']})
    monkeypatch.setattr(start_osnative, 'prepare_phone', lambda: calls.append('prepare_apks'))
    monkeypatch.setattr(start_osnative, 'build_phone', lambda: pytest.fail('Default must not rebuild APKs'))
    monkeypatch.setattr(start_osnative.subprocess, 'run', lambda argv, **kw: calls.append(argv))
    report = tmp_path / 'ready.json'
    def prepare():
        start_osnative.start(config=load_experiment(serial='emulator-5560'), headless=True,
                             prepare_only=True, app_setup=policy, device_report=report)
    if policy == 'check' and not present:
        with pytest.raises(ValueError, match='Required Apps are missing'):
            prepare()
        assert len(calls) == 1 and json.loads(report.read_text())['verified'] is False
        return
    prepare()
    installs = [row for row in calls if isinstance(row, list) and 'scripts/install_apks.sh' in row]
    assert len(installs) == (0 if present else 3)
    assert ('prepare_apks' in calls) is (not present)
    assert not any(isinstance(row, list) and 'scripts/initialize_agent.sh' in row for row in calls)
    saved = json.loads(report.read_text())
    assert saved['runtime_connected'] is False
    assert saved['app_setup']['action'] == ('reused' if present else 'installed')


@pytest.mark.parametrize('app', ['mqq', 'mdidi', 'mweibo', 'mgaode'])
def test_phoneworld_readout_cannot_silently_select_another_device(app):
    env = dict(os.environ)
    env.pop('ADB_SERIAL', None)
    completed = subprocess.run(['bash', str(ROOT / f'scripts/phoneworld/{app}_readout.sh')],
                               env=env, text=True, capture_output=True)
    assert completed.returncode != 0
    assert 'Set ADB_SERIAL' in completed.stderr


def test_agent_initialization_operates_only_on_selected_device():
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    selection = source[source.index('select_target_agent() {'):source.index('append_secure_component()')]
    harness = '''
SERIAL=emulator-5558
fake_adb() { printf '%s\\n' "$*" >&2; }
ADB=(fake_adb -s "$SERIAL")
'''
    result = subprocess.run(['bash', '-c', harness + selection + '\nselect_target_agent'],
                            text=True, capture_output=True, check=True)
    lines = result.stderr.splitlines()
    assert lines
    assert all(line.startswith('-s emulator-5558 ') for line in lines)
    assert not any('disable-user' in line for line in lines)
