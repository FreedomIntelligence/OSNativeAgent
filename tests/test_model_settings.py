"""Model settings are parsed as data and shared across deployment modes."""
import json
import os
from pathlib import Path
import subprocess
from types import SimpleNamespace

import pytest

from osnativeworld.model_config import ModelConfigError, runtime_model_env
from osnativeworld.benchmark.user_simulator import load_user_agent_model_config, load_user_agent_fallback_model_config

ROOT = Path(__file__).resolve().parents[1]


def settings(tmp_path, extra=''):
    path = tmp_path / '.env'
    path.write_text("export OPENAI_API_KEY = 'fixture-secret'\nOPENAI_BASE_URL = https://models.invalid/\n"
                    'OPENAI_MODEL = "glm-fixture"\n' + extra)
    path.chmod(0o600)
    return path


@pytest.mark.parametrize('api,expected', [('chat_completions', 'openai-completions'),
                                        ('openai-completions', 'openai-completions'),
                                        ('responses', 'openai-responses'),
                                        ('openai-responses', 'openai-responses')])
def test_api_and_text_settings_share_one_normalized_runtime_environment(tmp_path, api, expected):
    env = runtime_model_env(settings(tmp_path, f'OPENAI_API_FORMAT={api}\nOSA_OBSERVATION_MODE=text\n'), environ={})
    assert env['OSA_MODEL_API'] == expected
    assert env['OSA_MODEL_BASE_URL'] == 'https://models.invalid/v1'
    assert env['OSA_OBSERVATION_MODE'] == env['OSA_MODEL_INPUT'] == 'text'


@pytest.mark.parametrize('extra', ['OPENAI_API_FORMAT=responses\nOSA_MODEL_API=openai-completions\n',
                                  'OSA_OBSERVATION_MODE=text\nOSA_MODEL_INPUT=text,image\n',
                                  'OSA_MODEL_TEMPERATURE=nan\n', 'OSA_MODEL_REASONING_EFFORT=unknown\n'])
def test_conflicting_or_invalid_settings_fail_before_starting_a_runtime(tmp_path, extra):
    with pytest.raises(ModelConfigError):
        runtime_model_env(settings(tmp_path, extra), environ={})


@pytest.mark.parametrize('model_setting', ['OPENAI_MODEL', 'model'])
def test_initializer_reads_literal_credentials_without_running_shell_substitutions(tmp_path, model_setting):
    root = tmp_path / 'checkout'
    root.mkdir()
    (root / 'src').symlink_to(ROOT / 'src', target_is_directory=True)
    state = root / 'runtime/.state'
    state.mkdir(parents=True)
    flag = tmp_path / 'shell-executed'
    secret = 'fixture-$(touch ' + str(flag) + ')'
    (root / '.env').write_text('OPENAI_API_KEY = "' + secret + '"\n'
                              'OPENAI_BASE_URL = https://models.invalid\n' +
                              model_setting + ' = "glm-fixture"\nOSA_OBSERVATION_MODE = text\n'
                              'OPENAI_API_FORMAT = responses\n')
    (root / '.env').chmod(0o600)
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    function = source[source.index('load_model_config() {'):source.index('if [[ $RESTART_RUNTIME -eq 1 ]]')]
    harness = '''
set -Eeuo pipefail
PROJECT_ROOT="$1"
STATE_DIR="$PROJECT_ROOT/runtime/.state"
MODEL_OVERRIDE=""
SERIAL=emulator-fixture
die() { echo "$*" >&2; exit 1; }
'''
    output = '''
load_model_config
python3 - <<'PY'
import json, os
print(json.dumps({'model': os.environ['OSA_MODEL_ID'], 'api': os.environ['OSA_MODEL_API'],
                  'mode': os.environ['OSA_OBSERVATION_MODE'],
                  'reasoning': os.environ.get('OSA_MODEL_REASONING_EFFORT')}))
PY
'''
    result = subprocess.run(['bash', '-c', harness + function + output, 'settings-test', str(root)],
                            env={**os.environ, 'OSA_MODEL_REASONING_EFFORT': 'high'},
                            text=True, capture_output=True, check=True)
    assert json.loads(result.stdout) == {'model': 'glm-fixture', 'api': 'openai-responses',
                                        'mode': 'text', 'reasoning': None}
    assert not flag.exists()
    assert secret not in result.stdout + result.stderr


def test_user_simulator_api_remains_independent_and_identical_backup_is_disabled(tmp_path):
    path = settings(tmp_path, 'OPENAI_API_FORMAT=responses\nOSNATIVEWORLD_USER_AGENT_FALLBACK_MODEL=glm-fixture\n')
    user = load_user_agent_model_config(dotenv_path=path, environ={})
    assert user.api_format == 'chat_completions'
    assert load_user_agent_fallback_model_config(user, dotenv_path=path, environ={}) is None


def test_benchmark_registration_uses_dotenv_or_explicit_experiment_model(tmp_path, monkeypatch):
    import run_osnative_benchmark as launch
    from experiment_config import ExperimentConfig
    from osnativeworld.benchmark.execution_policy import validation_policy
    settings(tmp_path)
    monkeypatch.setattr(launch, 'ROOT', tmp_path)
    monkeypatch.setenv('OPENAI_MODEL', 'stale-process-model')
    for model in (None, 'explicit-model'):
        output = tmp_path / ('default' if model is None else 'override')
        output.mkdir()
        with validation_policy('standard'):
            launch._run([], output, mode='task', serial='emulator-fixture', deployment='host',
                        scoring='none', config=ExperimentConfig(agent_model=model,
                            turn_timeout_s=3600 if model else 1800),
                        progress=SimpleNamespace(emit=lambda *args, **kwargs: None))
        registered = json.loads((output / 'registration.json').read_text())
        assert registered['model'] == (model or 'glm-fixture')
        assert registered['user_model'] == 'glm-fixture'
        assert registered['execution_budget']['turn_hard_timeout_s'] == (3600 if model else 1800)
        assert 'fixture-secret' not in (output / 'registration.json').read_text()


@pytest.mark.parametrize('value', [True, 0, -1, float('nan'), float('inf'), '3600', None])
def test_turn_deadline_rejects_invalid_budgets(value):
    from experiment_config import ExperimentConfig
    with pytest.raises(ValueError, match='turn_timeout_s'):
        ExperimentConfig(turn_timeout_s=value).validate()


def test_turn_deadline_reaches_the_runner_without_changing_the_default(tmp_path, monkeypatch):
    import run_osnative_benchmark as launch
    from osnativeworld.benchmark import osnative_live
    settings(tmp_path)
    monkeypatch.setattr(launch, 'ROOT', tmp_path)
    monkeypatch.delenv('OSA_RATE_LIMIT_URL', raising=False)
    monkeypatch.setattr(launch, 'job_scenario', lambda job: object())
    monkeypatch.setattr(osnative_live, 'AgentClient', lambda: SimpleNamespace(status=lambda: SimpleNamespace(
        status_code=200, body={'runtime': {'model':'glm-fixture','max_tokens':None}})))
    calls=[]
    def runner(scenario, **kwargs):
        calls.append(kwargs)
        return {'result':'captured'}
    monkeypatch.setattr(launch.runner, 'run_osnative_scenario_v2', runner)
    job={'adaptation':None}
    launch.execute_job(job,tmp_path,'emulator-fixture','host','run-default','glm-fixture')
    launch.execute_job(job,tmp_path,'emulator-fixture','host','run-diagnostic','glm-fixture',turn_timeout_s=3600)
    assert [call['timeout_s'] for call in calls]==[1800,3600]
