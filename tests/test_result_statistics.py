import json

import pytest

from osnativeworld.benchmark.notification_resources import notification_resources
from osnativeworld.benchmark.token_usage import normalized_usage, session_usage
from osnativeworld.result_statistics import (build_statistics, event_counts, main,
                                           notification_rows, outcome_counts)


def write(path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj))
    return path


def test_optional_cache_defaults_do_not_turn_missing_usage_into_zero():
    assert normalized_usage({'inputTokens': 100, 'outputTokens': 20,
                             'cacheReadTokens': 10, 'cacheWriteTokens': None})['total_tokens'] == 130
    assert normalized_usage({'inputTokens': 100, 'outputTokens': 20})['total_tokens'] == 120
    assert normalized_usage(None)['total_tokens'] is None
    assert normalized_usage({'inputTokens': 100})['total_tokens'] is None
    assert normalized_usage({'inputTokens': True, 'outputTokens': 20})['total_tokens'] is None
    assert normalized_usage({'inputTokens': 100, 'outputTokens': 20,
                             'cacheReadTokens': -1})['total_tokens'] is None


def test_unfinished_scores_do_not_become_decided_failures():
    counts = outcome_counts([{'score': 1, 'evaluation_status': 'complete'},
                             {'score': 0, 'evaluation_status': 'judge_error'}])
    assert counts['passed'] == 1
    assert counts['failed'] == 0
    assert counts['unresolved'] == 1
    assert counts['success_percent'] is None


def test_old_metrics_recover_partial_optional_cache_reporting():
    usage = session_usage({'token_usage': {'uncached_input_tokens': 100, 'output_tokens': 20,
                                         'cache_read_tokens': None, 'cache_write_tokens': None},
                           'token_usage_coverage': {'known_sums': {'cacheReadTokens': 10}}})
    assert usage['input_tokens'] == 110
    assert usage['total_tokens'] == 130
    assert usage['cache_write_tokens'] == 0


def test_failed_decision_usage_is_counted_but_absent_usage_is_unknown(tmp_path):
    p = tmp_path / 'decisions.jsonl'
    rows = [
        {'input': {'tasks': [{'session_id': 'wanted'}]},
         'usage': {'inputTokens': 10, 'outputTokens': 2}, 'error': 'invalid JSON'},
        {'input': {'tasks': [{'session_id': 'wanted'}]}, 'usage': None, 'error': '503'},
        {'input': {'tasks': [{'session_id': 'other'}]},
         'usage': {'inputTokens': 1000, 'outputTokens': 200}, 'error': None},
    ]
    p.write_text('\n'.join(json.dumps(row) for row in rows))
    metrics = notification_resources(p, {'wanted'})
    assert metrics['model_calls'] == 2
    assert metrics['failed_calls'] == 2
    assert metrics['total_tokens'] is None
    assert metrics['total_tokens_known_sum'] == 12


def test_portable_notification_archive_takes_precedence_and_keeps_missing_usage(tmp_path):
    report_path = tmp_path / 'capture/attempts/scene/0001/run/scenes/scene/report.json'
    report = {'agent': {'session_ids': ['wanted']}}
    archive = report_path.parent / 'runs/_notification_triage/decisions.jsonl'
    archive.parent.mkdir(parents=True)
    records = [
        {'recorded_at': '2026-10-15T01:00:00Z',
         'input': {'tasks': [{'session_id': 'wanted'}]},
         'usage': {'inputTokens': 10, 'outputTokens': 2}, 'error': None},
        {'recorded_at': '2026-10-15T01:00:01Z',
         'input': {'tasks': [{'session_id': 'wanted'}]}, 'usage': None, 'error': '503'},
    ]
    archive.write_text('\n'.join(json.dumps(row) for row in records))
    # A reused worker archive must neither override nor duplicate local data.
    stale = tmp_path / 'workers/w0/runs/_notification_triage/decisions.jsonl'
    stale.parent.mkdir(parents=True)
    stale.write_text(json.dumps({**records[0], 'usage': {'inputTokens': 999, 'outputTokens': 1}}))
    inputs = set()
    rows, gap = notification_rows(report_path, report,
                                  {'model_calls': 2, 'failed_calls': 1,
                                   'uncached_input_tokens_known_sum': 10,
                                   'output_tokens_known_sum': 2}, inputs)
    assert gap is None
    assert inputs == {archive}
    assert rows[0]['total_tokens'] == 12
    assert rows[1]['total_tokens'] is None


def test_inconsistent_portable_archive_is_reported_instead_of_using_worker_data(tmp_path):
    report_path = tmp_path / 'scene/report.json'
    archive = report_path.parent / 'runs/_notification_triage/decisions.jsonl'
    archive.parent.mkdir(parents=True)
    archive.write_text('')
    stale = tmp_path / 'workers/w0/runs/_notification_triage/decisions.jsonl'
    stale.parent.mkdir(parents=True)
    stale.write_text(json.dumps({'input': {'tasks': [{'session_id': 'wanted'}]},
                                 'usage': {'inputTokens': 10, 'outputTokens': 2}}))
    rows, gap = notification_rows(report_path, {'agent': {'session_ids': ['wanted']}},
                                  {'model_calls': 1, 'failed_calls': 0})
    assert rows == []
    assert gap is not None


def test_paper_events_exclude_clock_and_distractors_but_include_postclosure():
    def event(id, template, relation='relevant'):
        return {'id': id, 'kind': 'world_event', 'inject': [{'template': template}],
                'task_edges': [{'task_id': 't', 'relation': relation}]}
    scenario = {'tasks': [{'task_id': 't', 'establishment_node': 'start'}], 'timeline': [
        event('before', 'sms.message.receive'), {'id': 'start', 'kind': 'user_turn'},
        event('clock', 'system.time.advance'), event('ad', 'sms.message.receive', 'distractor'),
        event('change', 'sms.message.receive'), event('change', 'sms.message.receive'),
        {'id': 'close', 'kind': 'user_turn'}, event('postclose', 'shopping.product.update'),
    ]}
    assert event_counts(scenario) == {'t': 2}


@pytest.fixture
def saved_results(tmp_path):
    root = tmp_path / 'results'
    tasks = []
    for i, score in [(1, 1), (2, 0)]:
        definition = write(tmp_path / 'benchmark' / f'T{i:03}' / 'task.json', {
            'task_id': f'v4_t{i:03}', 'metadata': {'title': f'Task {i}', 'challenge_family': 'event_timing'}})
        tasks.append({'task_id': f'v4_t{i:03}', 'scene': 'scene', 'score': score,
                      'definition': str(definition), 'source_scope': 'baseline'})
    write(root / 'task-results.json', {'tasks': tasks})
    write(root / 'scene' / 'report.json', {
        'agent': {'session_ids': ['s']},
        'scenario_resources': {'main_agent_model_responses': 1, 'model_calls': 2},
        'model_round_resources': {'rounds': [{'input_tokens': 15, 'output_tokens': 3,
                                           'cache_read_tokens': 5, 'total_tokens': 18}]},
        'router_model_resources': {'model_calls': 1, 'rounds': [{'fallback_reason': 'ROUTER_UNAVAILABLE'}]},
        'notification_model_resources': {'model_calls': 0},
    })
    write(root / 'scene' / 'scenario.json', {'tasks': [
        {'task_id': 'v4_t001', 'establishment_node': 'start1'},
        {'task_id': 'v4_t002', 'establishment_node': 'start2'}], 'timeline': [
            {'id': 'start1', 'kind': 'user_turn'}, {'id': 'start2', 'kind': 'user_turn'},
            {'id': 'change', 'kind': 'world_event', 'inject': [{'template': 'sms.message.receive'}],
             'task_edges': [{'task_id': 'v4_t001', 'relation': 'relevant'}]},
        ]})
    summary = write(root / 'summary.json', {
        'artifact_files': {'task_results': 'task-results.json'},
        'subject_model': {'configured_model': 'test-model'},
        'metrics': {'user_activation_count': 2},
        'scenes': [{'scene': 'scene', 'report': 'scene/report.json', 'scenario': 'scene/scenario.json'}],
    })
    return tmp_path, summary


def test_statistics_keep_failure_denominators_and_do_not_double_count_cache(saved_results):
    repo, summary = saved_results
    stats = build_statistics(summary, repo=repo)
    assert stats['overall']['success_percent'] == 50
    assert stats['resources']['calls'] == 2
    assert stats['resources']['failed_calls'] == 1
    assert stats['resources']['tokens_known'] == 18
    assert stats['resources']['usage_unknown_calls'] == 1
    assert stats['resources']['total_tokens_mean_per_scenario'] is None
    assert stats['user_requests']['mean_per_scenario'] == 2
    assert stats['event_analysis_complete']
    assert stats['related_events'][0]['failed'] == 1
    assert stats['related_events'][1]['passed'] == 1


def test_cli_exports_and_preserves_saved_evidence(saved_results):
    repo, summary = saved_results
    before = summary.read_bytes()
    output = repo / 'export'
    assert main(['--summary', str(summary), '--output', str(output)]) == 0
    assert summary.read_bytes() == before
    assert (output / 'tasks.csv').read_bytes().startswith(b'\xef\xbb\xbf')
    assert (output / 'report.md').is_file()
    with pytest.raises(SystemExit):
        main(['--summary', str(summary), '--output', str(output)])


def test_pool_scoring_summary_uses_capture_paths_and_scene_user_counts(saved_results):
    repo, summary = saved_results
    tasks = json.loads((summary.parent / 'task-results.json').read_text())['tasks']
    for task in tasks:
        definition = json.loads((repo / 'benchmark' / ('T' + task['task_id'][-3:]) / 'task.json').read_text())
        write(repo / 'benchmark/scenarios/scene/tasks' / ('T' + task['task_id'][-3:]) / 'task.json', definition)
        task.pop('definition')
    score_summary = write(repo / 'scored/summary.json', {
        'tasks': tasks, 'user_activations': {'complete': True, 'ask_user_count': 1},
        'scenes': [{'name': 'scene', 'user_activations': {'complete': True, 'count': 2}}],
    })
    capture = repo / 'capture'
    write(capture / 'summary.json', {'scenes': [{'name': 'scene', 'report': '../results/scene/report.json'}]})
    stats = build_statistics(score_summary, repo=repo, run=capture)
    assert stats['resources']['calls'] == 2
    assert stats['user_requests']['count'] == 2
    assert stats['event_analysis_complete']
    assert 'No complete request ledger' in stats['resource_evidence_gaps'][0]['reason']
    assert not stats['resources']['complete']
