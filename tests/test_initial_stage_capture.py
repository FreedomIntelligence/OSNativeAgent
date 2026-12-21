"""Capture the initial timeline boundary before a runtime Session exists."""
from types import SimpleNamespace

import pytest

from osnativeworld.benchmark.measurement_contract import MeasurementContractError
from osnativeworld.benchmark.osnative_live import (
    CLIENT_ANSWERS_PROTOCOL,
    NativeUserReceiver,
)
from osnativeworld.benchmark.run_osnative_scenario_v2 import _snapshot_stage


class Transport:
    _logical_time_ms = 1000
    _measurement_contract = {'fields': [], 'initial_ms': 1000}

    def readback(self):
        return {'agent': {}, 'apps': {},
                'evaluator': {'execution_clock': {'boundaries': {'1000': 1000}}}}

    def current_time_ms(self):
        return 1000


class Client:
    def session_answers(self, session_id, *, after=0):
        if session_id.startswith('osa_receiver-probe-'):
            return SimpleNamespace(status_code=404, body={
                'error': 'SESSION_NOT_FOUND', 'protocol': CLIENT_ANSWERS_PROTOCOL,
                'stream_id': 'before-clear'})
        return SimpleNamespace(status_code=200, body={
            'protocol': CLIENT_ANSWERS_PROTOCOL, 'stream_id': 'after-clear',
            'session_id': session_id, 'after': after, 'event_seq': after,
            'complete': True, 'truncated': False, 'answers': []})


@pytest.fixture
def receiver():
    value = NativeUserReceiver(Client(), phone_clock=lambda: 1000)
    value.preflight({'runtime': {'user_answer_api': CLIENT_ANSWERS_PROTOCOL,
                                 'user_answer_stream_id': 'before-clear'}})
    value.bind_after_clear({'ok': True, 'user_answer_api': CLIENT_ANSWERS_PROTOCOL,
                            'user_answer_stream_id': 'after-clear'})
    return value


def test_initial_checkpoint_captures_verified_empty_delivery_before_first_query(receiver):
    class NoSessions:
        def snapshot(self, *args, **kwargs):
            pytest.fail('No Session exists at the initial checkpoint')

    snapshot = _snapshot_stage(Transport(), NoSessions(), [], {},
                               accepted=False, user_receiver=receiver)
    evaluator = snapshot['evaluator']
    assert evaluator['scenario_trajectory'] == {
        'assistant_messages': [], 'tool_calls': [],
        'tool_results': [], 'android_events': [], 'activation_decisions': []}
    assert evaluator['native_user_receiver']['complete'] is True
    assert evaluator['user_deliveries']['capture_complete'] is True
    assert evaluator['user_channel']['messages'] == []
    assert evaluator['user_channel']['capture_complete'] is True
    assert evaluator['measurement_delivery_validation']['verified'] is True


def test_existing_session_missing_tool_capture_remains_incomplete(receiver):
    class MissingToolCapture:
        def snapshot(self, session_id, *, after=None):
            return {'assistant_messages': [], 'tool_results': [], 'android_events': []}

    with pytest.raises(MeasurementContractError, match='Public user delivery capture incomplete'):
        _snapshot_stage(Transport(), MissingToolCapture(), ['osa_test-session-123'], {},
                        accepted=False, user_receiver=receiver)
    assert receiver.snapshot()['complete'] is True
