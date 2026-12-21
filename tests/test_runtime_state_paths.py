"""Runtime startup and observers share one state directory from every cwd."""
import io
import json
import os
from pathlib import Path
import shutil
import subprocess

import pytest

from osnativeworld.benchmark import osnative_live
import runtime_target


ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def project(tmp_path, monkeypatch):
    project = tmp_path / 'checkout'
    (project / 'runtime').mkdir(parents=True)
    monkeypatch.setattr(osnative_live, '_project_root', lambda: project)
    monkeypatch.delenv('DSH_HOME', raising=False)
    return project


def test_default_state_token_and_ledger_paths_are_independent_of_cwd(project, tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    assert osnative_live.default_runtime_state_root() == project / 'runtime/.state'
    assert osnative_live.default_agent_client_token_path() == project / 'runtime/.state/agent-client.token'
    assert osnative_live.default_runtime_runs_root() == project / 'runtime/.state/runs'


@pytest.mark.parametrize('configured', ['.custom-state', 'state with spaces', '../shared-state'])
def test_dotenv_state_is_resolved_against_runtime_and_not_the_calling_directory(project, tmp_path, monkeypatch, configured):
    (project / '.env').write_text(f"DSH_HOME='{configured}'\n")
    monkeypatch.chdir(tmp_path)
    expected = (project / 'runtime' / configured).resolve()
    assert osnative_live.default_runtime_state_root() == expected
    assert osnative_live.default_agent_client_token_path() == expected / 'agent-client.token'
    assert osnative_live.default_runtime_runs_root() == expected / 'runs'


def test_explicit_process_state_takes_precedence_over_dotenv(project, tmp_path, monkeypatch):
    (project / '.env').write_text('DSH_HOME=.dotenv-state\n')
    monkeypatch.setenv('DSH_HOME', '.process-state')
    assert osnative_live.default_runtime_state_root() == project / 'runtime/.process-state'
    monkeypatch.setenv('DSH_HOME', str(tmp_path / 'absolute-state'))
    assert osnative_live.default_runtime_state_root() == tmp_path / 'absolute-state'


@pytest.mark.parametrize('configured', ['', '   '])
def test_blank_process_state_means_default_not_dotenv(project, monkeypatch, configured):
    (project / '.env').write_text('DSH_HOME=.dotenv-state\n')
    monkeypatch.setenv('DSH_HOME', configured)
    assert osnative_live.default_runtime_state_root() == project / 'runtime/.state'


def test_runtime_binding_uses_the_same_dotenv_token_before_device_mutation(project, monkeypatch):
    state = project / 'runtime/.custom'
    state.mkdir()
    (state / 'agent-client.token').write_text('fixture-token')
    (project / '.env').write_text('DSH_HOME=.custom\n')
    requests = []

    class Opener:
        def open(self, request, timeout):
            requests.append(request)
            return io.BytesIO(json.dumps({'appfunctions_bridge': {'serial': 'emulator-5556'}}).encode())

    monkeypatch.setattr(runtime_target.request, 'build_opener', lambda *args: Opener())
    runtime_target.require_runtime_target('emulator-5556')
    runtime_target.require_runtime_target('emulator-5556', '.custom')
    assert len(requests) == 2
    assert all(request.get_header('Authorization') == 'Bearer fixture-token' for request in requests)


def _copy_state_helpers(project):
    package = project / 'src/osnativeworld'
    (package / 'benchmark').mkdir(parents=True)
    (package / '__init__.py').write_text('')
    (package / 'benchmark/__init__.py').write_text('')
    for relative in ('model_config.py', 'runtime_endpoints.py', 'benchmark/osnative_live.py'):
        shutil.copyfile(ROOT / 'src/osnativeworld' / relative, package / relative)


@pytest.mark.parametrize('process_value', [None, '.from-process'])
def test_initializer_freezes_one_absolute_path_for_pid_logs_token_and_runtime(project, tmp_path, process_value):
    _copy_state_helpers(project)
    (project / '.env').write_text("DSH_HOME='state from dotenv'\nOPENAI_API_KEY=fixture-only\n"
                                 'OPENAI_BASE_URL=https://invalid.example/v1\nOPENAI_MODEL=fixture\n')
    (project / '.env').chmod(0o600)
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    paths = source[source.index('STATE_DIR="$(PYTHONPATH='):source.index('python3 "$SCRIPT_DIR/runtime_target.py"')]
    config = source[source.index('load_model_config() {'):source.index('if [[ $RESTART_RUNTIME -eq 1 ]]')]
    harness = '''
set -Eeuo pipefail
PROJECT_ROOT="$1"
MODEL_OVERRIDE=""
SERIAL=emulator-5556
die() { echo "$*" >&2; exit 1; }
'''
    final = '''
load_model_config
python3 - "$STATE_DIR" "$DSH_HOME" "$PID_FILE" "$LAUNCH_LOG" "$CLIENT_TOKEN_FILE" <<'PY'
import json, sys
print(json.dumps(sys.argv[1:]))
PY
'''
    env = dict(os.environ)
    if process_value is None:
        env.pop('DSH_HOME', None)
    else:
        env['DSH_HOME'] = process_value
    completed = subprocess.run(['bash', '-c', harness + paths + config + final, 'state-test', str(project)],
                               cwd=tmp_path, env=env, capture_output=True, text=True, check=True)
    state = project / 'runtime' / (process_value or 'state from dotenv')
    assert json.loads(completed.stdout) == [str(state), str(state), str(state / 'runtime.pid'),
                                           str(state / 'logs/launcher.log'), str(state / 'agent-client.token')]
    assert 'fixture-only' not in completed.stdout + completed.stderr


@pytest.mark.parametrize('configured', ['.custom-state', 'state with spaces', '', '   '])
def test_node_runtime_state_resolution_matches_python_from_another_cwd(project, tmp_path, monkeypatch, configured):
    node = shutil.which('node')
    if node is None:
        pytest.skip('Node is not installed')
    source = (ROOT / 'runtime/start.mjs').read_text()
    definitions = source[source.index('const configuredStateRoot ='):source.index('const profileSource =')]
    script = "import { resolve } from 'node:path'; const runtimeRoot = process.argv[1];\n" + definitions + '\nprocess.stdout.write(stateRoot);'
    monkeypatch.setenv('DSH_HOME', configured)
    completed = subprocess.run([node, '--input-type=module', '-e', script, str(project / 'runtime')],
                               cwd=tmp_path, capture_output=True, text=True, check=True)
    assert Path(completed.stdout) == osnative_live.default_runtime_state_root()
