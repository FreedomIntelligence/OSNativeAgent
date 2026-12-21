"""Installed benchmark entry uses the current suite without live device IO."""
import json
import subprocess
import urllib.request
from pathlib import Path

import pytest

from osnativeworld.benchmark import cli

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('scope', [['all'], ['scene', 'book_club_meetup'], ['task', 'T025']])
def test_installed_alias_loads_current_scenarios(scope, capfd, monkeypatch, tmp_path):
    monkeypatch.chdir(tmp_path)
    assert cli.main([*scope, '--dry-run']) == 0
    result = json.loads(capfd.readouterr().out)
    assert result['mode'] == scope[0]
    assert result['model_calls'] == 0
    suite = json.loads((ROOT / 'benchmark/suite.json').read_text())
    expected = suite['scenario_count'] if scope[0] == 'all' else 1
    assert len(result['jobs']) == expected


def test_no_scope_displays_help_instead_of_running_all(capfd):
    assert cli.main([]) == 0
    assert 'usage:' in capfd.readouterr().out


def test_standalone_package_reports_missing_environment_before_launch(monkeypatch, tmp_path, capsys):
    monkeypatch.setattr(cli, 'ROOT', tmp_path)
    monkeypatch.setattr(cli.subprocess, 'run', lambda *a, **kw: pytest.fail('Missing environment launched a run'))
    assert cli.main(['all']) == 2
    assert 'standalone Python wheel is insufficient' in capsys.readouterr().err


@pytest.mark.parametrize('command', ['phone', 'scene', 'all'])
def test_dry_run_has_no_device_or_network_calls(command, monkeypatch, capsys):
    import init_osnative_phone
    import run_osnative_benchmark

    def forbidden(*args, **kwargs):
        pytest.fail('Dry-run attempted process or network IO')

    monkeypatch.setattr(subprocess, 'run', forbidden)
    monkeypatch.setattr(subprocess, 'check_output', forbidden)
    monkeypatch.setattr(urllib.request, 'urlopen', forbidden)
    options = ['--serial', 'emulator-5554', '--dry-run']
    if command == 'phone':
        assert init_osnative_phone.main(['init', '--scene', 'book_club_meetup', *options]) == 0
        assert 'Validated initial state + measurement' in capsys.readouterr().out
    else:
        selector = ['scene', 'book_club_meetup'] if command == 'scene' else ['all']
        assert run_osnative_benchmark.main([*selector, *options]) == 0
        plan = json.loads(capsys.readouterr().out)
        assert plan['model_calls'] == 0
        assert len(plan['jobs']) == (1 if command == 'scene' else 16)
        assert sum(len(job['tasks']) for job in plan['jobs']) == (6 if command == 'scene' else 88)
