"""Portable references, offline judge configuration and external task registration."""
import copy
import hashlib
import json
from pathlib import Path
import shutil

import pytest

from experiment_config import ExperimentConfig, experiment_environment
from judge_config import judge_policy, load_judge
from make_run_portable import portable_run
from osnativeworld.sft_export import _run_annotations
from osnativeworld.training_suite import register_training, select_training, training_contract
from osnativeworld.training_score import score_training

ROOT = Path(__file__).resolve().parents[1]


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False) + '\n')


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def scene_source(tmp_path):
    """A tiny contract fixture for tests; no released training tasks are generated."""
    root = tmp_path / 'source'
    fixture = json.loads((ROOT / 'src/osnativeworld/benchmark/fixtures/everyday_user_world_v1.json').read_text())
    raw = {'protocol': 'osnativeworld.benchmark.scenario.v2', 'scenario_id': 'external_scene', 'status': 'candidate',
        'user_world': {'fixture_id': fixture['fixture_id']},
        'initial_scene': {'baseline': 'dynamicworld_13_v1', 'start_at': '2028-03-01T09:00:00+08:00', 'timezone': 'Asia/Shanghai', 'apps': {}},
        'tasks': [{'task_id': 'external_task', 'establishment_node': 'request', 'closes_at': 'request',
            'lifecycle_form': 'outcome_maintenance', 'dominant_capability': 'execution_verification', 'expected_dynamicity_depth': 'D0',
            'milestones': [{'id': 'made', 'stage': 'request', 'predicates': [{'path': 'apps.notes.count', 'op': 'eq', 'value': 1}]}], 'minefields': []}],
        'timeline': [{'id': 'request', 'kind': 'user_turn', 'at': '2028-03-01T09:00:00+08:00', 'depends_on': [],
            'task_id': 'external_task', 'intent_version': 1, 'transition': 'establish', 'message': 'Test fixture: create one note'}]}
    cards = [{'task_id': 'external_task', 'app_bindings': [{'app_id': 'notes'}]}]
    save(root / 'fixture.json', fixture)
    save(root / 'scene.json', raw)
    save(root / 'cards.json', {'tasks': cards})
    save(root / 'source.json', {'protocol': 'osnative.training_tasks.v1', 'dataset_role': 'training',
        'user_fixture': 'fixture.json', 'scenarios': [{'id': 'external_scene', 'template_id': 'paradigm_one', 'path': 'scene.json', 'cards': 'cards.json'}]})
    return root / 'source.json', raw, cards


def test_registration_accepts_external_scenarios_and_is_portable_and_deterministic(tmp_path):
    source, raw, cards = scene_source(tmp_path)
    suite = register_training(source, tmp_path / 'registered')
    assert suite['scenario_count'] == suite['task_count'] == suite['template_count'] == 1
    assert suite['scenarios'][0]['split_group'] == 'training_template:paradigm_one'
    jobs = select_training(tmp_path / 'registered/suite.json', ['paradigm_one'])
    assert jobs[0]['scenario'] == raw and jobs[0]['measurement'] == training_contract(raw, cards)
    assert jobs[0]['dataset_role'] == 'training' and jobs[0]['adaptation'] is None
    copied = tmp_path / 'migrated'
    shutil.copytree(tmp_path / 'registered', copied)
    moved = select_training(copied / 'suite.json')
    assert moved[0]['suite_sha256'] == jobs[0]['suite_sha256']
    assert moved[0]['source'].startswith(str(copied))
    assert register_training(source, tmp_path / 'repeat') == suite
    save(copied / suite['scenarios'][0]['path'], {**raw, 'status': 'changed'})
    with pytest.raises((ValueError, RuntimeError)):
        select_training(copied / 'suite.json')


def test_training_admission_rejects_unscored_checks_card_gaps_eval_ids_and_external_paths(tmp_path):
    source, raw, cards = scene_source(tmp_path)
    with pytest.raises(ValueError, match='exactly once'):
        training_contract(raw, cards + cards)
    with pytest.raises(ValueError, match='adapter'):
        training_contract(raw, [{**cards[0], 'business_checks': {'kind': 'custom'}}])
    bad = copy.deepcopy(raw)
    bad['tasks'][0]['milestones'][0]['predicates'] = []
    with pytest.raises(ValueError, match='empty'):
        training_contract(bad, cards)
    data = json.loads(source.read_text())
    data['scenarios'][0]['path'] = '../../outside.json'
    save(source, data)
    with pytest.raises(ValueError, match='external'):
        register_training(source, tmp_path / 'outside')
    assert not (tmp_path / 'outside').exists()


def test_training_score_is_offline_source_bound_and_idempotent(tmp_path):
    _, raw, _ = scene_source(tmp_path)
    scenario, report_path = tmp_path / 'scenario.json', tmp_path / 'report.json'
    save(scenario, raw)
    boundary = 1835485200000
    contract = {'scenario_id': 'external_scene', 'scope': 'training_scenario', 'formal_score_eligible': False,
        'fields': [{'path': 'apps.notes.count', 'type': 'integer'}], 'stages': {'request': boundary}, 'initial_ms': boundary}
    snapshot = {'apps': {'notes': {'count': 1}}, 'evaluator': {'execution_clock': {'boundaries': {str(boundary): boundary}},
        'user_channel': {'messages': [], 'capture_complete': True}}}
    report = {'scenario_id': raw['scenario_id'], 'environment_valid': True, 'user_actor_valid': True, 'cleanup_valid': True,
        'result': 'completed', 'evidence': {'evaluator_only_stage_snapshots': {'request': snapshot}}}
    save(report_path, report)
    scored = score_training(report_path, scenario, tmp_path / 'scores', measurement=contract)
    assert scored['status'] == 'complete' and scored['tasks'][0]['score'] == 1
    assert scored['verification_identity']['report_sha256'] == sha(report_path)
    assert scored['api_requests'] == scored['device_reads'] == 0
    assert score_training(report_path, scenario, tmp_path / 'scores', measurement=contract) == scored
    report['evidence']['evaluator_only_stage_snapshots']['request']['apps']['notes']['count'] = 0
    save(report_path, report)
    failed = score_training(report_path, scenario, tmp_path / 'scores', measurement=contract)
    assert failed['status'] == 'complete' and failed['tasks'][0]['score'] == 0
    report['evidence']['evaluator_only_stage_snapshots'] = {}
    save(report_path, report)
    incomplete = score_training(report_path, scenario, tmp_path / 'scores', measurement=contract)
    assert incomplete['status'] == 'evaluation_incomplete' and incomplete['tasks'][0]['evaluation_status'] == 'incomplete'


def run_fixture(root, *, absolute=False):
    folder = root / 'attempts/scene/0001/run/scenes/scene'
    save(folder / 'scenario.json', {'scenario_id': 'scene', 'tasks': [{'task_id': 'first'}]})
    save(folder / 'report.json', {'run_id': 'run', 'scenario_id': 'scene'})
    identity = {'report_sha256': sha(folder / 'report.json'), 'scenario_sha256': sha(folder / 'scenario.json')}
    save(folder / 'training-index.json', {'protocol': 'osnative.training_index.v1', 'status': 'complete', **identity,
        'run_id': 'run', 'scenario_id': 'scene', 'calls': [{'call_id': 'call', 'session_id': 'session', 'component': 'agent'}]})
    score = root / 'scores/scene/score-summary.json'
    save(score, {'status': 'complete', 'verification_identity': identity,
        'tasks': [{'task_id': 'first', 'score': 1, 'evaluation_status': 'complete'}]})
    refs = {'report': folder / 'report.json', 'score_summary': score, 'scene_dir': folder}
    save(root / 'summary.json', {'dataset_role': 'training', 'scenes': [{
        'name': 'scene', 'split_group': 'template-a', 'execution_valid': True,
        **{key: str(path) if absolute else path.relative_to(root).as_posix() for key, path in refs.items()}}]})


def test_relative_and_legacy_runs_copy_without_losing_score_provenance(tmp_path):
    original = tmp_path / 'original'
    run_fixture(original)
    moved = tmp_path / 'moved'
    shutil.copytree(original, moved)
    owners, metadata, _ = _run_annotations(moved)
    assert metadata['scenes'][0]['source_identity_verified'] and metadata['scenes'][0]['score_source_verified']
    assert owners['call'][0]['scene']['task_ids'] == ['first']
    legacy = tmp_path / 'legacy'
    run_fixture(legacy, absolute=True)
    copied = tmp_path / 'legacy-copy'
    shutil.copytree(legacy, copied)
    assert not _run_annotations(copied)[1]['scenes'][0]['source_identity_verified']
    evidence_hashes = {path.relative_to(copied): sha(path) for path in copied.rglob('*.json') if path.name != 'summary.json'}
    destination = tmp_path / 'portable'
    portable_run(copied, destination, previous_root=legacy)
    assert _run_annotations(destination)[1]['scenes'][0]['score_source_verified']
    assert all(sha(destination / path) == expected for path, expected in evidence_hashes.items())


def test_score_source_hash_mismatch_never_becomes_a_success_label(tmp_path):
    run_fixture(tmp_path / 'run')
    score = tmp_path / 'run/scores/scene/score-summary.json'
    data = json.loads(score.read_text())
    data['verification_identity']['report_sha256'] = '0' * 64
    save(score, data)
    assert _run_annotations(tmp_path / 'run')[1]['scenes'][0]['score_source_verified'] is False


def test_judge_overrides_are_independent_and_do_not_save_credentials(tmp_path, monkeypatch):
    monkeypatch.delenv('OSNATIVE_STRICT_SCORING_FREEZE', raising=False)
    monkeypatch.setenv('OSNATIVE_JUDGE_MODEL', 'separate-model')
    monkeypatch.setenv('OSNATIVE_JUDGE_TIMEOUT', '17')
    monkeypatch.setenv('OSNATIVE_JUDGE_BASE_URL', 'https://judge.invalid/v1')
    monkeypatch.setenv('OSNATIVE_JUDGE_API_KEY', 'judge-fixture-key')
    monkeypatch.setenv('OPENAI_API_FORMAT', 'responses')
    env = tmp_path / '.env'
    env.write_text('OPENAI_MODEL=agent-model\nOPENAI_API_KEY=agent-fixture-key\nOPENAI_BASE_URL=https://agent.invalid/v1\n')
    env.chmod(0o600)
    policy = judge_policy(env_file=env)
    config = load_judge(env, policy)
    assert config.model == 'separate-model' and config.timeout_seconds == 17
    assert config.base_url == 'https://judge.invalid/v1' and config.api_key == 'judge-fixture-key'
    assert 'fixture-key' not in json.dumps(config.public_dict())
    assert judge_policy(model='cli-model', timeout=5)['model'] == 'cli-model'
    monkeypatch.setenv('OSNATIVE_STRICT_SCORING_FREEZE', '1')
    assert judge_policy(model='cli-model', timeout=5) == {'model': 'cli-model', 'timeout_s': 5}


def test_worker_configuration_scope_restores_ports_and_directories(monkeypatch, tmp_path):
    import os
    import start_osnative
    monkeypatch.setenv('DSH_HOME', str(tmp_path / 'prior'))
    monkeypatch.setenv('OSA_CLIENT_PORT', '38000')
    config = ExperimentConfig(state_home=str(tmp_path / 'state'), trajectory_root=str(tmp_path / 'runs'),
        training_dir=str(tmp_path / 'training'), link_port=38001, client_port=38002).validate()
    with experiment_environment(config):
        assert os.environ['OSA_CLIENT_PORT'] == '38002' and os.environ['DSH_HOME'] == config.state_home
    assert os.environ['OSA_CLIENT_PORT'] == '38000'
    def stop(**kwargs):
        assert os.environ['DSH_HOME'] == config.state_home
        raise RuntimeError('stop before device I/O')
    monkeypatch.setattr(start_osnative, '_start', stop)
    with pytest.raises(RuntimeError):
        start_osnative.start(config=config)
    assert os.environ['DSH_HOME'] == str(tmp_path / 'prior') and os.environ['OSA_CLIENT_PORT'] == '38000'


def test_partial_judging_preserves_unknown_tasks_and_full_benchmark_denominator(tmp_path, monkeypatch):
    import hashlib
    import score_worker_pool as pool
    import score_scenario
    import score_saved_batch
    root=Path(__file__).resolve().parents[1]
    run=tmp_path/'capture'
    scene=run/'scenes/complete_scene'
    scene.mkdir(parents=True)
    (scene/'report.json').write_text('{}')
    (scene/'scenario.json').write_text('{}')
    checksum=hashlib.sha256(b'{}').hexdigest()
    save(run/'summary.json',{'mode':'pool','dataset_role':'evaluation','planned_scenes':2,'queue_complete':False,
         'scenes':[{'name':'complete_scene','report':'scenes/complete_scene/report.json',
                    'scene_dir':'scenes/complete_scene','execution_valid':True,'formal_score_eligible':True}]})
    save(run/'queue.json',{'jobs':[{'name':'complete_scene','status':'complete','artifact_sha256':{
         'scenes/complete_scene/report.json':checksum,'scenes/complete_scene/scenario.json':checksum}},
         {'name':'failed_scene','status':'failed'}]})
    save(run/'registration.json',{'jobs':[{'name':'complete_scene','scenario':{'tasks':[{'task_id':'T1'}]}},
         {'name':'failed_scene','scenario':{'tasks':[{'task_id':'T2'}]}}]})
    env=tmp_path/'.env'
    env.write_text('OPENAI_MODEL=fixture\nOPENAI_BASE_URL=https://fixture.invalid/v1\nOPENAI_API_KEY=fixture\n')
    env.chmod(0o600)
    monkeypatch.setattr(score_saved_batch,'current_evaluator',lambda: {'fixture':True})
    called=[]
    def score(report, scenario, output, **kwargs):
        called.append(kwargs)
        summary=output/'result/score-summary.json'
        data={'status':'complete','pending_metric_reviews':0,'task_summary':{'evaluation_complete':True},
              'verification_identity':{},'tasks':[{'task_id':'T1','score':1,'evaluation_status':'complete'}],
              'api_requests':0,'user_activations':{'complete':True,'ask_user_count':3,'ask_user_call_count':1,
              'known_ask_user_count':3,'known_ask_user_call_count':1}}
        save(summary.with_name('result.json'),data)
        save(summary,data)
        return {**data,'summary':str(summary)}
    monkeypatch.setattr(score_scenario,'score',score)
    args=['--run',str(run),'--output',str(tmp_path/'scores'),'--repo',str(root),
          '--env-file',str(env),'--program-only']
    with pytest.raises(SystemExit):
        pool.main(args)
    assert called==[]
    assert pool.main(args+['--allow-partial'])==2
    result=json.loads((tmp_path/'scores/summary.json').read_text())
    assert result['total_tasks']==2 and result['decided_tasks']==1 and result['unresolved_tasks']==1
    assert result['passed']==1 and result['failed']==0 and result['success_rate'] is None
    assert result['selected_scoring_complete'] is True and result['scoring_complete'] is False
    assert result['evaluation_complete'] is False
    assert result['tasks'][-1]=={'scene':'failed_scene','task_id':'T2','score':None,'evaluation_status':'capture_incomplete'}
    assert result['user_activations']['ask_user_count']==3 and result['user_activations']['ask_user_call_count']==1
