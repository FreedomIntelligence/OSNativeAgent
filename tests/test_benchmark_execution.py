import copy
import json
from pathlib import Path
from osnativeworld.benchmark.bundle import load_json
import subprocess

import pytest

from experiment_config import load_experiment
from osnativeworld.benchmark.execution_policy import validation_policy
from osnativeworld.benchmark import measurement_contract as measurement
from osnativeworld.benchmark import installation
import run_osnative_benchmark as launch

ROOT = Path(__file__).resolve().parents[1]


def test_config_overrides_are_explicit_and_credentials_are_not_options(tmp_path):
    path = tmp_path / 'experiment.json'
    path.write_text(json.dumps({'agent_model': 'model-a', 'serial': 'emulator-5556', 'scoring': 'none'}))
    config = load_experiment(path, agent_model='model-b')
    assert config.agent_model == 'model-b'
    assert config.serial == 'emulator-5556'
    assert config.validation == 'standard'
    path.write_text('{"api_key":"should-stay-in-env"}')
    with pytest.raises(ValueError, match='Unknown experiment'):
        load_experiment(path)


def test_stale_measurement_registration_recompiles_but_real_bad_fields_fail():
    suite = load_json(measurement.SUITE)
    entry = copy.deepcopy(suite['scenarios'][0])
    raw = load_json(ROOT / entry['path'])
    entry['tasks'][0]['measurement_contract'] = {'old': True}
    cap = json.loads(measurement.CAPABILITIES.read_text())
    cap['reader_sources'] = {'missing-development-reader.py': 'old'}
    for mode in ('standard', 'audit'):
        with validation_policy(mode):
            assert measurement.validate_entry(entry, raw, cap)['verified']
    # Current required business evidence is still a requirement, not an empty default.
    report = measurement.inspect_snapshot({'fields': [{'path': 'apps.ticket.order_travelers', 'type': 'array'}],
                                         'initial_ms': 0}, {}, at_ms=0)
    assert not report['verified']
    assert any('missing' in e for e in report['errors'])


def test_normal_device_check_uses_presence_not_local_builds_or_hashes(monkeypatch):
    catalog = json.loads((ROOT / installation.CATALOG).read_text())
    packages = {a['package'] for a in catalog['apps']} | {'org.osnative.agent'}
    calls = []
    def adb(args, **kwargs):
        calls.append(args[3:])
        op = args[3:]
        if op == ['get-state']:
            out = 'device\n'
        elif op == ['shell', 'getprop', 'sys.boot_completed']:
            out = '1\n'
        elif op == ['shell', 'pm', 'list', 'packages']:
            out = '\n'.join('package:' + p for p in packages)
        else:
            pytest.fail('Unexpected heavyweight device request: ' + repr(op))
        return subprocess.CompletedProcess(args, 0, out, '')
    monkeypatch.setattr(subprocess, 'run', adb)
    monkeypatch.setattr(installation, 'expected_apks', lambda *a, **kw: pytest.fail('No local APK gate'))
    with validation_policy('standard'):
        assert installation.inspect_benchmark_installation(serial='emulator-5554')['verified']
        packages.remove('org.osnative.agent')
        assert not installation.inspect_benchmark_installation(serial='emulator-5554')['verified']
    assert len(calls) == 6


def test_configuration_scope_does_not_leak(monkeypatch):
    monkeypatch.setenv('OPENAI_MODEL', 'original')
    config = load_experiment(agent_model='experiment-model', user_model='user-model')
    with launch.experiment_environment(config):
        import os
        assert os.environ['OPENAI_MODEL'] == 'experiment-model'
    assert os.environ['OPENAI_MODEL'] == 'original'


def test_public_cli_reads_same_config_without_device_calls(tmp_path, monkeypatch, capsys):
    config = tmp_path / 'demo.json'
    config.write_text('{"serial":"emulator-5558","agent_model":"demo-model","scoring":"none"}')
    monkeypatch.setattr(subprocess, 'run', lambda *a, **k: pytest.fail('Dry-run tried device IO'))
    monkeypatch.setattr(subprocess, 'check_output', lambda *a, **k: pytest.fail('Dry-run tried process IO'))
    assert launch.main(['task', 'T025', '--config', str(config), '--dry-run']) == 0
    result = json.loads(capsys.readouterr().out)
    assert result['serial'] == 'emulator-5558'
    assert result['experiment']['agent_model'] == 'demo-model'
    assert result['experiment']['scoring'] == 'none'
    assert result['model_calls'] == 0
