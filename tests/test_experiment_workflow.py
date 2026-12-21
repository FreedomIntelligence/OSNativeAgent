import json
from pathlib import Path
from types import SimpleNamespace

import pytest

import run_experiment


@pytest.fixture
def plan(tmp_path):
    env = tmp_path / 'private.env'
    env.write_text('OPENAI_API_KEY=private-placeholder\nOPENAI_BASE_URL=https://model.example.invalid/v1\n'
                   'OPENAI_MODEL=glm-test\nOSNATIVEWORLD_USER_AGENT_MODEL=fixed-user\n'
                   'OSNATIVE_JUDGE_MODEL=fixed-judge\nOSA_OBSERVATION_MODE=text\n')
    env.chmod(0o600)
    return run_experiment.build_plan(tmp_path / 'experiment', env_file=env)


def completed_runner(calls):
    def run(command, **kwargs):
        calls.append(command)
        assert kwargs['env']['OPENAI_MODEL'] == 'glm-test'
        if 'prepare_worker_phones.py' in command[1]:
            return SimpleNamespace(returncode=0)
        output = Path(command[command.index('--output') + 1])
        output.mkdir(parents=True, exist_ok=True)
        marker = 'statistics.json' if 'summarize_results.py' in command[1] else 'summary.json'
        (output / marker).write_text('{"complete":true}\n')
        return SimpleNamespace(returncode=0)
    return run


def test_default_one_worker_plan_has_no_execution_or_output_side_effects(plan):
    assert plan['workers'] == 1
    assert plan['scenarios'] == 16
    assert plan['tasks'] == 88
    assert [s['name'] for s in plan['stages']] == ['devices', 'capture', 'scores', 'statistics']
    assert plan['identity']['models']['agent']['model'] == 'glm-test'
    assert plan['identity']['experiment']['deployment'] == 'ondevice'
    assert plan['identity']['judge']['model'] == 'fixed-judge'
    assert 'private-placeholder' not in json.dumps(plan)
    assert not Path(plan['output']).exists()


def test_three_workers_are_explicitly_selected_and_isolated(plan):
    three = run_experiment.build_plan(plan['output'], workers=3, env_file=plan['env_file'])
    assert three['workers'] == 3
    command = three['stages'][1]['command']
    data, _, prepared = run_experiment.load_pool(command[command.index('--config') + 1], Path(plan['output']) / 'capture')
    assert len({w['avd'] for w in prepared}) == 3
    assert len({w['config'].serial for w in prepared}) == 3
    assert len({w['config'].state_home for w in prepared}) == 3
    assert '--start-workers' in command
    with pytest.raises(ValueError, match='does not match'):
        run_experiment.build_plan(plan['output'], workers=1,
            worker_config=command[command.index('--config') + 1], env_file=plan['env_file'])


def test_any_worker_count_generates_isolated_workers(plan):
    five = run_experiment.build_plan(plan['output'], workers=5, env_file=plan['env_file'])
    assert five['workers'] == 5
    command = five['stages'][1]['command']
    config = command[command.index('--config') + 1]
    _, _, prepared = run_experiment.load_pool(config, Path(plan['output']) / 'capture')
    assert len({w['avd'] for w in prepared}) == 5
    assert len({w['config'].serial for w in prepared}) == 5
    again = run_experiment.build_plan(plan['output'], workers=5, env_file=plan['env_file'])
    assert again['identity']['pool_config_sha256'] == five['identity']['pool_config_sha256']
    with pytest.raises(ValueError, match='between 1 and'):
        run_experiment.build_plan(plan['output'], workers=65, env_file=plan['env_file'])
    assert not Path(plan['output']).exists()


def test_experiment_freezes_env_turn_and_user_request_budgets(plan):
    with Path(plan['env_file']).open('a') as stream:
        stream.write('OSNATIVE_TURN_TIMEOUT_S=3600\nOSNATIVEWORLD_USER_AGENT_TIMEOUT=600\n')
    updated = run_experiment.build_plan(plan['output'], workers=3, env_file=plan['env_file'])
    assert updated['identity']['experiment']['turn_timeout_s'] == 3600
    assert updated['identity']['models']['agent']['turn_timeout_s'] == 3600
    assert updated['identity']['models']['user']['timeout_seconds'] == 600
    assert not Path(plan['output']).exists()


def test_capture_failure_stops_before_scoring_or_statistics(plan):
    calls = []
    def fail(command, **kwargs):
        calls.append(command)
        return SimpleNamespace(returncode=0 if 'prepare_worker_phones.py' in command[1] else 1)
    assert run_experiment.execute(plan, runner=fail) == 1
    assert len(calls) == 2
    status = json.loads((Path(plan['output']) / 'status.json').read_text())
    assert status['status'] == 'incomplete'
    assert set(status['stages']) == {'devices', 'capture'}


def test_scoring_failure_keeps_capture_and_does_not_create_statistics(plan):
    calls = []
    success = completed_runner(calls)
    def run(command, **kwargs):
        if 'score_worker_pool.py' in command[1]:
            calls.append(command)
            return SimpleNamespace(returncode=2)
        return success(command, **kwargs)
    assert run_experiment.execute(plan, runner=run) == 2
    assert len(calls) == 3
    assert (Path(plan['output']) / 'capture/summary.json').exists()
    assert not (Path(plan['output']) / 'statistics').exists()


def test_resume_verifies_exports_and_reuses_capture_and_scoring_resume(plan):
    calls = []
    runner = completed_runner(calls)
    assert run_experiment.execute(plan, runner=runner) == 0
    assert len(calls) == 4
    assert run_experiment.execute(plan, resume=True, runner=runner) == 0
    assert len(calls) == 7
    assert all('--resume' in command for command in calls[-2:])
    (Path(plan['output']) / 'statistics/statistics.json').write_text('changed')
    with pytest.raises(ValueError, match='export changed'):
        run_experiment.execute(plan, resume=True, runner=runner)


def test_changed_model_is_rejected_before_any_stage_and_keys_stay_private(plan):
    assert run_experiment.execute(plan, runner=completed_runner([])) == 0
    saved = (Path(plan['output']) / 'experiment.json').read_text()
    assert 'private-placeholder' not in saved
    changed = json.loads(json.dumps(plan))
    changed['identity']['models']['agent']['model'] = 'deepseek-test'
    with pytest.raises(ValueError, match='model, parameters'):
        run_experiment.execute(changed, resume=True, runner=lambda *a, **k: pytest.fail('Must not execute'))


def test_resume_ignores_legacy_workflow_source_hash_and_preserves_registration(plan):
    runner = completed_runner([])
    assert run_experiment.execute(plan, runner=runner) == 0
    path = Path(plan['output']) / 'experiment.json'
    saved = json.loads(path.read_text())
    saved['identity']['workflow_sha256'] = 'old-workflow-source'
    path.write_text(json.dumps(saved))
    original = path.read_bytes()
    assert run_experiment.execute(plan, resume=True, runner=runner) == 0
    assert path.read_bytes() == original


def test_dry_run_prints_plan_without_invoking_runner(plan, capsys, monkeypatch):
    monkeypatch.setattr(run_experiment, 'build_plan', lambda *a, **k: plan)
    monkeypatch.setattr(run_experiment, 'execute', lambda *a, **k: pytest.fail('Dry run must not execute'))
    assert run_experiment.main(['--output', plan['output'], '--dry-run']) == 0
    result = json.loads(capsys.readouterr().out)
    assert result['model_calls'] == result['devices_started'] == 0
    assert result['output_created'] is False
    assert not Path(plan['output']).exists()


def test_sft_requires_separate_registered_tasks(plan):
    with pytest.raises(ValueError, match='independent --training-suite'):
        run_experiment.build_plan(plan['output'], purpose='sft', env_file=plan['env_file'])


def test_invalid_judge_is_rejected_before_creating_or_starting_experiment(plan):
    with Path(plan['env_file']).open('a') as f:
        f.write('OSNATIVE_JUDGE_API_FORMAT=responses\n')
    with pytest.raises(ValueError, match='Chat Completions'):
        run_experiment.build_plan(plan['output'], env_file=plan['env_file'])
    assert not Path(plan['output']).exists()


def test_resume_preserves_incomplete_offline_export_without_recapturing(plan):
    calls = []
    success = completed_runner(calls)
    def fail_export(command, **kwargs):
        if 'summarize_results.py' in command[1]:
            directory = Path(command[command.index('--output') + 1])
            directory.mkdir()
            (directory / 'partial.txt').write_text('preserve this')
            return SimpleNamespace(returncode=1)
        return success(command, **kwargs)
    assert run_experiment.execute(plan, runner=fail_export) == 1
    assert run_experiment.execute(plan, resume=True, runner=success) == 0
    output = Path(plan['output'])
    state = json.loads((output / 'status.json').read_text())
    assert (output / state['preserved_exports'][0] / 'partial.txt').read_text() == 'preserve this'
    assert all('--resume' in command for command in calls[4:6])


@pytest.mark.parametrize('workers,train_count', [(1, 1), (3, 0)])
def test_sft_workflow_uses_independent_tasks_and_reports_empty_train(plan, tmp_path, workers, train_count):
    from test_collection_infrastructure import scene_source
    from osnativeworld.training_suite import register_training
    source, _, _ = scene_source(tmp_path)
    register_training(source, tmp_path / 'registered')
    training = run_experiment.build_plan(plan['output'], purpose='sft', workers=workers,
        training_suite=tmp_path / 'registered/suite.json', env_file=plan['env_file'])
    assert training['workers'] == workers
    assert training['tasks'] == training['scenarios'] == 1
    assert training['identity']['judge'] is None
    assert training['identity']['experiment']['scoring'] == 'program-only'
    assert [s['name'] for s in training['stages']] == ['devices', 'capture', 'material', 'dataset']
    def run(command, **kwargs):
        if 'prepare_worker_phones.py' in command[1]:
            return SimpleNamespace(returncode=0)
        directory = Path(command[command.index('--output') + 1])
        directory.mkdir()
        name = directory.name
        marker = {'capture': 'summary.json', 'material': 'collection.json', 'dataset': 'manifest.json'}[name]
        (directory / marker).write_text(json.dumps({'splits': {'train': train_count}}))
        return SimpleNamespace(returncode=0)
    assert run_experiment.execute(training, runner=run) == (0 if train_count else 2)
    status = json.loads((Path(training['output']) / 'status.json').read_text())
    assert status['status'] == ('complete' if train_count else 'no_training_examples')
