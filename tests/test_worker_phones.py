"""Environment preparation is separate from model execution and pool scheduling."""
import json
from pathlib import Path
import pytest
import prepare_worker_phones

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('verified', [True, False])
def test_phone_preparation_uses_no_runtime_and_stops_on_invalid_readiness(tmp_path, monkeypatch, verified):
    pool = json.loads((ROOT / 'experiments/workers.3.example.json').read_text())
    pool['experiment'] = str(ROOT / 'experiments/capture.json')
    config = tmp_path / 'workers.json'
    config.write_text(json.dumps(pool))
    monkeypatch.setattr(prepare_worker_phones, 'prepare_avds', lambda *a, **k: {})
    calls = []
    def run(command, **kwargs):
        calls.append(command)
        assert '--prepare-only' in command
        assert command[command.index('--app-setup') + 1] == 'auto'
        assert '--restart-runtime' not in command and '--model' not in command
        settings = json.loads(Path(command[command.index('--config') + 1]).read_text())
        report = Path(command[command.index('--device-report') + 1])
        report.write_text(json.dumps({'verified': verified, 'serial': settings['serial'],
                                    'runtime_connected': False, 'app_setup': {'action': 'reused'}}))
    monkeypatch.setattr(prepare_worker_phones.subprocess, 'run', run)
    output = tmp_path / 'devices'
    if verified:
        result = prepare_worker_phones.prepare(config, output)
        assert result['status'] == 'ready' and result['model_calls'] == 0 and len(calls) == 3
        assert all(row['app_setup']['action'] == 'reused' for row in result['workers'])
    else:
        with pytest.raises(ValueError, match='verified report'):
            prepare_worker_phones.prepare(config, output)
        assert len(calls) == 1 and not (output / 'summary.json').exists()
