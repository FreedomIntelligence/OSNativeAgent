"""Whole-scene scheduling, worker isolation, immutable attempts and resume."""
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
import json
from pathlib import Path
import shutil
import threading
import time

import pytest

from run_worker_pool import load_pool, reusable_after_user_reply_failure, retryable_after_service_failure, freeze_model_configuration, pool_model_environment, prepare_worker_devices, resume_measurement_jobs, stop_managed_runtime
from experiment_config import ExperimentConfig
from osnativeworld.worker_queue import SceneExecutionError, run_pool, save


def test_ondevice_pool_cleanup_uses_selected_phone_and_respects_another_lease(tmp_path, monkeypatch):
    from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease, BenchmarkDeviceInUseError
    import osnativeworld.benchmark.ondevice_runtime as runtime
    acquire = BenchmarkDeviceLease.acquire
    monkeypatch.setattr(BenchmarkDeviceLease, 'acquire', lambda **kw: acquire(**kw, runtime_root=tmp_path))
    commands = []
    class Device:
        def __init__(self, serial):
            self.serial = serial
        def command(self, *args, **kwargs):
            commands.append((self.serial, args, kwargs))
    monkeypatch.setattr(runtime, 'OnDeviceRuntime', Device)
    worker = {'id': 'phone', 'config': ExperimentConfig(serial='emulator-5678', deployment='ondevice',
                                                      state_home=str(tmp_path / 'no-host-pid'))}
    with acquire(serial='emulator-5678', run_id='new-owner', runner='test', runtime_root=tmp_path):
        with pytest.raises(BenchmarkDeviceInUseError):
            stop_managed_runtime(worker)
    assert commands == []
    stop_managed_runtime(worker)
    assert len(commands) == 1 and commands[0][0] == 'emulator-5678'
    assert commands[0][1] == ('shell', 'su', '0', 'sh', '-s')
    assert '[n]ode start.mjs' in commands[0][2]['input']


def fake_run(job, attempt, worker, environment, stop):
    root = attempt / 'run'
    folder = root / 'scenes' / job['name']
    save(folder / 'scenario.json', {'scenario_id': job['name']})
    save(folder / 'report.json', {'run_id': 'run-' + job['name'], 'scenario_id': job['name']})
    save(root / 'summary.json', {'scenes': [{'name': job['name'], 'report': f'scenes/{job["name"]}/report.json',
                                           'execution_valid': True, 'score_status': 'not_requested'}]})
    return root


def test_delayed_phone_does_not_reserve_work_before_admission(tmp_path):
    waiting = threading.Event()
    release = threading.Event()
    calls = []
    def admit(worker, stop):
        if worker['id'] == 'late':
            waiting.set()
            assert release.wait(5)
        return True
    def execute(job, attempt, worker, env, stop):
        assert worker['id'] == 'ready'
        assert waiting.wait(5)
        calls.append(job['name'])
        result = fake_run(job, attempt, worker, env, stop)
        if len(calls) == 3:
            release.set()
        return result
    state = run_pool([{'name': name} for name in 'abc'], tmp_path / 'queue', identity={},
                     workers=[{'id': 'late'}, {'id': 'ready'}], before_work=admit, execute=execute)
    assert calls == list('abc')
    assert all(row['status'] == 'complete' for row in state['jobs'])
    assert all(attempt['worker'] == 'ready' for row in state['jobs'] for attempt in row['attempts'])


def test_phone_can_join_remaining_queue_after_being_released(tmp_path):
    initial_started = threading.Event()
    late_started = threading.Event()
    def admit(worker, stop):
        if worker['id'] == 'late':
            assert initial_started.wait(5)
        return True
    def execute(job, attempt, worker, env, stop):
        if worker['id'] == 'ready' and job['name'] == 'a':
            initial_started.set()
            assert late_started.wait(5)
        elif worker['id'] == 'late':
            late_started.set()
        return fake_run(job, attempt, worker, env, stop)
    state = run_pool([{'name': name} for name in 'ab'], tmp_path / 'queue', identity={},
                     workers=[{'id': 'ready'}, {'id': 'late'}], before_work=admit, execute=execute)
    assert all(row['status'] == 'complete' for row in state['jobs'])
    assert {row['attempts'][0]['worker'] for row in state['jobs']} == {'ready', 'late'}


def test_unavailable_phone_is_skipped_without_an_attempt_or_scene_failure(tmp_path):
    state = run_pool([{'name': 'a'}], tmp_path / 'queue', identity={}, workers=[{'id': 'offline'}],
                     before_work=lambda worker, stop: False, execute=lambda *args: pytest.fail('Not admitted'))
    assert state['jobs'][0]['status'] == 'pending' and state['jobs'][0]['attempts'] == []


def test_workers_overlap_but_each_phone_runs_whole_scenes_serially_and_resume_skips(tmp_path):
    active = set()
    barrier = threading.Barrier(2)
    lock = threading.Lock()
    seen, concurrency = [], []

    def execute(job, attempt, worker, env, stop):
        with lock:
            assert worker['id'] not in active
            active.add(worker['id'])
            seen.append((worker['id'], job['name']))
            concurrency.append(len(active))
        if job['name'] in {'a', 'b'}:
            barrier.wait(timeout=5)
        time.sleep(.01)
        result = fake_run(job, attempt, worker, env, stop)
        with lock:
            active.remove(worker['id'])
        return result

    jobs = [{'name': name} for name in 'abcd']
    workers = [{'id': 'w0'}, {'id': 'w1'}]
    output = tmp_path / 'pool'
    state = run_pool(jobs, output, identity={}, workers=workers, execute=execute)
    assert max(concurrency) == 2
    assert all(row['status'] == 'complete' for row in state['jobs'])
    assert sorted(name for _, name in seen) == list('abcd')
    calls = []
    resumed = run_pool(jobs, output, identity={}, workers=workers, execute=lambda *a: calls.append(a),
                       resume=True, prepare=lambda: pytest.fail('Finished resume must not initialize phones'))
    assert not calls
    assert [len(row['attempts']) for row in resumed['jobs']] == [1] * 4
    summary = json.loads((output / 'summary.json').read_text())
    assert all(not Path(row['report']).is_absolute() and not Path(row['scene_dir']).is_absolute() for row in summary['scenes'])


def test_failed_worker_is_quarantined_and_explicit_retry_keeps_old_attempt(tmp_path):
    jobs, workers = [{'name': 'a'}, {'name': 'b'}], [{'id': 'w0'}]
    root = tmp_path / 'pool'

    def fail(job, attempt, *_):
        (attempt / 'partial.txt').write_text('preserve evidence')
        raise RuntimeError('fake_device_unhealthy')

    first = run_pool(jobs, root, identity={}, workers=workers, execute=fail)
    assert [row['status'] for row in first['jobs']] == ['failed', 'pending']
    second = run_pool(jobs, root, identity={}, workers=workers, execute=fake_run, resume=True)
    assert [row['status'] for row in second['jobs']] == ['failed', 'complete']
    third = run_pool(jobs, root, identity={}, workers=workers, execute=fake_run, resume=True, retry_failed=True)
    assert [row['status'] for row in third['jobs']] == ['complete', 'complete']
    assert (root / 'attempts/a/0001/partial.txt').read_text() == 'preserve evidence'
    assert len(third['jobs'][0]['attempts']) == 2


def test_moved_pool_resumes_with_same_bytes_and_rejects_changed_sources_or_artifacts(tmp_path):
    jobs = [{'name': 'a', 'source': '/old/checkout/source.json', 'user_fixture': '/old/fixture.json', 'source_sha256': 'a' * 64}]
    workers = [{'id': 'w0'}]
    original = tmp_path / 'original'
    run_pool(jobs, original, identity={}, workers=workers, execute=fake_run)
    moved = tmp_path / 'moved'
    shutil.copytree(original, moved)
    new_jobs = [{**jobs[0], 'source': '/new/checkout/source.json', 'user_fixture': '/new/fixture.json'}]
    assert run_pool(new_jobs, moved, identity={}, workers=workers, execute=fake_run, resume=True)['jobs'][0]['status'] == 'complete'
    with pytest.raises(ValueError, match='sources changed'):
        run_pool([{**new_jobs[0], 'source_sha256': 'b' * 64}], moved, identity={}, workers=workers, execute=fake_run, resume=True)
    (moved / 'attempts/a/0001/run/scenes/a/report.json').write_text('{}')
    with pytest.raises(ValueError, match='artifact changed'):
        run_pool(new_jobs, moved, identity={}, workers=workers, execute=fake_run, resume=True)


def test_legacy_source_registration_does_not_block_resume_but_fields_and_model_still_match(tmp_path):
    from osnativeworld.worker_queue import digest
    contract = {'task_id': 'T1', 'capabilities_sha256': 'old-capabilities',
                'reader_sources_sha256': 'old-code', 'required_stages': ['final']}
    entry = {'id': 'example_scene', 'tasks': [{'task_id': 'T1', 'measurement_contract': contract,
              'business_checks': [{'kind': 'purchase', 'maximum_total': 50}],
              'rubrics': [{'text': 'Notify only after user approval'}],
              'lineage': {'rule_alias': 'purchase_notice'}}]}
    jobs = [{'name': 'a', 'measurement': {
        'scenario_id': 'example_scene', 'source_sha256': digest(entry),
        'fields': [{'path': 'apps.notes.count', 'type': 'integer'}],
        'task_contracts': [deepcopy(contract)],
    }}]
    identity = {'model': 'model-a', 'sources': {'removed_scorer.py': 'old-code'}}
    output, workers = tmp_path / 'pool', [{'id': 'w0'}]
    run_pool(jobs, output, identity=identity, workers=workers, execute=fake_run)
    queue = json.loads((output / 'queue.json').read_text())
    legacy_fingerprint = digest({'configuration': identity, 'jobs': jobs})
    queue['fingerprint'] = legacy_fingerprint
    save(output / 'queue.json', queue)
    registration = (output / 'registration.json').read_bytes()
    current = deepcopy(jobs)
    task = current[0]['measurement']['task_contracts'][0]
    task.pop('reader_sources_sha256')
    task['capabilities_sha256'] = 'new-capabilities'
    entry['tasks'][0]['measurement_contract'] = deepcopy(task)
    current[0]['measurement']['source_sha256'] = digest(entry)
    suite = tmp_path / 'suite.json'
    save(suite, {'scenarios': [entry]})
    def adapter(previous, proposed):
        return resume_measurement_jobs(previous, proposed, suite_path=suite)
    def no_execution(*args):
        pytest.fail('Completed evidence must not be recaptured')
    # The generic scheduler never waives task hashes without explicit proof.
    with pytest.raises(ValueError, match='sources changed'):
        run_pool(current, output, identity={'model': 'model-a'}, workers=workers,
                 execute=no_execution, resume=True)
    original_current = deepcopy(current)
    resumed = run_pool(current, output, identity={'model': 'model-a'}, workers=workers,
                       execute=no_execution, resume=True, resume_adapter=adapter)
    assert resumed['fingerprint'] == legacy_fingerprint
    assert (output / 'registration.json').read_bytes() == registration
    assert current == original_current
    with pytest.raises(ValueError, match='sources changed'):
        run_pool(current, output, identity={'model': 'model-b'}, workers=workers,
                 execute=no_execution, resume=True, resume_adapter=adapter)
    # Scoring-only changes can keep the same execution scenario, fields and
    # stages. Reconstructing the full old entry must still detect each one.
    for key, replacement in [
        ('business_checks', [{'kind': 'purchase', 'maximum_total': 500}]),
        ('rubrics', [{'text': 'Notify without user approval'}]),
        ('lineage', {'rule_alias': 'another_notice'}),
    ]:
        changed_entry, changed_jobs = deepcopy(entry), deepcopy(current)
        changed_entry['tasks'][0][key] = replacement
        changed_jobs[0]['measurement']['source_sha256'] = digest(changed_entry)
        save(suite, {'scenarios': [changed_entry]})
        with pytest.raises(ValueError, match='legacy measurement registration does not match'):
            run_pool(changed_jobs, output, identity={'model': 'model-a'}, workers=workers,
                     execute=no_execution, resume=True, resume_adapter=adapter)
    save(suite, {'scenarios': [entry]})
    mismatched = deepcopy(current)
    mismatched[0]['measurement']['source_sha256'] = 'unverified-current-registration'
    with pytest.raises(ValueError, match='current measurement registration does not match'):
        run_pool(mismatched, output, identity={'model': 'model-a'}, workers=workers,
                 execute=no_execution, resume=True, resume_adapter=adapter)
    current[0]['measurement']['fields'][0]['type'] = 'string'
    with pytest.raises(ValueError, match='sources changed'):
        run_pool(current, output, identity={'model': 'model-a'}, workers=workers,
                 execute=no_execution, resume=True, resume_adapter=adapter)
    assert (output / 'registration.json').read_bytes() == registration


def test_supervisor_lock_prevents_two_dispatchers(tmp_path):
    root = tmp_path / 'pool'
    entered, release = threading.Event(), threading.Event()

    def execute(*args):
        entered.set()
        assert release.wait(5)
        return fake_run(*args)

    with ThreadPoolExecutor(1) as executor:
        first = executor.submit(run_pool, [{'name': 'a'}], root, identity={}, workers=[{'id': 'w0'}], execute=execute)
        assert entered.wait(5)
        try:
            with pytest.raises(ValueError, match='Another supervisor'):
                run_pool([{'name': 'a'}], root, identity={}, workers=[{'id': 'w0'}], execute=fake_run, resume=True)
        finally:
            release.set()
        first.result()


def test_resume_preserves_orphan_attempt_left_before_queue_commit(tmp_path):
    jobs, workers = [{'name': 'a'}, {'name': 'b'}], [{'id': 'w0'}]
    output = tmp_path / 'pool'
    run_pool(jobs, output, identity={}, workers=workers,
             execute=lambda *args: (_ for _ in ()).throw(RuntimeError('stop')))
    orphan = output / 'attempts/b/0001'
    orphan.mkdir(parents=True)
    (orphan / 'partial.txt').write_text('crash evidence')
    resumed = run_pool(jobs, output, identity={}, workers=workers, execute=fake_run, resume=True)
    assert resumed['jobs'][1]['status'] == 'complete'
    assert resumed['jobs'][1]['attempts'][0]['directory'] == 'attempts/b/0002'
    assert (orphan / 'partial.txt').read_text() == 'crash evidence'


def pool_file(tmp_path, change=None):
    experiment = tmp_path / 'experiment.json'
    experiment.write_text('{}')
    data = {'protocol': 'osnative.worker_pool.v1', 'experiment': 'experiment.json', 'workers': [
        {'id': 'w0', 'serial': 'emulator-5554', 'avd': 'worker-0', 'link_port': 37537, 'client_port': 37538},
        {'id': 'w1', 'serial': 'emulator-5556', 'avd': 'worker-1', 'link_port': 37637, 'client_port': 37638}]}
    if change:
        change(data)
    source = tmp_path / 'pool.json'
    source.write_text(json.dumps(data))
    return source


@pytest.mark.parametrize('change', [
    lambda data: data['workers'][1].update(serial='emulator-5554'),
    lambda data: data['workers'][1].update(client_port=37537),
    lambda data: data['workers'][1].update(avd='worker-0'),
    lambda data: data['workers'][1].update(state_home='workers/w0/state'),
    lambda data: data['workers'][1].update(state_home='../external'),
    lambda data: data['workers'][1].update(client_port=5554),
])
def test_pool_rejects_shared_device_ports_avd_state_and_path_escape(tmp_path, change):
    with pytest.raises(ValueError):
        load_pool(pool_file(tmp_path, change), tmp_path / 'output')


def test_worker_directories_are_separate_and_relative_to_pool_output(tmp_path):
    _, _, workers = load_pool(pool_file(tmp_path), tmp_path / 'output')
    values = [path for worker in workers for path in worker['config'].runtime_environment().values() if path.startswith('/')]
    assert len(set(values)) == 6
    assert all(Path(path).is_relative_to(tmp_path / 'output') for path in values)


def model_env(tmp_path, model='teacher-a', key='private-key', **options):
    path = tmp_path / 'model.env'
    values = {'OPENAI_API_KEY': key, 'OPENAI_BASE_URL': 'https://model.example.invalid/v1',
              'OPENAI_MODEL': model, 'OSNATIVEWORLD_USER_AGENT_MODEL': 'fixed-user', **options}
    path.write_text(''.join(f'{k}={v}\n' for k, v in values.items()))
    path.chmod(0o600)
    return path


def test_pool_freezes_inherited_models_without_recording_keys(tmp_path):
    config, identity, _ = freeze_model_configuration(ExperimentConfig(), env_file=model_env(tmp_path), environ={})
    assert config.agent_model == 'teacher-a'
    assert config.user_model == 'fixed-user'
    assert identity['agent']['model'] == 'teacher-a'
    assert 'private-key' not in json.dumps(identity)
    _, rotated, _ = freeze_model_configuration(ExperimentConfig(), env_file=model_env(tmp_path, key='rotated-key'), environ={})
    assert rotated == identity


@pytest.mark.parametrize('options', [
    {'OPENAI_MODEL': 'teacher-b'},
    {'OPENAI_BASE_URL': 'https://other.example.invalid/v1'},
    {'OPENAI_API_FORMAT': 'responses'},
    {'OSA_OBSERVATION_MODE': 'text'},
    {'OSA_MODEL_MAX_OUTPUT_TOKENS': '16384'},
    {'OSA_INTENT_REVIEW': 'on'},
    {'OSNATIVEWORLD_USER_AGENT_MODEL': 'other-user'},
    {'OSNATIVEWORLD_USER_AGENT_FALLBACK_MODEL': 'backup-user'},
])
def test_pool_resume_rejects_changed_effective_model_settings(tmp_path, options):
    _, first, _ = freeze_model_configuration(ExperimentConfig(), env_file=model_env(tmp_path), environ={})
    run_pool([{'name': 'a'}], tmp_path / 'pool', identity={'model_configuration': first},
             workers=[{'id': 'w0'}], execute=fake_run)
    _, second, _ = freeze_model_configuration(ExperimentConfig(), env_file=model_env(tmp_path, **options), environ={})
    with pytest.raises(ValueError, match='configuration or scenario sources changed'):
        run_pool([{'name': 'a'}], tmp_path / 'pool', identity={'model_configuration': second},
                 workers=[{'id': 'w0'}], execute=lambda *args: pytest.fail('Changed settings must not execute'), resume=True)


def test_explicit_experiment_models_override_dotenv_defaults(tmp_path):
    config, identity, _ = freeze_model_configuration(ExperimentConfig(agent_model='chosen-agent', user_model='chosen-user'),
                                                    env_file=model_env(tmp_path), environ={})
    assert config.agent_model == identity['agent']['model'] == 'chosen-agent'
    assert config.user_model == identity['user']['model'] == 'chosen-user'


def test_pool_freezes_env_turn_budget_and_rejects_budget_changes_on_resume(tmp_path):
    path = model_env(tmp_path, OSNATIVE_TURN_TIMEOUT_S='3600')
    config, identity, _ = freeze_model_configuration(ExperimentConfig(turn_timeout_s=1800), env_file=path, environ={})
    assert config.turn_timeout_s == identity['agent']['turn_timeout_s'] == 3600
    run_pool([{'name': 'a'}], tmp_path / 'pool', identity=identity, workers=[{'id': 'w0'}], execute=fake_run)
    path = model_env(tmp_path, OSNATIVE_TURN_TIMEOUT_S='1800')
    _, changed, _ = freeze_model_configuration(ExperimentConfig(), env_file=path, environ={})
    with pytest.raises(ValueError, match='configuration or scenario sources changed'):
        run_pool([{'name': 'a'}], tmp_path / 'pool', identity=changed, workers=[{'id': 'w0'}],
                 execute=lambda *a: pytest.fail('Changed budget must not execute'), resume=True)


@pytest.mark.parametrize('value', ['wrong', '0', '-1', 'nan', 'inf'])
def test_invalid_env_turn_budget_is_rejected_before_execution(tmp_path, value):
    with pytest.raises(ValueError, match='finite and positive'):
        freeze_model_configuration(ExperimentConfig(), env_file=model_env(tmp_path, OSNATIVE_TURN_TIMEOUT_S=value), environ={})


def test_pool_cli_applies_env_budget_to_every_worker(tmp_path, monkeypatch, capsys):
    import run_worker_pool
    model_env(tmp_path, OSNATIVE_TURN_TIMEOUT_S='3600').rename(tmp_path / '.env')
    config = pool_file(tmp_path)
    monkeypatch.setattr(run_worker_pool, 'ROOT', tmp_path)
    assert run_worker_pool.main(['--config', str(config), '--output', str(tmp_path / 'output'), '--dry-run']) == 0
    plan = json.loads(capsys.readouterr().out)
    assert len(plan['workers']) == 2
    assert all(row['config']['turn_timeout_s'] == 3600 for row in plan['workers'])
    assert not (tmp_path / 'output').exists()


def test_pool_dotenv_wins_over_inherited_models_and_preserves_worker_controls(tmp_path):
    path = model_env(tmp_path, model='glm-local')
    inherited = {'OPENAI_MODEL': 'inherited-gpt', 'OPENAI_API_KEY': 'inherited-key',
                 'OSA_MODEL_TEMPERATURE': '0.9', 'OPENAI_API_FORMAT': 'responses',
                 'DSH_HOME': '/private-worker', 'OSA_REQUEST_GATE_URL': 'http://local-gate'}
    environment = pool_model_environment(path, environ=inherited)
    assert environment['OPENAI_MODEL'] == 'glm-local'
    assert environment['OPENAI_API_KEY'] == 'private-key'
    assert environment['DSH_HOME'] == '/private-worker'
    assert environment['OSA_REQUEST_GATE_URL'] == 'http://local-gate'
    assert 'OSA_MODEL_TEMPERATURE' not in environment
    assert 'OPENAI_API_FORMAT' not in environment
    config, identity, _ = freeze_model_configuration(ExperimentConfig(), env_file=path, environ=inherited)
    assert config.agent_model == identity['agent']['model'] == 'glm-local'
    assert 'private-key' not in json.dumps(identity)


@pytest.mark.parametrize('failure', ['missing', 'unverified', 'wrong_device', None])
def test_worker_initialization_requires_all_device_readiness_reports(tmp_path, monkeypatch, failure):
    output = tmp_path / 'output'
    _, _, workers = load_pool(pool_file(tmp_path), output)
    calls = []
    def run(command, **kwargs):
        if '--device-report' not in command:
            return
        calls.append(command)
        assert command[command.index('--app-setup') + 1] == 'check'
        config = json.loads(Path(command[command.index('--config') + 1]).read_text())
        assert kwargs['env']['DSH_HOME'] == config['state_home']
        report = Path(command[command.index('--device-report') + 1])
        if failure != 'missing':
            save(report, {'verified': failure != 'unverified',
                          'serial': 'emulator-5680' if failure == 'wrong_device' else config['serial']})
    monkeypatch.setattr('run_worker_pool.subprocess.run', run)
    started = []
    if failure is None:
        prepare_worker_devices(workers, output, {'DSH_HOME': '/parent-state'}, started)
        assert len(calls) == len(started) == len(workers)
    else:
        with pytest.raises((ValueError, FileNotFoundError)):
            prepare_worker_devices(workers, output, {'DSH_HOME': '/parent-state'}, started)
        assert len(calls) == len(started) == 1


def test_recoverable_scene_error_keeps_failed_evidence_and_worker_consumes_next_job(tmp_path):
    output = tmp_path / "pool"
    calls = []
    def execute(job, attempt, worker, environment, stop):
        calls.append(job["name"])
        if job["name"] == "a":
            (attempt / "failed-reply.txt").write_text("preserved invalid reply")
            raise SceneExecutionError("user_reply_protocol", quarantine_worker=False)
        return fake_run(job, attempt, worker, environment, stop)
    state = run_pool([{"name": "a"}, {"name": "b"}], output, identity={}, workers=[{"id": "w0"}], execute=execute)
    assert calls == ["a", "b"] and [row["status"] for row in state["jobs"]] == ["failed", "complete"]
    assert state["jobs"][0]["attempts"][0]["worker_quarantined"] is False
    assert (output / "attempts/a/0001/failed-reply.txt").read_text() == "preserved invalid reply"
    assert json.loads((output / "summary.json").read_text())["queue_complete"] is False


@pytest.mark.parametrize("change", [None, {"cleanup_valid": False}, {"interrupted": True},
    {"tool_infrastructure_errors": ["device_error"]}, {"user_actor_error": "transport_timeout"}])
def test_reuse_classification_requires_verified_clean_phone_and_reply_protocol_error(tmp_path, change):
    root = tmp_path / "run"
    folder = root / "scenes/scene"
    save(root / "summary.json", {"scenes": [{"report": "scenes/scene/report.json"}]})
    report = {"user_actor_valid": False, "user_actor_error": "CommonUserActorError:UserAgentProtocolError:bad_reply",
              "cleanup_valid": True, "interrupted": False, "tool_infrastructure_errors": []}
    if change:
        report.update(change)
    save(folder / "report.json", report)
    save(folder / "device-after.json", {"verified": True})
    assert reusable_after_user_reply_failure(root) is (change is None)
    save(folder / "device-after.json", {"verified": False})
    assert reusable_after_user_reply_failure(root) is False
    (folder / "device-after.json").unlink()
    assert reusable_after_user_reply_failure(root) is False


def test_model_service_failure_reruns_scene_on_same_worker_within_budget(tmp_path):
    output = tmp_path / "pool"
    calls = []
    def execute(job, attempt, worker, environment, stop):
        calls.append(job["name"])
        if job["name"] == "a" and calls.count("a") < 3:
            raise SceneExecutionError("model_transport", quarantine_worker=False, retry_scene=True)
        return fake_run(job, attempt, worker, environment, stop)
    state = run_pool([{"name": "a"}, {"name": "b"}], output, identity={}, workers=[{"id": "w0"}],
                     execute=execute, auto_retries=2)
    assert sorted(calls) == ["a", "a", "a", "b"]
    assert [row["status"] for row in state["jobs"]] == ["complete", "complete"]
    assert [a["status"] for a in state["jobs"][0]["attempts"]] == ["failed", "failed", "complete"]
    assert all(a.get("auto_retry") for a in state["jobs"][0]["attempts"][:2])
    exhausted = run_pool([{"name": "a"}], tmp_path / "exhausted", identity={}, workers=[{"id": "w0"}],
                         execute=lambda *args: (_ for _ in ()).throw(
                             SceneExecutionError("model_transport", quarantine_worker=False, retry_scene=True)),
                         auto_retries=1)
    assert exhausted["jobs"][0]["status"] == "failed" and len(exhausted["jobs"][0]["attempts"]) == 2
    with pytest.raises(ValueError):
        SceneExecutionError("x", quarantine_worker=True, retry_scene=True)


@pytest.mark.parametrize("change", [None, {"cleanup_valid": False}, {"environment_valid": False},
    {"tool_infrastructure_errors": ["device_error"]}, {"node_results": [{"error": "ScenarioV2RunnerError:Agent terminal error: AGENT_NO_PROGRESS"}]},
    {"node_results": [{"error": "ScenarioV2RunnerError:Agent terminal error: TRANSPORT"}, {"error": "measurement_export_failed"}]},
    {"node_results": [{}]}])
def test_service_retry_requires_only_model_service_codes_on_verified_clean_phone(tmp_path, change):
    root = tmp_path / "run"
    folder = root / "scenes/scene"
    save(root / "summary.json", {"scenes": [{"report": "scenes/scene/report.json"}]})
    report = {"node_results": [{"error": "ScenarioV2RunnerError:Agent terminal error: TRANSPORT,TIMEOUT"}, {}],
              "environment_valid": True, "user_actor_valid": True, "cleanup_valid": True,
              "interrupted": False, "tool_infrastructure_errors": []}
    if change:
        report.update(change)
    save(folder / "report.json", report)
    save(folder / "device-after.json", {"verified": True})
    assert retryable_after_service_failure(root) is (change is None)
    save(folder / "device-after.json", {"verified": False})
    assert retryable_after_service_failure(root) is False


def test_longest_expected_scene_is_dispatched_first_without_changing_queue_order(tmp_path):
    calls = []
    def execute(job, attempt, worker, environment, stop):
        calls.append(job["name"])
        return fake_run(job, attempt, worker, environment, stop)
    state = run_pool([{"name": "short"}, {"name": "long"}, {"name": "mid"}], tmp_path / "pool", identity={},
                     workers=[{"id": "w0"}], execute=execute, priority={"short": 10, "long": 90, "mid": 40})
    assert calls == ["long", "mid", "short"]
    assert [row["name"] for row in state["jobs"]] == ["short", "long", "mid"]


def test_expected_minutes_uses_history_then_timeline_length(tmp_path):
    from run_worker_pool import expected_minutes
    durations = tmp_path / "durations.json"
    durations.write_text(json.dumps({"minutes_per_timeline_node": 4, "minutes": {"known": 70}}))
    jobs = [{"name": "known", "scenario": {"timeline": [1]}}, {"name": "new", "scenario": {"timeline": [1, 2, 3]}}]
    assert expected_minutes(jobs, durations) == {"known": 70, "new": 12}
