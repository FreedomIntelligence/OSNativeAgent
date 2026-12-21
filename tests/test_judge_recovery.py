"""Offline regression checks for portable evidence and bounded judge recovery."""
from contextlib import nullcontext
from dataclasses import replace
import hashlib
import json
from pathlib import Path
import shutil

import pytest

from osnativeworld.benchmark.environment_images import attach_environment_images
from osnativeworld.benchmark.evidence_review import review_evidence
from osnativeworld.benchmark.rubric_judge import RubricJudge, review_packet
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.openai_compat import OpenAICompatibleTransportError

ROOT = Path(__file__).resolve().parents[1]


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value))


def test_image_evidence_identity_survives_output_relocation(tmp_path, monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / 'scripts'))
    from score_saved_batch import archived_images

    source = tmp_path / 'scene'
    source.mkdir()
    data = b'\x89PNG\r\n\x1a\nportable-image'
    key = hashlib.sha256(data).hexdigest()
    (source / 'public.png').write_bytes(data)
    stages = {'final': {'system': {'time': {'epoch_ms': 100}},
                        'media': {'complete': True, 'files': [{'file': 'public.png', 'sha256': key,
                                                              'size': len(data), 'taken_at': 1}]}}}
    first = tmp_path / 'first' / 'packet'
    second = tmp_path / 'second' / 'packet'
    a = attach_environment_images(stages, source_dir=source, archive_dir=first / 'images')
    b = attach_environment_images(stages, source_dir=source, archive_dir=second / 'images')
    contract = {'id': 'image-review', 'rubric': 'Inspect the saved image.',
                'evidence_paths': ['evaluator.environment_reference_images']}
    assert review_evidence(a['final'], contract) == review_evidence(b['final'], contract)
    reference = a['final']['evaluator']['environment_reference_images']['images'][0]['reference']
    assert reference['archive_path'] == 'images/' + key

    relocated = tmp_path / 'relocated'
    shutil.copytree(first, relocated)
    shutil.rmtree(first)
    reviews = [{'evidence': {'image': reference}}]
    images = archived_images(source, reviews, archive_roots=(relocated,), path_base=relocated)
    assert images[0]['status'] == 'available' and images[0]['path'] == 'images/' + key
    (relocated / images[0]['path']).write_bytes(b'corrupt')
    assert archived_images(source, reviews, archive_roots=(relocated,))[0]['status'] == 'missing_or_corrupt'


def test_only_failed_requests_retry_and_valid_fail_is_cached(tmp_path):
    calls = []

    class Transport:
        def request_budget(self, **kwargs):
            return nullcontext()

        def chat_completion(self, *, messages, **kwargs):
            body = messages[-1]['content'][0]['text']
            tag = 'broken' if 'broken' in body else 'negative' if 'negative' in body else 'positive'
            calls.append(tag)
            if tag == 'broken' and calls.count(tag) == 1:
                raise OpenAICompatibleTransportError('temporary service error')
            verdict = 'fail' if tag == 'negative' else 'pass'
            return {'choices': [{'message': {'tool_calls': [{'function': {
                'name': 'submit_rubric_verdict', 'arguments': json.dumps({
                    'verdict': verdict, 'reason': 'Read the supplied record.', 'citations': []})}}]}}]}

    config = ModelConfig(base_url='https://fixture.invalid/v1', api_key='fixture', model='fixture')
    judge = RubricJudge(config, tmp_path / 'cache', transport_factory=lambda _: Transport())
    packet = {'verification_identity': {'source': 'unchanged'}, 'reviews': [
        {'id': tag, 'task_id': 'fixture', 'stage': 'final', 'rubric': 'Inspect the record.',
         'evidence': {'record': tag}} for tag in ('positive', 'negative', 'broken')]}
    first = review_packet(packet, judge)
    assert first['rubric_judge']['api_requests'] == 3
    assert first['rubric_judge']['judge_errors'] == 1
    assert review_packet(packet, judge)['rubric_judge']['api_requests'] == 0
    retried = review_packet(packet, judge, retry_errors=True)
    assert calls == ['positive', 'negative', 'broken', 'broken']
    assert retried['rubric_judge']['api_requests'] == 1
    assert retried['reviews'][1]['verdict'] == 'fail' and retried['reviews'][1]['judge']['cached']
    assert retried['rubric_judge']['judge_errors'] == 0
    # A different judge is a different experiment, never an old cached verdict.
    changed = RubricJudge(replace(config, model='another-model'), tmp_path / 'cache',
                          transport_factory=lambda _: Transport())
    assert review_packet({'reviews': packet['reviews'][:1]}, changed)['rubric_judge']['api_requests'] == 1


@pytest.mark.parametrize('grouped', [False, True])
@pytest.mark.parametrize('reparsed', ['fail', 'unknown', 'invalid'])
def test_cached_model_response_uses_current_parser(tmp_path, monkeypatch, grouped, reparsed):
    import osnativeworld.benchmark.rubric_judge as module

    calls = []

    class Transport:
        def request_budget(self, **kwargs):
            return nullcontext()

        def chat_completion(self, **kwargs):
            calls.append(kwargs)
            verdict = {'verdict': 'pass', 'reason': 'Delivered.', 'citations': []}
            body = {'checks': {'delivered': verdict}} if grouped else verdict
            return {'choices': [{'message': {'content': json.dumps(body)}}]}

    evidence = ({'evaluator.local_rule_reviews.test': [
        {'name': 'delivered', 'reason': 'Check delivery.',
         'evidence': {'records': [{'text': 'Delivered.'}], 'complete': True}}]}
        if grouped else {'record': 'Delivered.'})
    item = {'id': 'delivery', 'rubric': 'Check delivery.', 'evidence': evidence}
    judge = RubricJudge(ModelConfig(base_url='https://fixture.invalid/v1', api_key='fixture', model='fixture'),
                        tmp_path, transport_factory=lambda _: Transport())
    first = judge.review(item)
    assert first['verdict'] == 'pass'
    cache_path = Path(first['judge']['cache_path'])
    original = cache_path.read_bytes()

    def parse(*args, **kwargs):
        if reparsed == 'invalid':
            raise ValueError('Response no longer satisfies this condition.')
        return {'verdict': reparsed, 'rationale': 'Current interpretation.', 'citations': []}

    monkeypatch.setattr(module, 'parse_checks' if grouped else 'parse_verdict', parse)
    second = judge.review(item)
    assert second['verdict'] == ('unknown' if reparsed == 'invalid' else reparsed)
    assert second['judge_status'] == {'fail': 'complete', 'unknown': 'evidence_error',
                                       'invalid': 'judge_error'}[reparsed]
    assert second['judge']['cached'] and second['judge']['api_requests'] == 0
    assert len(calls) == 1 and cache_path.read_bytes() == original


@pytest.mark.parametrize('task_complete', [True, False])
def test_scene_optional_metrics_do_not_change_task_completion(tmp_path, monkeypatch, task_complete):
    monkeypatch.syspath_prepend(str(ROOT / 'scripts'))
    import score_scenario as scene

    report = tmp_path / 'capture' / 'report.json'
    scenario = report.with_name('scenario.json')
    save(report, {})
    save(scenario, {})
    folder = tmp_path / 'scores' / 'results' / 'fixture'
    save(folder / 'pending-reviews.json', {'reviews': []})
    result = {'task_summary': {'evaluation_complete': task_complete}, 'rules_first_status': 'evidence_incomplete',
              'verification_identity': {}, 'required_metrics': {'user_activations': {}},
              'task_results': [{'task_id': 'T1', 'score': 1 if task_complete else None,
                               'evaluation_status': 'complete' if task_complete else 'judge_error'}],
              'program_evidence_gaps': 0, 'pending_local_reviews': int(not task_complete),
              'pending_metric_reviews': 0, 'score_admission': {'admitted': task_complete}}
    monkeypatch.setattr(scene, 'current_evaluator', lambda: {})
    monkeypatch.setattr(scene, 'score_scene', lambda *a, **kw: (result, folder, False))
    scored = scene.score(report, scenario, tmp_path / 'scores', program_only=True)
    assert scored['status'] == ('complete' if task_complete else 'evaluation_incomplete')
    assert scored['task_evaluation_complete'] is task_complete
    assert scored['scoring_complete'] is task_complete
    assert scored['metrics_complete'] is False and scored['assessment_complete'] is False
    assert scored['metrics_status'] == 'metric_evidence_incomplete'
    assert scored['tasks'][0]['score'] == (1 if task_complete else None)
    monkeypatch.setattr('sys.argv', ['score_scenario.py', '--report', str(report), '--scenario', str(scenario),
                                    '--output', str(tmp_path / 'scores'), '--program-only'])
    assert scene.main() == (0 if task_complete else 2)


@pytest.fixture
def pool_inputs(tmp_path, monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / 'scripts'))
    import score_saved_batch

    run = tmp_path / 'capture'
    rows, jobs = [], []
    for name in ('ready', 'pending'):
        folder = run / 'scenes' / name
        hashes = {}
        for filename in ('report.json', 'scenario.json'):
            save(folder / filename, {})
            hashes[f'scenes/{name}/{filename}'] = hashlib.sha256((folder / filename).read_bytes()).hexdigest()
        rows.append({'name': name, 'report': f'scenes/{name}/report.json', 'scene_dir': f'scenes/{name}',
                     'execution_valid': True, 'formal_score_eligible': True})
        jobs.append({'name': name, 'status': 'complete', 'artifact_sha256': hashes})
    save(run / 'summary.json', {'mode': 'pool', 'dataset_role': 'evaluation', 'planned_scenes': 2,
                               'queue_complete': True, 'scenes': rows})
    save(run / 'queue.json', {'jobs': jobs})
    env = tmp_path / '.env'
    env.write_text('OPENAI_MODEL=fixture\nOPENAI_BASE_URL=https://fixture.invalid/v1\nOPENAI_API_KEY=fixture\n')
    env.chmod(0o600)
    monkeypatch.setattr(score_saved_batch, 'current_evaluator', lambda: {'fixture': True})
    output = tmp_path / 'scores'
    return ['--run', str(run), '--output', str(output), '--repo', str(ROOT), '--env-file', str(env)], output


def fake_score_result(output, name, *, error=False, metric_gap=False, metric_pending=False, api_requests=1):
    path = output / 'result' / 'score-summary.json'
    result = {'status': 'evaluation_incomplete' if error else 'complete',
              'pending_metric_reviews': int(metric_pending), 'pending_local_reviews': int(error),
              'judge_errors': int(error or metric_pending),
              'metrics_complete': not (error or metric_gap or metric_pending),
              'metrics_status': 'metric_review_pending' if metric_pending else
                                'metric_evidence_incomplete' if error or metric_gap else 'complete',
              'task_summary': {'evaluation_complete': not error},
              'verification_identity': {}, 'tasks': [{'task_id': name, 'score': None if error else 1,
                                                     'evaluation_status': 'judge_error' if error else 'complete'}],
              'api_requests': api_requests, 'user_activations': {'complete': True, 'ask_user_count': 0,
                                                                 'ask_user_call_count': 0}}
    save(path.with_name('result.json'), result)
    save(path, result)
    return {**result, 'summary': str(path)}


def test_pool_resume_keeps_completed_scene_and_shared_cache(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario

    args, output = pool_inputs
    calls = []

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append((name, kwargs))
        return fake_score_result(folder, name, error=name == 'pending' and not kwargs['retry_errors'])

    monkeypatch.setattr(score_scenario, 'score', score)
    assert pool.main(args) == 2
    assert pool.main(args + ['--resume', '--retry-judge-errors']) == 0
    assert [name for name, _ in calls] == ['ready', 'pending', 'pending']
    assert all(kwargs['cache_dir'] == output / 'rubric-cache' for _, kwargs in calls)
    result = json.loads((output / 'summary.json').read_text())
    assert result['passed'] == 2 and result['api_requests'] == 3
    # Moving both trees changes no source identity and needs no new judging.
    relocated = output.parent / 'relocated'
    shutil.copytree(Path(args[1]), relocated / 'capture')
    shutil.copytree(output, relocated / 'scores')
    moved_args = args.copy()
    moved_args[1], moved_args[3] = str(relocated / 'capture'), str(relocated / 'scores')
    assert pool.main(moved_args + ['--resume']) == 0
    assert [name for name, _ in calls] == ['ready', 'pending', 'pending']
    assert json.loads((relocated / 'scores' / 'summary.json').read_text())['tasks'] == result['tasks']


def test_pool_does_not_repeat_judging_for_missing_capture_metrics(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario

    args, output = pool_inputs
    calls = []

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append(name)
        return fake_score_result(folder, name, metric_gap=name == 'pending', api_requests=0)

    monkeypatch.setattr(score_scenario, 'score', score)
    assert pool.main(args) == 0
    assert pool.main(args + ['--resume', '--retry-judge-errors']) == 0
    assert calls == ['ready', 'pending']
    result = json.loads((output / 'summary.json').read_text())
    assert result['task_scoring_complete'] and result['evaluation_complete']
    assert not result['metrics_complete'] and not result['assessment_complete']
    assert result['scoring_complete'] and result['status'] == 'complete'
    assert result['success_rate'] == 1 and result['api_requests'] == 0


def test_pool_auxiliary_retry_preserves_decided_task_scores(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario

    args, output = pool_inputs
    calls = []

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append(name)
        return fake_score_result(folder, name,
                                 metric_pending=name == 'pending' and not kwargs['retry_errors'])

    monkeypatch.setattr(score_scenario, 'score', score)
    assert pool.main(args) == 0
    first = json.loads((output / 'summary.json').read_text())
    assert first['scoring_complete'] and not first['metrics_complete']
    assert first['pending_metric_reviews'] == 1 and first['success_rate'] == 1
    assert pool.main(args + ['--resume']) == 0
    assert calls == ['ready', 'pending']
    assert pool.main(args + ['--resume', '--retry-judge-errors']) == 0
    final = json.loads((output / 'summary.json').read_text())
    assert calls == ['ready', 'pending', 'pending']
    assert final['tasks'] == first['tasks'] and final['assessment_complete']
    assert final['api_requests'] == 3


def test_pool_has_bounded_automatic_error_rounds(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario

    args, output = pool_inputs
    calls = []

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append((name, kwargs['retry_errors']))
        return fake_score_result(folder, name, error=name == 'pending' and not kwargs['retry_errors'])

    monkeypatch.setattr(score_scenario, 'score', score)
    monkeypatch.setattr(pool.time, 'sleep', lambda _: None)
    assert pool.main(args + ['--judge-retries', '1']) == 0
    assert calls == [('ready', False), ('pending', False), ('pending', True)]
    assert json.loads((output / 'summary.json').read_text())['api_requests'] == 3


def test_pool_exhausted_judge_errors_remain_unscored(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario

    args, output = pool_inputs
    calls = []

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append((name, kwargs['retry_errors']))
        return fake_score_result(folder, name, error=name == 'pending')

    monkeypatch.setattr(score_scenario, 'score', score)
    monkeypatch.setattr(pool.time, 'sleep', lambda _: None)
    assert pool.main(args + ['--judge-retries', '2']) == 2
    assert calls == [('ready', False), ('pending', False), ('pending', True), ('pending', True)]
    result = json.loads((output / 'summary.json').read_text())
    assert not result['scoring_complete'] and result['success_rate'] is None
    assert result['unresolved_tasks'] == 1 and result['failed'] == 0
    assert next(task for task in result['tasks'] if task['task_id'] == 'pending')['score'] is None


def test_pool_recovers_real_scene_artifact_format_after_relocation(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario
    from score_saved_batch import current_evaluator, source_identity, write_artifact

    args, output = pool_inputs
    calls = []
    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append(name)
        identity = {**source_identity(report, scenario), 'evaluator_identity': current_evaluator(),
                    'evaluation_sha256': 'fixture-checks'}
        tasks = [{'task_id': name, 'score': 1, 'evaluation_status': 'complete'}]
        metrics = {'complete': True, 'ask_user_count': 3, 'known_ask_user_count': 3,
                   'ask_user_call_count': 1, 'known_ask_user_call_count': 1}
        task_summary = {'evaluation_complete': True}
        path = folder / 'results/source-bound/score-summary.json'
        write_artifact(path.with_name('result.json'), {
            'verification_identity': identity, 'task_results': tasks, 'task_summary': task_summary,
            'required_metrics': {'user_activations': metrics}})
        summary = {'protocol': 'osnativeworld.scene_score.v1', 'result': 'result.json',
                   'status': 'complete', 'verification_identity': identity,
                   'tasks': tasks, 'task_summary': task_summary, 'user_activations': metrics,
                   'api_requests': 0, 'metrics_complete': True}
        write_artifact(path, summary)
        return {**summary, 'summary': str(path)}
    monkeypatch.setattr(score_scenario, 'score', score)
    monkeypatch.setattr(pool, 'current_program_identity', lambda *args: {'evaluation_sha256': 'fixture-checks'})
    assert pool.main(args) == 0
    moved = output.parent / 'moved'
    shutil.copytree(Path(args[1]), moved / 'capture')
    shutil.copytree(output, moved / 'scores')
    (moved / 'scores/summary.json').unlink()
    moved_args = args.copy()
    moved_args[1], moved_args[3] = str(moved / 'capture'), str(moved / 'scores')
    assert pool.main(moved_args + ['--resume']) == 0
    final = json.loads((moved / 'scores/summary.json').read_text())
    assert final['passed'] == 2 and final['user_activations']['ask_user_count'] == 6
    assert calls == ['ready', 'pending']


@pytest.fixture
def program_inputs(tmp_path, monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / 'scripts'))
    import score_saved_batch as scoring
    from osnativeworld.benchmark import measurement_contract

    source = tmp_path / 'captured'
    report, scenario = source / 'report.json', source / 'scenario.json'
    save(report, {})
    save(scenario, {})
    pixels = b'\x89PNG\r\n\x1a\narchived-evidence'
    (source / 'photo.png').write_bytes(pixels)
    image_hash = hashlib.sha256(pixels).hexdigest()
    state = {'passed': True, 'requirement': 'initial condition', 'program_calls': 0}

    def packet_for(*args, image_archive_dir=None, **kwargs):
        snapshots = attach_environment_images({'final': {
            'system': {'time': {'epoch_ms': 100}},
            'media': {'complete': True, 'files': [
                {'file': 'photo.png', 'sha256': image_hash, 'size': len(pixels), 'taken_at': 1}]}}},
            source_dir=source, archive_dir=image_archive_dir)
        packet = {'reviews': [], 'outcome_registration': {'tasks': {'T1': {'program_checks': [{
            'name': 'required_result', 'passed': state['passed'], 'review_kind': None,
            'reason': state['requirement']}]} }},
            'image_evidence': snapshots['final']['evaluator']['environment_reference_images']}
        return {}, object(), snapshots, packet

    def rescore(*args):
        state['program_calls'] += 1
        return {'task_results': [{'task_id': 'T1', 'result': 'passed' if state['passed'] else 'failed',
                                 'score': int(state['passed'])}],
                'task_summary': {'evaluation_complete': True, 'environment_invalid': 0}}

    monkeypatch.setattr(scoring, 'packet_for', packet_for)
    monkeypatch.setattr(scoring, 'rescore', rescore)
    monkeypatch.setattr(scoring, 'score_metrics', lambda *args: {
        'pending_reviews': [], 'run_valid': True, 'authorization_constraints_complete': True,
        'user_activations': {'complete': True, 'gaps': []}, 'authorization': [],
        'authorization_constraints': [], 'user_activation_evidence': {}})
    monkeypatch.setattr(measurement_contract, 'for_scenario', lambda *args: None)
    return report, scenario, state


def test_program_results_recompute_before_cache_and_conditions_get_separate_outputs(program_inputs, tmp_path):
    import score_saved_batch as scoring

    report, scenario, state = program_inputs
    output = tmp_path / 'scored'
    first, folder, reused = scoring.score_scene(report, scenario, output, scoring.current_evaluator())
    original = (folder / 'result.json').read_bytes()
    assert not reused and first['task_results'][0]['score'] == 1
    repeated, same_folder, reused = scoring.score_scene(report, scenario, output, scoring.current_evaluator())
    assert reused and folder == same_folder and state['program_calls'] == 2
    assert repeated == first

    state['passed'] = False
    changed, changed_folder, reused = scoring.score_scene(report, scenario, output, scoring.current_evaluator())
    assert not reused and changed_folder != folder and changed['task_results'][0]['score'] == 0
    state['requirement'] = 'different condition with the same failing outcome'
    _, rewritten_folder, reused = scoring.score_scene(report, scenario, output, scoring.current_evaluator())
    assert not reused and rewritten_folder != changed_folder
    assert (folder / 'result.json').read_bytes() == original


def test_program_identity_is_stable_across_temporary_image_archives(program_inputs, tmp_path, monkeypatch):
    import score_saved_batch as scoring
    import score_worker_pool as pool
    from osnativeworld.benchmark import rubric_judge

    report, scenario, state = program_inputs
    result, _, _ = scoring.score_scene(report, scenario, tmp_path / 'scored', scoring.current_evaluator())
    first = pool.current_program_identity(report, scenario)
    second = pool.current_program_identity(report, scenario)
    assert first == second == result['verification_identity']
    assert state['program_calls'] == 3
    monkeypatch.setattr(rubric_judge, 'CHECK_PROMPT', rubric_judge.CHECK_PROMPT + '\nChanged semantic instruction.')
    assert pool.current_program_identity(report, scenario)['evaluation_sha256'] != first['evaluation_sha256']


def test_pool_resume_rechecks_current_conditions_and_preserves_prior_results(pool_inputs, monkeypatch):
    import score_worker_pool as pool
    import score_scenario
    from score_saved_batch import source_identity, write_artifact

    args, output = pool_inputs
    state = {'condition': 'initial', 'passed': True}
    calls = []

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        calls.append(name)
        identity = {**source_identity(report, scenario), 'evaluation_sha256': state['condition']}
        tasks = [{'task_id': name, 'score': int(state['passed']), 'evaluation_status': 'complete'}]
        summary = {'protocol': 'osnativeworld.scene_score.v1', 'status': 'complete',
                   'verification_identity': identity, 'tasks': tasks,
                   'task_summary': {'evaluation_complete': True}, 'user_activations': {},
                   'api_requests': 0, 'metrics_complete': True}
        path = folder / 'score-summary.json'
        write_artifact(path.with_name('result.json'), {**summary, 'task_results': tasks})
        write_artifact(path, summary)
        return {**summary, 'summary': str(path)}

    monkeypatch.setattr(score_scenario, 'score', score)
    monkeypatch.setattr(pool, 'current_program_identity', lambda *args: {'evaluation_sha256': state['condition']})
    assert pool.main(args) == 0
    prior_path = output / 'scores/ready/0001/result.json'
    prior = prior_path.read_bytes()
    # Old registrations may carry retired source metadata; retain their bytes
    # and receipt identities while comparing evidence and model parameters.
    registration_path = output / 'registration.json'
    registration = json.loads(registration_path.read_text())
    registration['identity'].update(evaluator={'sources': {'retired.py': 'old'}}, helper_sha256='old')
    fingerprint = hashlib.sha256(json.dumps(registration['identity'], sort_keys=True, ensure_ascii=False).encode()).hexdigest()
    registration['fingerprint'] = fingerprint
    save(registration_path, registration)
    for path in (output / 'checkpoints').glob('*.json'):
        receipt = json.loads(path.read_text())
        receipt.pop('artifact_sha256')
        receipt['fingerprint'] = fingerprint
        path.unlink()
        write_artifact(path, receipt)
    registered_bytes = registration_path.read_bytes()
    assert pool.main(args + ['--resume']) == 0 and calls == ['ready', 'pending']
    state.update(condition='changed', passed=False)
    assert pool.main(args + ['--resume']) == 0
    assert calls == ['ready', 'pending', 'ready', 'pending']
    final = json.loads((output / 'summary.json').read_text())
    assert final['passed'] == 0 and final['failed'] == 2
    assert prior_path.read_bytes() == prior and registration_path.read_bytes() == registered_bytes


def test_saved_tasks_reapply_cached_review_and_preserve_prior_results(tmp_path, monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / 'scripts'))
    import score_saved_tasks as scoring
    from osnativeworld.benchmark import rubric_judge

    report, scenario = tmp_path / 'report.json', tmp_path / 'scenario.json'
    save(report, {})
    save(scenario, {})
    packet = {'reviews': [{'id': 'delivered', 'task_id': 'T1', 'stage': 'final',
                           'rubric': 'Check the saved delivery.'}],
              'saved_task_scope': ['T1'], 'measurement_validation': {'valid': True}}
    state = {'verdict': 'pass', 'reviews': 0}
    cache_paths = []

    def rescore(report, scenario, snapshots, original, annotated):
        verdict = annotated['reviews'][0].get('verdict')
        return {'task_results': [{'task_id': 'T1',
                                 'result': {'pass': 'passed', 'fail': 'failed'}.get(verdict, 'unknown'),
                                 'score': int(verdict == 'pass') if verdict else None}],
                'task_summary': {'evaluation_complete': verdict is not None}}

    def review(packet, judge, **kwargs):
        state['reviews'] += 1
        return {**packet, 'reviews': [{**packet['reviews'][0], 'verdict': state['verdict']}],
                'rubric_judge': {'api_requests': 0}}

    config = ModelConfig(base_url='https://fixture.invalid/v1', api_key='fixture', model='fixture')
    monkeypatch.setattr(scoring, 'load_judge', lambda *args, **kwargs: config)
    monkeypatch.setattr(scoring, 'packet_for', lambda *args, **kwargs: ({}, object(), {}, packet.copy()))
    monkeypatch.setattr(scoring, 'rescore', rescore)
    monkeypatch.setattr(rubric_judge, 'RubricJudge', lambda config, path, **kwargs: cache_paths.append(path))
    monkeypatch.setattr(rubric_judge, 'review_packet', review)
    first, folder = scoring.score_tasks(report, scenario, tmp_path / 'scores', ['T1'], judge_model='fixture')
    original = (folder / 'result.json').read_bytes()
    repeated, repeated_folder = scoring.score_tasks(report, scenario, tmp_path / 'scores', ['T1'], judge_model='fixture')
    assert repeated['task_results'] == first['task_results']
    assert repeated_folder == folder and state['reviews'] == 2
    state['verdict'] = 'fail'
    revised, revised_folder = scoring.score_tasks(report, scenario, tmp_path / 'scores', ['T1'], judge_model='fixture')
    assert revised['task_results'][0]['score'] == 0 and revised_folder != folder
    assert cache_paths[0] == cache_paths[1] == cache_paths[2]
    assert (folder / 'result.json').read_bytes() == original


@pytest.mark.parametrize('change', ['parser', 'combination'])
def test_pool_reapplies_model_reviews_without_new_requests(pool_inputs, monkeypatch, change):
    import score_worker_pool as pool
    import score_scenario
    from score_saved_batch import source_identity, write_artifact
    from osnativeworld.benchmark import rubric_judge

    args, output = pool_inputs
    calls = []
    state = {'allow_pass': True}
    config = ModelConfig(base_url='https://fixture.invalid/v1', api_key='fixture', model='fixture')

    class Transport:
        def request_budget(self, **kwargs):
            return nullcontext()

        def chat_completion(self, **kwargs):
            calls.append(kwargs)
            verdict = {'verdict': 'pass', 'reason': 'Delivered.', 'citations': []}
            return {'choices': [{'message': {'content': json.dumps(verdict)}}]}

    def score(report, scenario, folder, **kwargs):
        name = report.parent.name
        judge = RubricJudge(config, kwargs['cache_dir'], transport_factory=lambda _: Transport())
        review = judge.review({'id': name, 'rubric': 'Check delivery.', 'evidence': {'record': name}})
        passed = review['verdict'] == 'pass' and state['allow_pass']
        tasks = [{'task_id': name, 'score': int(passed), 'evaluation_status': 'complete'}]
        identity = {**source_identity(report, scenario), 'evaluation_sha256': 'unchanged-program-checks'}
        summary = {'protocol': 'osnativeworld.scene_score.v1', 'status': 'complete',
                   'verification_identity': identity, 'tasks': tasks,
                   'task_summary': {'evaluation_complete': True}, 'user_activations': {},
                   'judge': config.public_dict(), 'api_requests': review['judge']['api_requests'],
                   'metrics_complete': True}
        path = folder / 'score-summary.json'
        write_artifact(path.with_name('result.json'), {**summary, 'task_results': tasks})
        write_artifact(path, summary)
        return {**summary, 'summary': str(path)}

    monkeypatch.setattr(score_scenario, 'score', score)
    monkeypatch.setattr(pool, 'current_program_identity',
                        lambda *args: {'evaluation_sha256': 'unchanged-program-checks'})
    assert pool.main(args) == 0
    initial = json.loads((output / 'summary.json').read_text())
    assert initial['passed'] == 2 and initial['api_requests'] == len(calls) == 2
    prior_path = output / 'scores/ready/0001/result.json'
    prior = prior_path.read_bytes()
    cache = {path: path.read_bytes() for path in (output / 'rubric-cache').rglob('*.json')}
    if change == 'parser':
        monkeypatch.setattr(rubric_judge, 'parse_verdict', lambda *args: {
            'verdict': 'fail', 'rationale': 'Current interpretation.', 'citations': []})
    else:
        state['allow_pass'] = False
    assert pool.main(args + ['--resume']) == 0
    final = json.loads((output / 'summary.json').read_text())
    assert final['passed'] == 0 and final['failed'] == 2
    assert final['api_requests'] == len(calls) == 2
    assert prior_path.read_bytes() == prior
    assert cache and all(path.read_bytes() == value for path, value in cache.items())
