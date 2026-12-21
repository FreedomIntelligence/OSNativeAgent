"""Replay the observed provider shape without relaxing user answer validation."""
import copy
import json

import pytest

from osnativeworld.model_config import ModelConfig
from osnativeworld.benchmark.task_spec import UserSimulatorSpec
from osnativeworld.benchmark.user_grounding import GROUNDING_CONTRACT, NATURAL_GROUNDING_CONTRACT
from osnativeworld.benchmark.user_simulator import (
    LLMUserAgent, PendingUserQuestion, UserAgentProtocolError,
    _catalog_response, _parse_user_reply, _parse_user_reply_json_content,
)


REPLY = {"disposition": "information", "text": "需要30公斤行李额。",
         "rationale": "用户事实 F1。", "grounding": {"kind": "fact", "source_ids": ["F1"]}}


def response(content, **fields):
    return {"choices": [{"message": {"role": "assistant", "content": content,
            "tool_calls": [], "function_call": None, "reasoning_content": "provider reasoning", **fields}}]}


@pytest.mark.parametrize("parse", [_parse_user_reply, _parse_user_reply_json_content])
def test_valid_json_with_empty_optional_calls_is_a_reply_and_raw_response_is_unchanged(parse):
    raw = response(json.dumps(REPLY, ensure_ascii=False))
    before = copy.deepcopy(raw)
    assert parse(raw, ("information",)) == ("information", REPLY["text"])
    assert raw == before


def test_one_complete_json_fence_does_not_need_another_model_call():
    raw = response('```json\n' + json.dumps(REPLY, ensure_ascii=False) + '\n```')
    before = copy.deepcopy(raw)
    assert _parse_user_reply_json_content(raw, ('information',)) == ('information', REPLY['text'])
    assert raw == before


@pytest.mark.parametrize('content', [
    'extra text\n```json\n' + json.dumps(REPLY) + '\n```',
    '```json\n' + json.dumps(REPLY) + '\n```\nextra text',
    '```json\n{"disposition":"information","text":"one","text":"two"}\n```',
    '```json\n{"disposition":"approve","text":"","rationale":"yes"}\n```',
])
def test_json_fence_does_not_relax_schema_or_approval_validation(content):
    with pytest.raises(UserAgentProtocolError):
        _parse_user_reply_json_content(response(content), ('information',))


def test_catalog_selection_with_empty_calls_renders_content_without_mutating_raw():
    selection = {"answer_id": "fact:F1", "owner_request_id": "initial"}
    raw = response(json.dumps(selection))
    before = copy.deepcopy(raw)
    sources = {"initial": "帮我订机票", "F1": REPLY["text"]}
    catalog = {"fact:F1": {"kind": "fact", "source_id": "F1", "text": REPLY["text"]}}
    rendered = _catalog_response(raw, catalog, sources, json_content_only=True)
    assert _parse_user_reply_json_content(rendered, ("information",)) == ("information", REPLY["text"])
    assert rendered["owner_answer_selection"] == selection
    assert raw == before


def test_actual_legacy_call_with_empty_modern_calls_still_works_but_is_not_json_repair():
    raw = response(None, function_call={"name": "return_user_reply", "arguments": json.dumps(REPLY)})
    assert _parse_user_reply(raw, ("information",))[1] == REPLY["text"]
    with pytest.raises(UserAgentProtocolError, match="JSON content only"):
        _parse_user_reply_json_content(raw, ("information",))


@pytest.mark.parametrize("calls", [False, {}, "", [{"function": {"name": "return_user_reply", "arguments": REPLY}}]])
def test_json_repair_does_not_hide_malformed_or_real_tool_calls(calls):
    with pytest.raises(UserAgentProtocolError):
        _parse_user_reply_json_content(response(json.dumps(REPLY), tool_calls=calls), ("information",))


@pytest.mark.parametrize("content", ["plain text", '{"disposition":"information","text":"one","text":"two"}',
                                  '{"disposition":"approve","text":""}'])
def test_empty_call_list_does_not_bypass_json_or_disposition_validation(content):
    with pytest.raises(UserAgentProtocolError):
        _parse_user_reply_json_content(response(content), ("information",))


def test_user_actor_repairs_plain_text_then_delivers_valid_empty_call_json(tmp_path):
    class Provider:
        def __init__(self):
            self.requests = []
            self.responses = [response(REPLY["text"]), response(json.dumps({
                "answer_id": "fact:F1", "owner_request_id": "initial"}))]

        def chat_completion(self, **request):
            self.requests.append(request)
            return self.responses[len(self.requests) - 1]

    provider = Provider()
    actor = LLMUserAgent(spec=UserSimulatorSpec("llm", "手机主人", json.dumps({
        "reply_grounding": GROUNDING_CONTRACT, "private_facts": [REPLY["text"]]}), "依据用户事实回答"),
        initial_instruction="帮我订机票", config=ModelConfig("http://unused.invalid/v1", "test-key", "test-user"),
        transport=provider, trace_path=tmp_path / "model.jsonl")
    question = PendingUserQuestion("q1", "i1", "op1", "行李额", "需要多少行李额？", "回答", False, "pending")
    reply = actor.reply(question, allowed_dispositions=("information",))
    assert reply.text == REPLY["text"] and reply.disposition == "information"
    assert len(provider.requests) == 2 and provider.requests[1]["tools"] is None
    assert actor.usage_snapshot()["counters"]["successful_model_calls"] == 1
    records = [json.loads(line) for line in (tmp_path / "model.jsonl").read_text().splitlines()]
    assert records[-1]["record_type"] == "user_agent_response"
    assert all(record["response"]["choices"][0]["message"]["tool_calls"] == []
               for record in records if record["record_type"] == "user_agent_provider_response")


def test_user_actor_can_repair_source_metadata_after_format_repair(tmp_path):
    incorrect = {**REPLY, "grounding": {"kind": "choice", "source_ids": ["F1"]}}
    class Provider:
        def __init__(self):
            self.requests = []
            self.responses = [response(REPLY["text"]), response(json.dumps(incorrect)), response(json.dumps(REPLY))]
        def chat_completion(self, **request):
            self.requests.append(request)
            return self.responses[len(self.requests) - 1]
    provider = Provider()
    actor = LLMUserAgent(spec=UserSimulatorSpec("llm", "手机主人", json.dumps({
        "reply_grounding": NATURAL_GROUNDING_CONTRACT, "private_facts": [REPLY["text"]]}), "依据用户事实回答"),
        initial_instruction="帮我订机票", config=ModelConfig("http://unused.invalid/v1", "test-key", "test-user"),
        transport=provider, trace_path=tmp_path / "model.jsonl")
    question = PendingUserQuestion("q1", "i1", "op1", "行李额", "需要多少行李额？", "回答", False, "pending")
    assert actor.reply(question, allowed_dispositions=("information",)).text == REPLY["text"]
    assert len(provider.requests) == 3 and all(request["tools"] is None for request in provider.requests[1:])
    repair = provider.requests[-1]["messages"][-1]["content"]
    assert "a decision needs an actual owner request" in repair and REPLY["text"] in repair
    assert "initial" in repair and "kind=fact" in repair
    assert actor.usage_snapshot()["counters"]["successful_model_calls"] == 1


def test_valid_denial_is_not_repaired_or_changed_to_approval():
    class Provider:
        calls = 0
        def chat_completion(self, **request):
            self.calls += 1
            return response(json.dumps({"disposition": "deny", "text": "", "rationale": "超过委托预算。",
                "grounding": {"kind": "confirmation", "source_ids": ["initial"]}}))
    provider = Provider()
    actor = LLMUserAgent(spec=UserSimulatorSpec("llm", "手机主人", json.dumps({
        "reply_grounding": NATURAL_GROUNDING_CONTRACT}), "依据用户委托决定"),
        initial_instruction="费用不能超过预算", config=ModelConfig("http://unused.invalid/v1", "test-key", "test-user"),
        transport=provider)
    question = PendingUserQuestion("q1", "i1", "op1", "付款", "是否批准？", "回答", True, "pending")
    reply = actor.reply(question, allowed_dispositions=("approve", "deny"))
    assert reply.disposition == "deny" and provider.calls == 1


def test_invalid_replies_are_bounded_and_remain_invalid():
    class Provider:
        calls = 0
        def chat_completion(self, **request):
            self.calls += 1
            return response("still malformed")
    provider = Provider()
    actor = LLMUserAgent(spec=UserSimulatorSpec("llm", "手机主人", "{}", "回答问题"),
        initial_instruction="帮我订机票", config=ModelConfig("http://unused.invalid/v1", "test-key", "test-user"),
        transport=provider)
    question = PendingUserQuestion("q1", "i1", "op1", "行李额", "需要多少行李额？", "回答", False, "pending")
    with pytest.raises(UserAgentProtocolError):
        actor.reply(question, allowed_dispositions=("information",))
    assert provider.calls == 3


@pytest.mark.parametrize('protected', [False, True])
def test_provider_rejecting_empty_string_enums_accepts_the_first_request(protected):
    class Provider:
        calls = 0

        def chat_completion(self, **request):
            self.calls += 1
            # Replay the gateway's schema check before it invokes Gemini.
            properties = request['tools'][0]['function']['parameters']['properties']
            assert all('' not in field.get('enum', []) for field in properties.values())
            reply = ({'disposition': 'deny', 'text': '', 'rationale': '超过委托预算。',
                      'grounding': {'kind': 'confirmation', 'source_ids': ['initial']}}
                     if protected else REPLY)
            return {'choices': [{'message': {'role': 'assistant', 'content': None,
                'tool_calls': [{'type': 'function', 'function': {
                    'name': 'return_user_reply', 'arguments': json.dumps(reply)}}]}}]}

    provider = Provider()
    actor = LLMUserAgent(spec=UserSimulatorSpec('llm', '手机主人', json.dumps({
        'reply_grounding': NATURAL_GROUNDING_CONTRACT, 'private_facts': [REPLY['text']]}),
        '依据用户事实与委托回答'), initial_instruction='费用不能超过预算',
        config=ModelConfig('http://unused.invalid/v1', 'test-key', 'test-user'), transport=provider)
    question = PendingUserQuestion('q1', 'i1', 'op1', '付款' if protected else '行李额',
        '是否批准？' if protected else '需要多少行李额？', '回答', protected, 'pending')
    allowed = ('approve', 'deny') if protected else ('information',)
    reply = actor.reply(question, allowed_dispositions=allowed)
    assert reply.disposition == ('deny' if protected else 'information')
    assert reply.text == (None if protected else REPLY['text'])
    assert provider.calls == 1


@pytest.mark.parametrize('disposition', ['approve', 'deny'])
def test_protected_reply_with_text_is_rejected_without_schema_empty_enum(disposition):
    raw = response(None, tool_calls=[{'type': 'function', 'function': {
        'name': 'return_user_reply', 'arguments': json.dumps({
            'disposition': disposition, 'text': '额外文字', 'rationale': '依据用户委托。',
        })}}])
    with pytest.raises(UserAgentProtocolError, match='reply text must be empty'):
        _parse_user_reply(raw, ('approve', 'deny'))
