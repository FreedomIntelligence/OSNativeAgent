"""Exercise device model configuration without a device or model service."""

import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
from types import SimpleNamespace

import pytest


ROOT = Path(__file__).resolve().parents[1]
CLI = ROOT / "scripts/android/runtime_ondevice.py"


def private_file(path, content):
    path.write_text(content)
    path.chmod(0o600)
    return path


def parse_env(path):
    return dict(shlex.split(line)[0].split("=", 1) for line in path.read_text().splitlines() if line)


def fake_adb(tmp_path, monkeypatch):
    config = private_file(tmp_path / "ondevice.env", """OSA_MODEL_API_KEY=old-test-key
OSA_MODEL_BASE_URL=https://old.example/v1
OSA_MODEL_ID=old-model
OSA_MODEL_API=openai-completions
OSA_OBSERVATION_MODE=hybrid
OSA_MODEL_INPUT=text,image
OSA_MODEL_REASONING_EFFORT=high
OSA_MODEL_TEMPERATURE=0.8
OSA_MODEL_MAX_TOKENS=500
OSA_APPFN_BRIDGE_EXEC=adb
OSA_ANDROID_SERIAL=127.0.0.1:5555
""")
    calls = tmp_path / "adb-calls.jsonl"
    executable = tmp_path / "adb"
    executable.write_text("#!" + sys.executable + "\n" + '''import base64, json, os, pathlib, shlex, sys
args = sys.argv[3:]
config = pathlib.Path(os.environ["ONDEVICE_TEST_CONFIG"])
with open(os.environ["ONDEVICE_TEST_CALLS"], "a") as log:
    log.write(json.dumps(args) + "\\n")
if args[:4] == ["exec-out", "su", "0", "cat"]:
    print(config.read_text(), end="")
elif args[:4] == ["exec-out", "su", "0", "stat"]:
    print("10000:10000")
elif args == ["shell", "su", "0", "sh", "-s"]:
    script = sys.stdin.read()
    assert "umask 077" in script and "ondevice.env.incoming" in script
    assert "chown 10000:10000" in script and "restorecon -DF" in script
    line = next(line for line in script.splitlines() if line.startswith("printf %s "))
    content = base64.b64decode(shlex.split(line)[2])
    config.write_bytes(content)
    config.chmod(0o600)
else:
    raise SystemExit("unexpected operation: " + repr(args))
''')
    executable.chmod(0o700)
    monkeypatch.setenv("ONDEVICE_TEST_CONFIG", str(config))
    monkeypatch.setenv("ONDEVICE_TEST_CALLS", str(calls))
    return executable, config, calls


def run_config(adb, *arguments):
    return subprocess.run([sys.executable, str(CLI), "config", "--serial", "config-fixture-" + str(os.getpid()),
                           "--adb", str(adb), *arguments], text=True, capture_output=True)


def test_sync_replaces_model_settings_and_keeps_device_transport(tmp_path, monkeypatch):
    adb, config, calls = fake_adb(tmp_path, monkeypatch)
    model_env = private_file(tmp_path / ".env.device", """OPENAI_API_KEY='new-private-test-key'
OPENAI_BASE_URL=https://models.example
OPENAI_MODEL=device-model
OPENAI_API_FORMAT=responses
OSA_OBSERVATION_MODE=text
OSA_MODEL_REASONING_EFFORT=low
""")
    monkeypatch.setenv("OPENAI_MODEL", "host-model-must-not-win")
    result = run_config(adb, "--sync-model-env", "--env-file", str(model_env))
    assert result.returncode == 0, result.stderr
    assert json.loads(result.stdout)["updated"] is True
    values = parse_env(config)
    assert values["OSA_MODEL_ID"] == "device-model"
    assert values["OSA_MODEL_BASE_URL"] == "https://models.example/v1"
    assert values["OSA_MODEL_API"] == "openai-responses"
    assert values["OSA_OBSERVATION_MODE"] == values["OSA_MODEL_INPUT"] == "text"
    assert values["OSA_MODEL_REASONING_EFFORT"] == "low"
    assert "OSA_MODEL_TEMPERATURE" not in values
    assert "OSA_MODEL_MAX_TOKENS" not in values
    assert values["OSA_APPFN_BRIDGE_EXEC"] == "adb"
    assert values["OSA_ANDROID_SERIAL"] == "127.0.0.1:5555"
    assert values["OSA_MODEL_API_KEY"] == "new-private-test-key"
    assert config.stat().st_mode & 0o777 == 0o600
    assert "new-private-test-key" not in result.stdout + result.stderr + calls.read_text()
    assert [json.loads(line)[0] for line in calls.read_text().splitlines()] == ["exec-out", "exec-out", "shell"]
    again = run_config(adb, "--sync-model-env", "--env-file", str(model_env))
    assert again.returncode == 0 and json.loads(again.stdout)["updated"] is False


def test_retry_limits_sync_and_unset_without_reusing_old_device_values(tmp_path, monkeypatch):
    adb, config, _ = fake_adb(tmp_path, monkeypatch)
    basic = 'OPENAI_API_KEY=fixture-key\nOPENAI_BASE_URL=https://models.example/v1\nOPENAI_MODEL=fixture-model\n'
    fields = {'OSA_MODEL_MAX_RETRIES': '20', 'OSA_MODEL_FIRST_REQUEST_TIMEOUT_S': '150',
              'OSA_MODEL_RETRY_REQUEST_TIMEOUT_S': '180', 'OSA_MODEL_RECOVERY_WAIT_S': '300', 'OSA_INTENT_REVIEW': 'on'}
    env = private_file(tmp_path / '.env.retry', basic + ''.join(f'{k}={v}\n' for k, v in fields.items()))
    result = run_config(adb, '--sync-model-env', '--env-file', str(env))
    assert result.returncode == 0, result.stderr
    assert {key: parse_env(config)[key] for key in fields} == fields
    env.write_text(basic)
    result = run_config(adb, '--sync-model-env', '--env-file', str(env))
    assert result.returncode == 0, result.stderr
    assert not fields.keys() & parse_env(config).keys()


def test_native_operations_off_is_cleared_when_a_later_sync_omits_it(tmp_path, monkeypatch):
    adb, config, _ = fake_adb(tmp_path, monkeypatch)
    basic = 'OPENAI_API_KEY=fixture-key\nOPENAI_BASE_URL=https://models.example/v1\nOPENAI_MODEL=fixture-model\n'
    env = private_file(tmp_path / '.env.native', basic + 'OSA_NATIVE_OPERATIONS=off\nOSA_NATIVE_SUBSCRIPTIONS=keep\nOSA_EVENT_SOURCES=time\nOSA_TASK_LAYER=off\n')
    result = run_config(adb, '--sync-model-env', '--env-file', str(env))
    assert result.returncode == 0, result.stderr
    assert parse_env(config)['OSA_NATIVE_OPERATIONS'] == 'off'
    assert parse_env(config)['OSA_NATIVE_SUBSCRIPTIONS'] == 'keep'
    assert parse_env(config)['OSA_EVENT_SOURCES'] == 'time'
    assert parse_env(config)['OSA_TASK_LAYER'] == 'off'
    env.write_text(basic)
    result = run_config(adb, '--sync-model-env', '--env-file', str(env))
    assert result.returncode == 0, result.stderr
    assert 'OSA_NATIVE_OPERATIONS' not in parse_env(config)
    assert 'OSA_NATIVE_SUBSCRIPTIONS' not in parse_env(config)
    assert 'OSA_EVENT_SOURCES' not in parse_env(config)
    assert 'OSA_TASK_LAYER' not in parse_env(config)


@pytest.mark.parametrize('key,value', [
    ('OSA_MODEL_MAX_RETRIES', '101'), ('OSA_MODEL_MAX_RETRIES', '-1'),
    ('OSA_MODEL_FIRST_REQUEST_TIMEOUT_S', '0'), ('OSA_MODEL_RETRY_REQUEST_TIMEOUT_S', '601'),
    ('OSA_MODEL_RECOVERY_WAIT_S', 'NaN'), ('OSA_MODEL_RECOVERY_WAIT_S', ''),
    ('OSA_INTENT_REVIEW', 'enabled'),
])
def test_invalid_retry_settings_fail_before_runtime_launch(key, value):
    from osnativeworld.model_config import ModelConfigError, runtime_model_values
    with pytest.raises(ModelConfigError, match=key):
        runtime_model_values({'OPENAI_API_KEY': 'fixture-key', 'OPENAI_BASE_URL': 'https://models.example/v1',
                              'OPENAI_MODEL': 'fixture-model', key: value})


def test_worker_gate_is_saved_on_device_and_standalone_start_can_clear_it(tmp_path, monkeypatch):
    adb, config, _ = fake_adb(tmp_path, monkeypatch)
    monkeypatch.setenv('OSA_RATE_LIMIT_TOKEN', 'fixture-gate-token')
    result = run_config(adb, '--request-gate-url', 'http://127.0.0.1:37439', '--request-gate-id', 'pool-id')
    assert result.returncode == 0, result.stderr
    values = parse_env(config)
    assert values['OSA_RATE_LIMIT_URL'] == 'http://127.0.0.1:37439'
    assert values['OSA_RATE_LIMIT_ID'] == 'pool-id'
    assert values['OSA_RATE_LIMIT_TOKEN'] == 'fixture-gate-token'
    assert values['OSA_MODEL_ID'] == 'old-model'
    result = run_config(adb, '--clear-request-gate')
    assert result.returncode == 0, result.stderr
    assert not any(key.startswith('OSA_RATE_LIMIT_') for key in parse_env(config))


def test_explicit_switch_keeps_credentials_and_resets_optional_parameters(tmp_path, monkeypatch):
    adb, config, _ = fake_adb(tmp_path, monkeypatch)
    result = run_config(adb, "--model", "replacement", "--base-url", "https://other.example/v1",
                        "--model-api", "openai-responses", "--observation-mode", "text", "--reset-model-parameters")
    assert result.returncode == 0, result.stderr
    values = parse_env(config)
    assert values["OSA_MODEL_API_KEY"] == "old-test-key"
    assert values["OSA_MODEL_ID"] == "replacement"
    assert values["OSA_MODEL_BASE_URL"] == "https://other.example/v1"
    assert values["OSA_MODEL_API"] == "openai-responses"
    assert values["OSA_MODEL_INPUT"] == values["OSA_OBSERVATION_MODE"] == "text"
    assert "OSA_MODEL_REASONING_EFFORT" not in values and "OSA_MODEL_TEMPERATURE" not in values


def test_direct_parameters_use_the_same_normalization_without_reading_env(tmp_path, monkeypatch):
    adb, config, _ = fake_adb(tmp_path, monkeypatch)
    result = run_config(adb, "--model", "fixture:version", "--base-url", "https://models.example///",
                        "--observation-mode", "text", "--temperature", "0", "--env-file", str(tmp_path / 'absent.env'))
    assert result.returncode == 0, result.stderr
    values = parse_env(config)
    assert values['OSA_MODEL_ID'] == 'fixture:version'
    assert values['OSA_MODEL_BASE_URL'] == 'https://models.example/v1'
    assert values['OSA_MODEL_TEMPERATURE'] == '0.0'
    assert values['OSA_MODEL_INPUT'] == values['OSA_OBSERVATION_MODE'] == 'text'


@pytest.mark.parametrize('arguments', [
    ('--base-url', 'file:///fixture'),
    ('--base-url', 'https://user:private-value@models.example/v1'),
    ('--base-url', 'https://@models.example/v1'),
    ('--base-url', 'https://models.example/v1?token=private-value'),
    ('--base-url', 'https://models.example/v1#fragment'),
    ('--base-url', 'https://models.example:invalid/v1'),
    ('--model', 'invalid model'),
    ('--temperature', 'nan'),
    ('--reasoning-effort', 'unknown'),
])
def test_invalid_direct_parameters_never_write_private_device_configuration(tmp_path, monkeypatch, arguments):
    adb, config, calls = fake_adb(tmp_path, monkeypatch)
    before = config.read_bytes()
    result = run_config(adb, *arguments)
    assert result.returncode != 0
    assert config.read_bytes() == before
    assert all(json.loads(line)[0] == 'exec-out' for line in calls.read_text().splitlines())
    assert 'old-test-key' not in result.stdout + result.stderr
    assert 'private-value' not in result.stdout + result.stderr


def test_conflicting_observation_flags_never_touch_device(tmp_path, monkeypatch):
    adb, config, calls = fake_adb(tmp_path, monkeypatch)
    before = config.read_bytes()
    result = run_config(adb, "--observation-mode", "text", "--model-input", "text,image")
    assert result.returncode != 0
    assert "conflicts" in result.stderr
    assert config.read_bytes() == before and not calls.exists()


def test_device_bootstrap_uses_private_config_instead_of_host_environment(tmp_path):
    packaging = (ROOT / "scripts/android/package_runtime_ondevice.sh").read_text()
    entry = packaging.split('cat > "$STAGING/ondevice/start-runtime.sh" <<\'ENTRY\'\n', 1)[1].split("\nENTRY\n", 1)[0]
    runtime = tmp_path / "runtime"
    (runtime / "ondevice").mkdir(parents=True)
    script = runtime / "ondevice/start-runtime.sh"
    script.write_text(entry)
    state = tmp_path / "state"
    state.mkdir()
    private_file(state / "ondevice.env", "OSA_MODEL_API_KEY=device-test-key\nOSA_MODEL_ID=device-model\nOSA_MODEL_API=openai-responses\nOSA_OBSERVATION_MODE=text\n")
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    node = bin_dir / "node"
    node.write_text("#!" + sys.executable + "\nimport json, os\nprint(json.dumps({k: v for k, v in os.environ.items() if k.startswith(('OSA_MODEL_', 'OSA_OBSERVATION_', 'OPENAI_'))}))\n")
    node.chmod(0o700)
    result = subprocess.run(["sh", str(script)], text=True, capture_output=True, env={
        **os.environ, "PATH": str(bin_dir) + ":" + os.environ["PATH"], "DSH_HOME": str(state),
        "OSA_MODEL_ID": "host-model", "OSA_MODEL_REASONING_EFFORT": "high", "OSA_MODEL_INPUT": "text,image",
        "OSA_MODEL_TEMPERATURE": "0.9", "OPENAI_API_KEY": "host-test-key", "OSA_OBSERVATION_MODE": "hybrid",
        "OSA_MODEL_MAX_RETRIES": "100", "OSA_MODEL_FIRST_REQUEST_TIMEOUT_S": "600",
        "OSA_MODEL_RETRY_REQUEST_TIMEOUT_S": "600", "OSA_MODEL_RECOVERY_WAIT_S": "3600",
    })
    assert result.returncode == 0, result.stderr
    values = json.loads(result.stdout)
    assert values["OSA_MODEL_ID"] == "device-model" and values["OSA_MODEL_API"] == "openai-responses"
    assert values["OSA_OBSERVATION_MODE"] == "text" and values["OSA_MODEL_API_KEY"] == "device-test-key"
    assert not {"OSA_MODEL_REASONING_EFFORT", "OSA_MODEL_TEMPERATURE", "OSA_MODEL_INPUT", "OPENAI_API_KEY"} & values.keys()
    assert not {"OSA_MODEL_MAX_RETRIES", "OSA_MODEL_FIRST_REQUEST_TIMEOUT_S",
                "OSA_MODEL_RETRY_REQUEST_TIMEOUT_S", "OSA_MODEL_RECOVERY_WAIT_S"} & values.keys()


def initialize_fixture(tmp_path, monkeypatch, *, stuck_listener=False, reported=None):
    spec = importlib.util.spec_from_file_location('ondevice_initialize_fixture', CLI)
    operation = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(operation)
    events = []
    clock = SimpleNamespace(now=0)
    def sleep(seconds):
        clock.now += seconds
    monkeypatch.setattr(operation, 'time', SimpleNamespace(monotonic=lambda: clock.now, sleep=sleep))
    private = 'private-device-fixture-key'
    state = SimpleNamespace(config=(
        'OSA_MODEL_API_KEY=' + private + '\nOSA_MODEL_BASE_URL=https://old.example/v1\n'
        'OSA_MODEL_ID=old-model\nOSA_MODEL_API=openai-completions\n'
        'OSA_OBSERVATION_MODE=hybrid\nOSA_MODEL_INPUT=text,image\n'
        'OSA_MODEL_REASONING_EFFORT=high\nOSA_MODEL_TEMPERATURE=0.8\n'),
        stopping=False, stopped_polls=0, listening=True)
    class Client:
        def status(self):
            events.append('status')
            values = dict(shlex.split(line)[0].split('=', 1) for line in state.config.splitlines())
            runtime = {'deployment': 'ondevice', 'model': values['OSA_MODEL_ID'],
                'api': values['OSA_MODEL_API'], 'observation_mode': values['OSA_OBSERVATION_MODE'],
                'model_input': values['OSA_MODEL_INPUT'], 'reasoning_effort': values.get('OSA_MODEL_REASONING_EFFORT'),
                'temperature': float(values['OSA_MODEL_TEMPERATURE']) if 'OSA_MODEL_TEMPERATURE' in values else None,
                'max_tokens': None}
            runtime.update(reported or {})
            return SimpleNamespace(status_code=200, body={'runtime': runtime,
                'android_connected': True, 'accessibility_connected': True,
                'capability_catalog': {'ready': True}, 'appfunctions_bridge': {'transport_ready': True}})
        def control(self, action):
            events.append('control:' + action)
            return SimpleNamespace(status_code=200, body={})
    class Device:
        client = Client()
        def __init__(self, *args): pass
        def __enter__(self): return self
        def __exit__(self, *args): pass
        def command(self, *args, **kwargs):
            if args == ('shell', 'id', '-u'):
                return '2000'
            if args[:4] == ('exec-out', 'su', '0', 'cat'):
                if args[4] == operation.DEVICE_STATE + '/ondevice.env':
                    return state.config
                assert args[4:] == ('/proc/net/tcp', '/proc/net/tcp6')
                if state.stopping:
                    state.stopped_polls += 1
                    if not stuck_listener and state.stopped_polls > 2:
                        state.listening = False
                events.append('listener:open' if state.listening else 'listener:closed')
                return '0: 0100007F:923D 00000000:0000 0A\n' if state.listening else ''
            if args[:4] == ('exec-out', 'su', '0', 'stat'):
                return '10000:10000'
            if args == ('shell', 'su', '0', 'sh', '-s'):
                script = kwargs['input']
                if script.startswith('pkill'):
                    events.append('stop')
                    state.stopping = True
                else:
                    import base64
                    line = next(line for line in script.splitlines() if line.startswith('printf %s '))
                    state.config = base64.b64decode(shlex.split(line)[2]).decode()
                    events.append('save')
                return ''
            if args[:3] == ('shell', 'run-as', 'com.termux'):
                assert not state.listening
                events.append('start')
                state.listening = True
                state.stopping = False
                return ''
            if args[:3] == ('shell', 'am', 'start'):
                events.append('activity')
                return ''
            raise AssertionError(args)
    monkeypatch.setattr(operation, 'OnDeviceRuntime', Device)
    monkeypatch.setattr(operation, 'ensure_termux_host_active', lambda device: events.append('termux'))
    monkeypatch.setattr(operation, 'synchronize_tls_clock', lambda device: False)
    monkeypatch.setattr(operation, 'subprocess', SimpleNamespace(
        run=lambda *args, **kwargs: events.append('permissions'), DEVNULL=subprocess.DEVNULL,
        TimeoutExpired=subprocess.TimeoutExpired))
    monkeypatch.setenv('OSA_DEPLOY_LEASE_HELD', 'fixture-device')
    monkeypatch.setattr(sys, 'argv', [str(CLI), 'initialize', '--serial', 'fixture-device',
        '--model', 'replacement:version', '--base-url', 'https://new.example',
        '--model-api', 'openai-responses', '--observation-mode', 'text',
        '--reset-model-parameters', '--temperature', '0', '--wait', '1'])
    return operation, state, events, private


def test_initialize_cli_waits_for_old_listener_then_verifies_and_enables_new_runtime(tmp_path, monkeypatch, capsys):
    operation, state, events, private = initialize_fixture(tmp_path, monkeypatch)
    operation.main()
    captured = capsys.readouterr()
    runtime = json.loads(captured.out)['runtime']
    assert runtime['model'] == 'replacement:version' and runtime['api'] == 'openai-responses'
    assert runtime['observation_mode'] == 'text' and runtime['temperature'] == 0
    assert runtime['reasoning_effort'] is None and runtime['max_tokens'] is None
    assert state.stopped_polls == 3
    assert events.index('stop') < events.index('listener:closed') < events.index('start') < events.index('status')
    assert events.index('status') < events.index('control:enable')
    assert private not in captured.out + captured.err
    assert 'OSA_MODEL_BASE_URL=https://new.example/v1' in state.config


def test_initialize_cli_fails_before_start_when_old_listener_cannot_stop(tmp_path, monkeypatch, capsys):
    operation, _, events, private = initialize_fixture(tmp_path, monkeypatch, stuck_listener=True)
    with pytest.raises(operation.OsnativeLiveError, match='previous runtime is still listening') as failure:
        operation.main()
    captured = capsys.readouterr()
    assert 'start' not in events and 'status' not in events and 'control:enable' not in events
    assert private not in str(failure.value) + captured.out + captured.err


def test_numeric_output_budget_is_accepted_without_string_coercion(tmp_path, monkeypatch):
    operation, _, _, _ = initialize_fixture(tmp_path, monkeypatch)
    operation.verify_runtime_settings({'runtime': {'max_tokens': 16384}}, {'max_tokens': 16384})
    for value in ['16384', True, 16383, None]:
        with pytest.raises(operation.OsnativeLiveError, match='max_tokens'):
            operation.verify_runtime_settings({'runtime': {'max_tokens': value}}, {'max_tokens': 16384})


def test_retry_policy_requires_matching_limits_and_live_recovery_service(tmp_path, monkeypatch):
    operation, _, _, _ = initialize_fixture(tmp_path, monkeypatch)
    policy = {'max_retries': 20, 'first_request_timeout_s': 150,
              'retry_request_timeout_s': 180, 'recovery_wait_s': 300}
    expected = {'model_request_policy': policy}
    runtime = {'model_request_policy': policy,
               'model_recovery': {'enabled': True, 'wait_ms': 300000, 'checkpoint_scope': 'live_process_only'}}
    operation.verify_runtime_settings({'runtime': runtime}, expected)
    for field in policy:
        for wrong in [str(policy[field]), True, policy[field] + 1]:
            stale = {**runtime, 'model_request_policy': {**policy, field: wrong}}
            with pytest.raises(operation.OsnativeLiveError, match='model_request_policy'):
                operation.verify_runtime_settings({'runtime': stale}, expected)
    for wrong in [None, {'enabled': False}, {'enabled': True, 'wait_ms': 300000, 'checkpoint_scope': 'durable'}]:
        with pytest.raises(operation.OsnativeLiveError, match='model_recovery'):
            operation.verify_runtime_settings({'runtime': {**runtime, 'model_recovery': wrong}}, expected)


@pytest.mark.parametrize('reported', [
    {'model': 'old-model'}, {'api': 'openai-completions'}, {'observation_mode': 'hybrid'},
    {'model_input': 'text,image'}, {'reasoning_effort': 'high'}, {'temperature': 0.8},
    {'temperature': False}, {'max_tokens': 500}, {'deployment': 'host'},
])
def test_initialize_cli_never_enables_or_reports_success_for_stale_model_settings(tmp_path, monkeypatch, capsys, reported):
    operation, _, events, private = initialize_fixture(tmp_path, monkeypatch, reported=reported)
    with pytest.raises(operation.OsnativeLiveError, match='has not applied the saved configuration') as failure:
        operation.main()
    captured = capsys.readouterr()
    assert 'start' in events and 'status' in events and 'control:enable' not in events
    assert captured.out == ''
    assert private not in str(failure.value) + captured.out + captured.err


@pytest.mark.parametrize('wait', ['nan', 'inf', '0', '-1'])
def test_cli_rejects_unbounded_or_nonpositive_wait_before_device_operations(tmp_path, wait):
    result = subprocess.run([sys.executable, str(CLI), 'initialize', '--serial', 'fixture-device',
        '--wait', wait], text=True, capture_output=True)
    assert result.returncode != 0 and '--wait must be a positive finite number' in result.stderr
