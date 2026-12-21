import copy
import json

import pytest

from osnativeworld.benchmark.calibration_live import project_stage_agent
from osnativeworld.evaluation.question_metrics import question_call_metrics
from osnativeworld.evaluation.user_activations import PROTOCOL, count_user_activations


def question_call(n):
    return {'name': 'ask_user_question', 'arguments': {'questions': [
        {'id': f'q{i}', 'question': f'Question {i}?'} for i in range(n)]}}


def test_stage_counts_items_and_batches_separately():
    first, second = question_call(4), question_call(2)
    second['arguments'] = json.dumps(second['arguments'])
    result = project_stage_agent({'tool_calls': [first, second, {'name': 'notify_user'}],
                                  'tool_results': [{'name': 'ask_user_question'}]})
    assert result['question_count'] == result['ask_user_count'] == 6
    assert result['ask_user_call_count'] == 2
    assert result['tool_call_count'] == 3
    assert result['question_count_unit'] == 'individual_question'
    assert result['ask_user_count_unit'] == 'individual_question'
    assert result['question_count_source'] == result['ask_user_count_source']


def test_missing_or_invalid_question_arguments_do_not_guess_one():
    for raw in (None, '{', {}, {'questions': []}, {'questions': 'four'}):
        result = question_call_metrics([question_call(4), {'name': 'ask_user_question', 'arguments': raw}])
        assert result['question_count'] is None
        assert result['known_ask_user_count'] == 4
        assert result['ask_user_call_count'] == 2
        assert result['ask_user_count_complete'] is False
    assert question_call_metrics([])['ask_user_count'] == 0


def bundle():
    return {'protocol': PROTOCOL,
            'coverage': dict.fromkeys(('ledger_complete', 'actor_enabled', 'actor_valid', 'counter_reconciled'), True),
            'activations': [
                {'activation_id': 'ask1', 'kind': 'question', 'question_count': 4,
                 'origin': 'agent_request', 'activated': True, 'source_refs': ['ledger#1']},
                {'activation_id': 'confirm1', 'kind': 'confirmation',
                 'origin': 'agent_request', 'activated': True, 'source_refs': ['ledger#2']} ]}


def test_observed_questions_deduplicate_receipts_without_counting_confirmations():
    source = bundle()
    duplicate = copy.deepcopy(source['activations'][0]); duplicate['source_refs'] = ['retry-receipt#1']
    source['activations'].append(duplicate)
    source['activations'].append({'activation_id': 'passive', 'origin': 'background', 'activated': False})
    result = count_user_activations(source)
    assert result['complete'] is True
    assert result['ask_user_count'] == 4
    assert result['ask_user_call_count'] == 1
    assert result['count'] == 2
    assert result['counts_by_kind'] == {'question': 1, 'confirmation': 1}
    assert len(source['activations'][0]['source_refs']) == 1


def test_new_question_request_counts_again_but_incomplete_evidence_is_unknown():
    source = bundle()
    second = copy.deepcopy(source['activations'][0]); second['activation_id'] = 'ask2'
    source['activations'].append(second)
    assert count_user_activations(source)['ask_user_count'] == 8
    source['coverage']['actor_valid'] = False
    result = count_user_activations(source)
    assert result['ask_user_count'] is None and result['known_ask_user_count'] == 8
    source = bundle(); source['activations'][0].pop('question_count')
    result = count_user_activations(source)
    assert result['ask_user_count'] is None and result['complete'] is False
    assert any(gap['reason'] == 'missing_question_item_count' for gap in result['gaps'])


@pytest.mark.parametrize('count', [None, 0, -1, True, '4'])
def test_invalid_question_item_count_never_marks_metrics_complete(count):
    source = bundle()
    source['activations'][0]['question_count'] = count
    result = count_user_activations(source)
    assert result['complete'] is False and result['ask_user_count_complete'] is False
    assert result['ask_user_count'] is None and result['known_ask_user_count'] == 0
    assert result['known_ask_user_call_count'] == 1
    assert result['question_count_unit'] == result['ask_user_count_unit'] == 'individual_question'
    assert result['question_count_source'] == result['ask_user_count_source'] == 'observer_user_activation_receipts'
