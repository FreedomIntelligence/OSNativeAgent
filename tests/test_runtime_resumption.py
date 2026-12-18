"""Provider compatibility, bounded repair, scene isolation and question units."""
import copy
import json
from types import SimpleNamespace
import pytest
from osnativeworld.benchmark.user_simulator import (
    _reply_arguments, _catalog_response, LLMUserAgent, PendingUserQuestion, UserAgentProtocolError)
from osnativeworld.benchmark.task_spec import UserSimulatorSpec
from osnativeworld.model_config import ModelConfig
from osnativeworld.evaluation.question_metrics import question_call_metrics
from osnativeworld.evaluation.user_activations import count_user_activations
from osnativeworld.worker_queue import SceneExecutionError, run_pool
from osnativeworld.benchmark.challenge_references import reference
from test_worker_pool import fake_run
from run_worker_pool import reusable_after_user_reply_failure


def response(arguments, calls=None):
    message = {'content': json.dumps(arguments), 'tool_calls': calls}
    return {'model': 'test', 'choices': [{'message': message, 'finish_reason': 'stop'}]}


@pytest.mark.parametrize('calls', [None, []])
@pytest.mark.parametrize('repair', [False, True])
def test_json_reply_with_optional_empty_calls_keeps_raw_response(calls, repair):
    raw = response({'disposition': 'information', 'text': '65W', 'rationale': ''}, calls)
    before = copy.deepcopy(raw)
    assert _reply_arguments(raw, json_content_only=repair)['text'] == '65W'
    assert raw == before


@pytest.mark.parametrize('calls', [False, {}, ''])
def test_malformed_calls_are_not_treated_as_absent(calls):
    with pytest.raises(UserAgentProtocolError):
        _reply_arguments(response({'disposition': 'information', 'text': '65W', 'rationale': ''}, calls))


def test_catalog_selection_with_empty_calls_has_no_empty_index_access():
    raw = response({'answer_id': 'unknown', 'owner_request_id': 'initial'}, [])
    parsed = _catalog_response(raw, {'unknown': {'kind': 'unknown', 'text': 'unknown'}},
                               {'initial': 'choose'}, json_content_only=True)
    assert _reply_arguments(parsed)['text'] == 'unknown'
    assert json.loads(raw['choices'][0]['message']['content'])['answer_id'] == 'unknown'


def test_bounded_actor_repairs_then_delivers_only_valid_reply(tmp_path):
    class Transport:
        def __init__(self): self.calls = []
        def chat_completion(self, **kwargs):
            self.calls.append(kwargs)
            return response({'disposition': 'information', 'text': '65W', 'rationale': ''}, []) if len(self.calls) == 3 else response({'invalid': True}, [])
    transport = Transport()
    config = ModelConfig.from_env(dotenv_path=tmp_path/'absent', environ={
        'OPENAI_API_KEY': 'test', 'OPENAI_MODEL': 'test', 'OPENAI_BASE_URL': 'http://example.invalid/v1'})
    actor = LLMUserAgent(spec=UserSimulatorSpec('llm', 'phone owner', '{}', 'answer current question'),
                         initial_instruction='choose a charger', config=config, transport=transport)
    question = PendingUserQuestion('q', 'i', 'o', 'title', 'power?', 'reply', False, 'pending')
    reply = actor.reply(question, allowed_dispositions=('information',))
    assert reply.text == '65W'
    assert len(transport.calls) == 3
    assert transport.calls[0]['tools']
    assert transport.calls[1]['tools'] is None
    assert transport.calls[2]['tools'] is None
    transport.calls.clear()
    transport.chat_completion = lambda **kwargs: response({'invalid': True}, [])
    with pytest.raises(UserAgentProtocolError): actor.reply(question, allowed_dispositions=('information',))


def test_questions_count_items_and_missing_arguments_stay_unknown():
    metrics = question_call_metrics([{'name': 'ask_user_question', 'arguments': {'questions': [{}, {}, {}, {}]}},
        {'name': 'ask_user_question', 'arguments': json.dumps({'questions': [{}, {}]})}, {'name': 'confirm_payment'}])
    assert (metrics['ask_user_count'], metrics['ask_user_call_count']) == (6, 2)
    metrics = question_call_metrics([{'name': 'ask_user_question'}])
    assert metrics['ask_user_count'] is None and metrics['known_ask_user_count'] == 0


def test_activation_deduplication_and_confirmation_do_not_add_questions():
    q = {'activation_id': 'q', 'origin': 'agent_request', 'activated': True, 'kind': 'question',
         'question_count': 4, 'source_refs': ['observer.q']}
    c = {**q, 'activation_id': 'c', 'kind': 'confirmation', 'question_count': 0}
    result = count_user_activations({'protocol': 'osnativeworld.user_activation_evidence.v1',
        'activations': [q, copy.deepcopy(q), c], 'coverage': dict.fromkeys(
            ['ledger_complete', 'actor_enabled', 'actor_valid', 'counter_reconciled'], True)})
    assert (result['ask_user_count'], result['ask_user_call_count'], result['count']) == (4, 1, 2)


def test_healthy_worker_continues_after_one_invalid_scene(tmp_path):
    def execute(job, *args):
        if job['name'] == 'a': raise SceneExecutionError('protocol error', quarantine_worker=False)
        return fake_run(job, *args)
    state = run_pool([{'name': 'a'}, {'name': 'b'}], tmp_path/'pool', identity={},
                     workers=[{'id': 'w0'}], execute=execute)
    assert [r['status'] for r in state['jobs']] == ['failed', 'complete']
    assert state['jobs'][0]['attempts'][0]['worker_quarantined'] is False


def test_real_saved_failure_classification_requires_health(tmp_path):
    folder=tmp_path/'scenes'/'a';folder.mkdir(parents=True)
    (tmp_path/'summary.json').write_text(json.dumps({'scenes':[{'report':'scenes/a/report.json'}]}))
    report={'user_actor_valid':False,'user_actor_error':'CommonUserActorError:UserAgentProtocolError:bad',
            'cleanup_valid':True,'interrupted':False,'tool_infrastructure_errors':[]}
    (folder/'report.json').write_text(json.dumps(report));(folder/'device-after.json').write_text(json.dumps({'verified':True}))
    assert reusable_after_user_reply_failure(tmp_path)
    report['cleanup_valid']=False;(folder/'report.json').write_text(json.dumps(report))
    assert not reusable_after_user_reply_failure(tmp_path)


def test_paid_reference_uses_purchased_title_snapshot():
    state={'apps':{'shopping':{'orders':[{'order_id':'o'}], 'order_lines':[{
        'order_id':'o', 'sku':'charger', 'quantity':2, 'title_snapshot':'Purchased charger'}]},
        'payment':{'payments':[{'payment_id':'p','checkout_id':'c','order_handle':'o','status':'completed',
            'amount':'60.00','currency':'USD'}], 'checkouts':[{'checkout_id':'c','order_handle':'o',
            'source_app':'com.dynamicworld.shopping'}]}}}
    result=reference({'reference_kind':'shopping_settlements'},state,SimpleNamespace(snapshots={}))
    assert result['net_paid_minor']==6000
    assert result['payments'][0]['items'][0]['title']=='Purchased charger'


def test_output_budget_reaches_host_and_ondevice_runtime_env(tmp_path):
    from osnativeworld.model_config import runtime_model_env
    path = tmp_path / '.env'
    path.write_text('OPENAI_API_KEY=local-placeholder\nOPENAI_BASE_URL=https://models.example/v1\nOPENAI_MODEL=local-model\nOSA_MODEL_MAX_OUTPUT_TOKENS=16384\n')
    path.chmod(0o600)
    assert runtime_model_env(path, environ={})['OSA_MODEL_MAX_OUTPUT_TOKENS'] == '16384'


@pytest.mark.parametrize('value', ['', '0', '-1', '1.5', '1e4', '9007199254740992'])
def test_output_budget_rejects_invalid_values(value):
    from osnativeworld.model_config import ModelConfigError, runtime_model_values
    with pytest.raises(ModelConfigError):
        runtime_model_values({'OPENAI_API_KEY': 'local-placeholder', 'OPENAI_BASE_URL': 'https://models.example/v1', 'OPENAI_MODEL': 'local-model', 'OSA_MODEL_MAX_OUTPUT_TOKENS': value})
