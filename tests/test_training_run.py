"""Model calls are bound to an execution boundary, never inferred by date."""
import hashlib
import json

import pytest

from osnativeworld.training_run import build_index, capture_marker


def append(path, call='new-call', session='osa_session123', *, component='agent', finished=True):
    rows = [{'protocol': 'osnative.model_accounting.v1', 'event': 'model_call_started',
             'call_id': call, 'session_id': session, 'component': component}]
    if finished:
        rows.append({**rows[0], 'event': 'model_call_finished'})
    with path.open('a') as stream:
        for row in rows:
            stream.write(json.dumps(row) + '\n')


@pytest.fixture
def inputs(tmp_path):
    report = {'run_id': 'run-1', 'scenario_id': 'scene-1',
              'agent': {'session_ids': ['osa_session123', 'osa_other456']}}
    report_path = tmp_path / 'report.json'
    report_path.write_text(json.dumps(report))
    scenario_path = tmp_path / 'scenario.json'
    scenario_path.write_text('{"scenario_id":"scene-1"}')
    return report, report_path, scenario_path, tmp_path / 'model-http.jsonl'


def index(inputs, marker, **kwargs):
    report, report_path, scenario_path, _ = inputs
    return build_index(report, report_path, scenario_path, marker, **kwargs)


def test_window_excludes_prior_calls_other_sessions_and_auxiliary(inputs):
    ledger = inputs[-1]
    append(ledger, 'old-call')
    marker = capture_marker(ledger)
    append(ledger)
    append(ledger, 'other-session', 'osa_unrelated789')
    append(ledger, 'memory-call', component='memory')
    result = index(inputs, marker)
    assert result['status'] == 'complete'
    assert result['session_ids'] == inputs[0]['agent']['session_ids']
    assert result['calls'] == [{'call_id': 'new-call', 'session_id': 'osa_session123', 'component': 'agent'}]
    assert result['report_sha256'] == hashlib.sha256(inputs[1].read_bytes()).hexdigest()
    assert result['scenario_sha256'] == hashlib.sha256(inputs[2].read_bytes()).hexdigest()
    assert result['ledger_window']['start_offset'] == marker.offset


def test_first_call_can_create_the_ledger(inputs):
    marker = capture_marker(inputs[-1])
    append(inputs[-1])
    assert index(inputs, marker)['status'] == 'complete'


@pytest.mark.parametrize('kind,reason', [
    ('missing', 'ledger_unreadable_or_invalid'),
    ('partial', 'incomplete_ledger_window'),
    ('bad_json', 'ledger_unreadable_or_invalid'),
    ('bad_protocol', 'invalid_ledger_window'),
    ('bad_type', 'invalid_call_identity'),
    ('unfinished', 'incomplete_agent_calls'),
    ('duplicate', 'duplicate_call_identity'),
    ('foreign_only', 'no_agent_calls_observed'),
    ('end_only', 'call_outside_execution_boundary'),
])
def test_missing_or_ambiguous_evidence_is_unavailable(inputs, kind, reason):
    ledger = inputs[-1]
    marker = capture_marker(ledger)
    if kind == 'partial':
        ledger.write_text('{')
    elif kind == 'bad_json':
        ledger.write_text('{\n')
    elif kind == 'bad_protocol':
        ledger.write_text('{}\n')
    elif kind == 'bad_type':
        append(ledger, session=[])
    elif kind == 'unfinished':
        append(ledger, finished=False)
    elif kind == 'duplicate':
        append(ledger)
        append(ledger)
    elif kind == 'foreign_only':
        append(ledger, session='osa_other-unrelated')
    elif kind == 'end_only':
        ledger.write_text(json.dumps({'protocol': 'osnative.model_accounting.v1',
                                      'event': 'model_call_finished', 'call_id': 'old-call',
                                      'session_id': 'osa_session123', 'component': 'agent'}) + '\n')
    result = index(inputs, marker)
    assert result['status'] == 'unavailable'
    assert result['reason'] == reason
    assert result['calls'] == []


@pytest.mark.parametrize('change,reason', [
    ('truncate', 'ledger_truncated'), ('replace', 'ledger_replaced'),
    ('rewrite', 'ledger_prefix_changed'),
])
def test_ledger_rotation_or_rewriting_is_detected(inputs, change, reason):
    ledger = inputs[-1]
    append(ledger, 'old-call')
    marker = capture_marker(ledger)
    if change == 'truncate':
        ledger.write_bytes(b'')
    elif change == 'replace':
        replacement = ledger.with_suffix('.replacement')
        append(replacement)
        replacement.replace(ledger)
    else:
        ledger.write_text(ledger.read_text().replace('old-call', 'bad-call'))
        append(ledger)
    assert index(inputs, marker)['reason'] == reason


def test_partial_boundary_cannot_be_used(inputs):
    ledger = inputs[-1]
    ledger.write_bytes(b'{')
    marker = capture_marker(ledger)
    append(ledger)
    assert index(inputs, marker)['reason'] == 'incomplete_ledger_boundary'


def test_device_archive_without_a_start_boundary_is_not_assumed_to_be_a_run(inputs):
    append(inputs[-1])
    assert index(inputs, None, deployment='ondevice')['reason'] == 'remote_ledger_boundary_unavailable'
