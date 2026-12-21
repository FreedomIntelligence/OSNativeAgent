import hashlib
from html import unescape
import importlib.util
import json
from pathlib import Path
import re
import stat

import pytest

SPEC = importlib.util.spec_from_file_location('view_trajectory', Path(__file__).parents[1] / 'scripts/view_trajectory.py')
viewer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(viewer)


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding='utf-8')
    return hashlib.sha256(path.read_bytes()).hexdigest()


def jsonl(path, values):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(''.join(json.dumps(value) + '\n' for value in values), encoding='utf-8')
    return path


@pytest.fixture
def saved(tmp_path):
    run = tmp_path / 'run'
    session = 'osa_viewerfixture'
    trace = run / 'traces' / session
    trace.mkdir(parents=True)
    scene = run / 'scenes/scene'
    scenario_hash = write(scene / 'scenario.json', {'scenario_id': 'scenario-1'})
    report_hash = write(scene / 'report.json', {
        'run_id': 'run-1', 'scenario_id': 'scenario-1', 'result': 'environment_invalid',
        'evidence': {'trajectories': {session: str(trace)}}})
    write(scene / 'training-index.json', {
        'protocol': 'osnative.training_index.v1', 'status': 'complete',
        'run_id': 'run-1', 'scenario_id': 'scenario-1', 'report_sha256': report_hash,
        'scenario_sha256': scenario_hash,
        'calls': [{'call_id': 'call-1', 'session_id': session, 'component': 'agent'}]})
    write(run / 'summary.json', {'mode': 'task', 'scenes': [
        {'name': 'scene', 'report': 'scenes/scene/report.json', 'score_status': 'not_requested',
         'formal_score_eligible': False}]})
    return run, trace, session


def record(session='osa_viewerfixture', **overrides):
    request = {'messages': [{'role': 'user', 'content': 'PROMPT_PRIVATE_SENTINEL'}], 'tools': []}
    response = {'choices': [{'message': {'role': 'assistant', 'content': 'The cart was updated.'}}]}
    request_body, response_body = json.dumps(request), json.dumps(response)
    value = {'protocol': 'osnative.raw_step.v2',
             'source': {'call_id': 'call-1', 'attempt_id': 'attempt-1', 'session_id': session,
                        'component': 'agent', 'api_format': 'chat_completions',
                        'request_sha256': hashlib.sha256(request_body.encode()).hexdigest(),
                        'response_sha256': hashlib.sha256(response_body.encode()).hexdigest()},
             'request': request, 'response': response, 'assistant': response['choices'][0]['message'],
             'returned_reasoning': {'chat_fields': {'reasoning_content': 'REASONING_PRIVATE_SENTINEL'}},
             'raw': {'request': {'encoding': 'utf-8', 'body': request_body},
                     'response': {'encoding': 'utf-8', 'body': response_body}},
             'status': {'http_status': 200, 'capture_complete': True, 'parse_status': 'parsed'}}
    value.update(overrides)
    return value


def event(session, seq, kind, data):
    return {'session_id': session, 'event_seq': seq, 'event_time': '2026-10-08T08:00:00Z',
            'event_type': kind, 'data': {'turn': 1, 'step': 1, **data}}


def test_parallel_tools_are_not_overwritten_and_inner_error_is_visible(saved, tmp_path):
    run, trace, session = saved
    rows = [
        event(session, 5, 'tool/result', {'message': {'content': [
            {'type': 'tool-result', 'toolCallId': 'second', 'isError': False,
             'content': [{'type': 'text', 'text': json.dumps({'status': 'failed',
                 'error': {'code': 'ADB_COMMAND_FAILED', 'message': 'ERROR_PRIVATE_SENTINEL'}})}]}]}}),
        event(session, 2, 'tool/call', {'callId': 'first', 'name': 'os_get_ui_hierarchy', 'arguments': '{}'}),
        event(session, 3, 'tool/call', {'callId': 'second', 'name': 'os_call', 'arguments': '{}'}),
        event(session, 4, 'tool/result', {'message': {'content': [
            {'type': 'tool-result', 'toolCallId': 'first', 'isError': False,
             'content': json.dumps({'status': 'success', 'data': {'profile': 'PROFILE_PRIVATE_SENTINEL'}})}]}}),
    ]
    jsonl(trace / 'tools.jsonl', rows)
    view = viewer.build_view(run, jsonl(tmp_path / 'records.jsonl', [record(session)]))
    timeline = view['sessions'][session]
    assert [row['seq'] for row in timeline] == [2, 3, 4, 5]
    assert [row['tool'] for row in timeline] == ['os_get_ui_hierarchy', 'os_call', 'os_get_ui_hierarchy', 'os_call']
    assert timeline[-1]['status'] == 'failed'
    assert timeline[-1]['error_codes'] == ['ADB_COMMAND_FAILED']
    html = viewer.render_html(view)
    assert 'ADB_COMMAND_FAILED' in html
    for private in ('ERROR_PRIVATE_SENTINEL', 'PROFILE_PRIVATE_SENTINEL', 'PROMPT_PRIVATE_SENTINEL', 'REASONING_PRIVATE_SENTINEL'):
        assert private not in html


@pytest.mark.parametrize('content', [
    json.dumps({'status': 'error', 'error': {'code': 'APP_CALL_FAILED'}}),
    [{'type': 'text', 'text': json.dumps({'status': 'error', 'error': {'code': 'APP_CALL_FAILED'}})}],
    {'status': 'error', 'error': {'code': 'APP_CALL_FAILED'}},
])
def test_request_history_supports_string_list_and_object_envelopes(saved, tmp_path, content):
    run, _, session = saved
    row = record(session)
    row['request']['messages'].append({'role': 'tool', 'tool_call_id': 'original-call', 'content': content})
    view = viewer.build_view(run, jsonl(tmp_path / 'records.jsonl', [row, row]))
    assert len(view['history']) == 2
    assert [r['status'] for r in view['history']] == ['error', 'error']
    assert view['history'][0]['error_codes'] == ['APP_CALL_FAILED']
    assert len(view['calls']) == 2


def test_unknown_envelope_does_not_infer_success_from_false_is_error(saved, tmp_path):
    run, trace, session = saved
    jsonl(trace / 'tools.jsonl', [event(session, 1, 'tool/result', {'message': {'content': [
        {'type': 'tool-result', 'toolCallId': 'call', 'content': 'not JSON', 'isError': False}]}})])
    view = viewer.build_view(run, jsonl(tmp_path / 'records.jsonl', [record(session)]))
    assert view['sessions'][session][0]['status'] == 'unknown'


def test_business_state_does_not_supply_tool_envelope_status():
    result = viewer._envelope({'status': 'unrecognized', 'data': {'status': 'success'}}, False)
    assert result['status'] == 'unknown'


@pytest.mark.parametrize('payload, expected', [
    ({'status': 'success', 'data': {'order': {'status': 'cancelled'}}}, 'success'),
    ({'status': 'stale_observation', 'error': {'code': 'STALE_UI'},
      'data': {'recovery': {'status': 'success'}}}, 'stale_observation'),
])
def test_outer_native_status_is_not_replaced_by_business_or_recovery_status(payload, expected):
    assert viewer._envelope(payload, False)['status'] == expected


def test_string_tool_message_uses_source_call_id_and_nested_args_are_safe(saved, tmp_path):
    run, trace, session = saved
    jsonl(trace / 'tools.jsonl', [
        event(session, 1, 'tool/call', {'callId': 'actual-call', 'name': 'os_call',
            'arguments': json.dumps({'capability_id': 'app.shopping.cart.add.v1',
                'arguments': {'sku': 'pack_navy_20', 'quantity': 1, 'text': 'FREE_TEXT_PRIVATE_SENTINEL'}})}),
        event(session, 2, 'tool/result', {'message': {'source': {'callId': 'actual-call'},
            'content': json.dumps({'status': 'success', 'data': {'quantity': 1}})}}),
    ])
    view = viewer.build_view(run, jsonl(tmp_path / 'records.jsonl', [record(session)]))
    timeline = view['sessions'][session]
    assert timeline[1]['call'] == 'actual-call' and timeline[1]['tool'] == 'os_call'
    assert 'pack_navy_20' in timeline[0]['detail'] and 'quantity' in timeline[0]['detail']
    assert 'FREE_TEXT_PRIVATE_SENTINEL' not in viewer.render_html(view)


def test_argument_summary_keeps_json_scalar_types_and_redacts_protected_fields():
    privacy = viewer.Privacy()
    value = {'quantity': 1, 'enabled': True, 'x': 12.5, 'sku': 'pack_navy_20',
             'arguments': {'quantity': 2, 'personal_profile': {'private_number': 12345}}}
    summary = json.loads(privacy.arguments(value))
    assert type(summary['quantity']) is int and summary['quantity'] == 1
    assert type(summary['enabled']) is bool and summary['enabled'] is True
    assert type(summary['x']) is float and summary['x'] == 12.5
    assert summary['sku'] == 'pack_navy_20'
    assert type(summary['arguments']['quantity']) is int
    assert '12345' not in json.dumps(summary)


def test_pipeline_and_raw_records_have_same_scope_and_source_checks(saved, tmp_path):
    run, _, session = saved
    good, failed = record(session), record(session, assistant=None, returned_reasoning=None)
    failed['source'] = {**failed['source'], 'call_id': 'failed-call', 'component': 'routing'}
    failed['status'] = {'http_status': 401, 'parse_status': 'partial'}
    raw = viewer.build_view(run, jsonl(tmp_path / 'raw.jsonl', [good, failed]))
    pipeline = viewer.build_view(run, jsonl(tmp_path / 'pipeline.jsonl', [
        {'protocol': 'osnative.pipeline_record.v1', 'record': row,
         'native_example': {'prompt': 'PIPELINE_PROMPT_PRIVATE_SENTINEL'}} for row in [good, failed]]))
    assert raw['calls'] == pipeline['calls']
    assert [row['association'] for row in raw['calls']] == ['matched', 'unmatched']
    assert raw['calls'][1]['http'] == 401
    assert raw['calls'][1]['component'] == 'routing'
    good['raw']['response']['body'] += 'tampered'
    bad = viewer.build_view(run, jsonl(tmp_path / 'tampered.jsonl', [good]))
    assert bad['calls'][0]['association'] == 'unverified'


def test_privacy_html_escaping_and_only_ordinary_assistant_text(saved, tmp_path):
    run, trace, session = saved
    row = record(session)
    row['request']['messages'].append({'role': 'tool', 'content': json.dumps({
        'data': {'personal_profile': {'name': 'PRIVATE_PROFILE_NAME', 'api_key': 'PRIVATE_AUTH_KEY'}}})})
    row['assistant']['content'] = '<think>EMBEDDED_PRIVATE_REASONING</think>The task is done. <img src=x onerror=alert(1)> PRIVATE_PROFILE_NAME PRIVATE_AUTH_KEY'
    jsonl(trace / 'model.jsonl', [event(session, 8, 'assistant/message', {'message': {
        'content': [{'type': 'reasoning', 'text': 'SESSION_PRIVATE_REASONING'},
                    {'type': 'text', 'text': row['assistant']['content']}]}})])
    jsonl(trace / 'tools.jsonl', [event(session, 2, 'tool/call', {
        'callId': 'call', 'name': 'os_call', 'arguments': json.dumps({
            'tool_name': 'shopping.cart.add', 'quantity': 1, 'text': 'FREE_TEXT_PRIVATE_SENTINEL',
            'personal_profile': 'PRIVATE_PROFILE_NAME', 'authorization': 'PRIVATE_AUTH_KEY'})})])
    html = viewer.render_html(viewer.build_view(run, jsonl(tmp_path / 'records.jsonl', [row])))
    assert 'The task is done.' in html
    assert '&lt;img src=x onerror=alert(1)&gt;' in html
    assert '<img' not in html and '<script' not in html
    assert "default-src 'none'" in html
    for sentinel in ('PRIVATE_PROFILE_NAME', 'PRIVATE_AUTH_KEY', 'PROMPT_PRIVATE_SENTINEL',
                     'FREE_TEXT_PRIVATE_SENTINEL', 'EMBEDDED_PRIVATE_REASONING', 'SESSION_PRIVATE_REASONING',
                     'REASONING_PRIVATE_SENTINEL'):
        assert sentinel not in html


def test_only_report_referenced_safe_session_paths_are_read(saved, tmp_path):
    run, trace, session = saved
    external = tmp_path / 'outside'
    jsonl(external / 'model.jsonl', [event('outside', 1, 'assistant/message', {'message': {'content': 'OUTSIDE_PRIVATE_SENTINEL'}})])
    unrelated = run / 'traces/unreferenced'
    jsonl(unrelated / 'model.jsonl', [event('unreferenced', 1, 'assistant/message', {'message': {'content': 'UNRELATED_PRIVATE_SENTINEL'}})])
    link = run / 'escaped'
    link.symlink_to(external, target_is_directory=True)
    report_path = run / 'scenes/scene/report.json'
    report = json.loads(report_path.read_text())
    report['evidence']['trajectories'].update(outside=str(external), symlink=str(link))
    write(report_path, report)
    jsonl(trace / 'model.jsonl', [event(session, 1, 'assistant/message', {'message': {'content': 'Allowed ordinary answer'}})])
    view = viewer.build_view(run, jsonl(tmp_path / 'records.jsonl', [record(session)]))
    assert set(view['sessions']) == {session}
    assert view['trace_files'] == 1 and view['notes']
    html = viewer.render_html(view)
    assert 'OUTSIDE_PRIVATE_SENTINEL' not in html and 'UNRELATED_PRIVATE_SENTINEL' not in html


def test_explicit_worker_root_allows_only_referenced_sessions(saved, tmp_path):
    run, _, session = saved
    worker_root = tmp_path / 'workers/w1/runs'
    trace = worker_root / session
    jsonl(trace / 'model.jsonl', [event(session, 1, 'assistant/message',
                                      {'message': {'content': 'Worker answer'}})])
    jsonl(worker_root / 'unreferenced/model.jsonl', [event('unreferenced', 1, 'assistant/message',
                                                         {'message': {'content': 'Unrelated'}})])
    report_path = run / 'scenes/scene/report.json'
    report = json.loads(report_path.read_text())
    report['evidence']['trajectories'] = {session: str(trace)}
    write(report_path, report)
    records = jsonl(tmp_path / 'records.jsonl', [record(session)])
    assert viewer.build_view(run, records)['sessions'] == {}
    view = viewer.build_view(run, records, trajectory_roots=[worker_root])
    assert set(view['sessions']) == {session}
    assert view['trace_files'] == 1


def test_explicit_worker_root_rejects_symlinks_and_missing_directories(saved, tmp_path):
    run, _, session = saved
    records = jsonl(tmp_path / 'records.jsonl', [record(session)])
    link = tmp_path / 'linked-root'
    link.symlink_to(run, target_is_directory=True)
    for root in (link, link / 'traces', tmp_path / 'missing'):
        with pytest.raises(ValueError):
            viewer.build_view(run, records, trajectory_roots=[root])


def test_malformed_records_are_visible_without_echoing_material(saved, tmp_path):
    run, _, session = saved
    row = record(session)
    row['source']['api_format'] = {'invalid': 'UNKNOWN_PRIVATE_SENTINEL'}
    path = jsonl(tmp_path / 'records.jsonl', [row, None])
    path.write_bytes(path.read_bytes() + b'invalid JSON PRIVATE_BAD_RECORD\n\n')
    view = viewer.build_view(run, path)
    assert len(view['calls']) == 4
    assert view['calls'][0]['association'] == 'unverified'
    assert sum(row['valid'] for row in view['calls']) == 1
    html = viewer.render_html(view)
    assert 'UNKNOWN_PRIVATE_SENTINEL' not in html and 'PRIVATE_BAD_RECORD' not in html


def test_cli_creates_private_html_refuses_overwrite_and_preserves_inputs(saved, tmp_path, capsys):
    run, trace, session = saved
    jsonl(trace / 'tools.jsonl', [event(session, 1, 'tool/call', {'name': 'os_get_time', 'callId': 'call', 'arguments': '{}'})])
    records = jsonl(tmp_path / 'records.jsonl', [record(session)])
    paths = list(run.rglob('*')) + [records]
    before = {path: path.read_bytes() for path in paths if path.is_file()}
    output = tmp_path / 'viewer.html'
    assert viewer.main(['--run', str(run), '--records', str(records), '--output', str(output)]) == 0
    assert stat.S_IMODE(output.stat().st_mode) == 0o600
    old = output.read_bytes()
    with pytest.raises(SystemExit) as error:
        viewer.main(['--run', str(run), '--records', str(records), '--output', str(output)])
    assert error.value.code == 2
    assert output.read_bytes() == old
    assert all(path.read_bytes() == value for path, value in before.items())
    assert 'PROMPT_PRIVATE_SENTINEL' not in capsys.readouterr().out


def io_record(session, call, started, *, component='agent', request=None, assistant=None):
    row = record(session)
    row['source'].update(call_id=call, attempt_id='attempt-' + call, started_at=started, component=component)
    if request is not None:
        row['request'] = request
    if assistant is not None:
        row['assistant'] = assistant
        row['response'] = {'choices': [{'message': assistant}]}
    for field in ('request', 'response'):
        body = json.dumps(row[field])
        row['raw'][field] = {'encoding': 'utf-8', 'body': body}
        row['source'][field + '_sha256'] = hashlib.sha256(body.encode()).hexdigest()
    return row


def test_model_io_orders_attempts_by_timestamp_and_keeps_failed_unmatched_components(saved, tmp_path):
    run, _, session = saved
    failed = io_record(session, 'failure', '2026-10-08T09:00:01Z')
    failed.update(assistant=None, response={'error': {'code': 'fixture_failure'}},
                  status={'http_status': 500, 'parse_status': 'partial', 'capture_complete': False})
    rows = [io_record(session, 'third', '2026-10-08T09:00:02Z'),
            io_record(session, 'auxiliary', '2026-10-08T09:00:00.500Z', component='memory'),
            io_record(session, 'call-1', '2026-10-08T10:00:00+01:00'),
            io_record(session, 'unknown-time', '2026-10-08T09:00:00'), failed, None]
    view = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', rows), model_io=True)
    groups = view['model_io']
    assert [group['component'] for group in groups] == ['agent', 'memory', 'unknown']
    assert [attempt['line'] for attempt in groups[0]['attempts']] == [3, 5, 1, 4]
    assert sum(len(group['attempts']) for group in groups) == len(rows)
    assert groups[0]['attempts'][1]['status']['http_status'] == 500
    assert groups[0]['attempts'][1]['association'] == 'unmatched'
    assert groups[0]['attempts'][-1]['next_attempt'] is None
    assert groups[-1]['attempts'][0]['parseable'] is False


def test_model_io_parallel_tools_link_to_original_next_messages_without_flattening(saved, tmp_path):
    run, _, session = saved
    assistant = {'role': 'assistant', 'content': None, 'reasoning_content': 'first returned thought',
                 'tool_calls': [{'id': call, 'type': 'function', 'function': {
                     'name': 'os_call', 'arguments': '{}'}} for call in ('add', 'get')]}
    add = {'role': 'tool', 'tool_call_id': 'add', 'content': json.dumps({'status': 'success', 'data': {
        'quantity': [1], 'status': ['committed'], 'sku': ['pack_navy_20']}})}
    get = {'role': 'tool', 'tool_call_id': 'get', 'content': [{'type': 'text', 'text': json.dumps({
        'status': 'success', 'data': {'item_count': [1], 'total_minor': [4800],
                                    'items': [{'sku': ['pack_navy_20'], 'quantity': [1]}]}})}]}
    first = io_record(session, 'first', '2026-10-08T09:00:00Z', assistant=assistant)
    second = io_record(session, 'second', '2026-10-08T09:00:01Z', request={
        'messages': [{'role': 'user', 'content': 'original user task'}, assistant, get, add],
        'tools': [{'type': 'function', 'function': {'name': 'os_call'}}]})
    auxiliary = io_record(session, 'auxiliary', '2026-10-08T09:00:00.500Z', component='memory',
                          request={'messages': [add], 'tools': []})
    view = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [second, auxiliary, first]), model_io=True)
    attempt = view['model_io'][0]['attempts'][0]
    assert attempt['next_attempt']['line'] == 1
    assert attempt['next_attempt']['request'] == second['request']
    assert [link['call_id'] for link in attempt['tool_results']] == ['add', 'get']
    assert all(link['status'] == 'observed_in_later_request' for link in attempt['tool_results'])
    assert [link['matches'][0]['message'] for link in attempt['tool_results']] == [add, get]
    assert all(link['matches'][0]['line'] == 1 for link in attempt['tool_results'])
    assert json.loads(attempt['tool_results'][0]['matches'][0]['message']['content'])['data']['quantity'] == [1]


def test_model_io_keeps_complete_reasoning_request_history_and_html_escapes(saved, tmp_path):
    run, _, session = saved
    reasoning = 'RETURNED_FULL_REASONING_' + ('完整原值<&>' * 500) + '<script>alert(1)</script>'
    assistant = {'role': 'assistant', 'content': 'ordinary answer', 'reasoning_content': reasoning}
    first = io_record(session, 'first', '2026-10-08T09:00:00Z', assistant=assistant)
    first['returned_reasoning'] = {'chat_fields': {'reasoning_content': reasoning}}
    following = io_record(session, 'second', '2026-10-08T09:00:01Z', request={
        'messages': [{'role': 'system', 'content': 'FULL_PROMPT_WITH_PROFILE'}, assistant], 'tools': []})
    path = jsonl(tmp_path / 'io.jsonl', [following, first])
    detail = viewer.build_view(run, path, model_io=True)
    attempt = detail['model_io'][0]['attempts'][0]
    assert attempt['assistant']['reasoning_content'] == reasoning
    assert attempt['returned_reasoning']['chat_fields']['reasoning_content'] == reasoning
    assert attempt['next_attempt']['request']['messages'][1]['reasoning_content'] == reasoning
    html = viewer.render_html(detail)
    assert viewer.escape(reasoning, quote=True) in html
    assert 'FULL_PROMPT_WITH_PROFILE' in html and '&lt;script&gt;alert(1)&lt;/script&gt;' in html
    assert '<script' not in html and '<img' not in html
    summary = viewer.render_html(viewer.build_view(run, path))
    assert 'FULL_PROMPT_WITH_PROFILE' not in summary and 'RETURNED_FULL_REASONING_' not in summary


def test_model_io_responses_keeps_instructions_native_outputs_and_reply(saved, tmp_path):
    run, _, session = saved
    outputs = [{'type': 'reasoning', 'summary': [{'type': 'summary_text', 'text': 'provider summary'}],
                'encrypted_content': 'opaque-provider-value'},
               {'type': 'function_call', 'call_id': 'native-call', 'name': 'os_call', 'arguments': '{}'}]
    first = io_record(session, 'responses-first', '2026-10-08T09:00:00Z',
                      request={'instructions': 'original instructions', 'input': 'original user input',
                               'tools': [{'type': 'function', 'name': 'os_call'}]})
    first['source']['api_format'] = 'responses'
    first.update(assistant=outputs, response={'output': outputs})
    reply = {'type': 'function_call_output', 'call_id': 'native-call',
             'output': json.dumps({'status': 'success', 'data': {'quantity': [1]}})}
    second = io_record(session, 'responses-second', '2026-10-08T09:00:01Z',
                       request={'instructions': 'unchanged instructions', 'input': [*outputs, reply], 'tools': []})
    second['source']['api_format'] = 'responses'
    view = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [second, first]), model_io=True)
    attempt = view['model_io'][0]['attempts'][0]
    assert attempt['request'] == first['request'] and attempt['assistant'] == outputs
    assert attempt['response'] == {'output': outputs}
    assert attempt['tool_results'][0]['matches'][0]['message'] == reply
    assert 'original instructions' in viewer.render_html(view)


def test_model_io_preserves_retries_and_marks_duplicate_call_id_ambiguity(saved, tmp_path):
    run, _, session = saved
    assistant = {'role': 'assistant', 'tool_calls': [{'id': 'reused-id', 'type': 'function',
                 'function': {'name': 'os_call', 'arguments': '{}'}}]}
    first = io_record(session, 'same-http-call', '2026-10-08T09:00:00Z', assistant=assistant)
    first['status']['http_status'] = 500
    retry = io_record(session, 'same-http-call', '2026-10-08T09:00:01Z', assistant=assistant)
    retry['source']['attempt_id'] = 'retry-attempt'
    next_row = io_record(session, 'next', '2026-10-08T09:00:02Z', request={'messages': [
        {'role': 'tool', 'tool_call_id': 'reused-id', 'content': {'status': 'success'}}]})
    attempts = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [retry, next_row, first]),
                                 model_io=True)['model_io'][0]['attempts']
    assert len(attempts) == 3
    assert [row['source']['attempt_id'] for row in attempts[:2]] == ['attempt-same-http-call', 'retry-attempt']
    assert [row['tool_results'][0]['status'] for row in attempts[:2]] == ['ambiguous_call_id', 'ambiguous_call_id']


def test_model_io_cli_is_private_no_overwrite_no_extra_private_files_no_terminal_content(saved, tmp_path, capsys, monkeypatch):
    run, _, session = saved
    records = jsonl(tmp_path / 'io.jsonl', [io_record(session, 'call-1', '2026-10-08T09:00:00Z')])
    before = records.read_bytes()
    original_open = type(records).open

    def guarded_open(path, *args, **kwargs):
        assert path.name not in ('.env', 'agent-client.token', 'request.headers')
        return original_open(path, *args, **kwargs)

    monkeypatch.setattr(type(records), 'open', guarded_open)
    output = tmp_path / 'complete.html'
    arguments = ['--run', str(run), '--records', str(records), '--output', str(output), '--model-io']
    assert viewer.main(arguments) == 0
    assert stat.S_IMODE(output.stat().st_mode) == 0o600
    html = output.read_text()
    assert '完整记录模式' in html and 'PROMPT_PRIVATE_SENTINEL' in html and 'REASONING_PRIVATE_SENTINEL' in html
    with pytest.raises(SystemExit) as error:
        viewer.main(arguments)
    assert error.value.code == 2 and output.read_text() == html and records.read_bytes() == before
    terminal = capsys.readouterr()
    assert 'PROMPT_PRIVATE_SENTINEL' not in terminal.out + terminal.err
    assert 'REASONING_PRIVATE_SENTINEL' not in terminal.out + terminal.err


def test_summary_redacts_protected_numeric_values_even_in_other_arguments():
    privacy = viewer.Privacy()
    privacy.collect({'profile': {'number': 17700123456}})
    value = json.loads(privacy.arguments({'quantity': 17700123456, 'unknown_number': 17700123456,
                                         'ordinary_quantity': 2, 'x': 12.5}))
    assert value['quantity'] == '[redacted]' and value['unknown_number'] == '[redacted]'
    assert value['ordinary_quantity'] == 2 and value['x'] == 12.5


def test_cli_path_runtime_error_has_generic_message_without_traceback(saved, tmp_path, monkeypatch, capsys):
    run, _, session = saved
    records = jsonl(tmp_path / 'io.jsonl', [record(session)])

    def fail(*args, **kwargs):
        raise RuntimeError('PRIVATE_PATH_FAILURE')

    monkeypatch.setattr(viewer, 'build_view', fail)
    with pytest.raises(SystemExit) as error:
        viewer.main(['--run', str(run), '--records', str(records), '--output', str(tmp_path / 'new.html')])
    assert error.value.code == 2
    terminal = capsys.readouterr()
    assert 'cannot create trajectory viewer' in terminal.err
    assert 'PRIVATE_PATH_FAILURE' not in terminal.err and 'Traceback' not in terminal.err


def test_reading_inputs_show_actual_context_growth_roles_and_folded_tools(saved, tmp_path):
    run, _, session = saved
    initial = [{'role': 'user', 'content': text} for text in [
        'rules ' * 300, 'task-store ' * 300, 'Android state', 'actual requested task',
        'rules snapshot ' * 300, 'skill summary ' * 300]]
    assistant = {'role': 'assistant', 'content': None, 'reasoning_content': 'actual first reasoning',
                 'tool_calls': [{'id': call, 'type': 'function', 'function': {'name': 'os_call', 'arguments': '{}'}}
                                for call in ('a', 'b')]}
    replies = [{'role': 'tool', 'tool_call_id': call, 'content': json.dumps({'status': 'success'})}
               for call in ('a', 'b')]
    second_messages = [*initial, assistant, *replies]
    third_messages = [*second_messages, {'role': 'assistant', 'content': 'second output'},
                      {'role': 'tool', 'tool_call_id': 'c', 'content': {'status': 'success'}}]
    tools = [{'type': 'function', 'function': {'name': 'tool_' + str(index)}} for index in range(39)]
    rows = [io_record(session, 'first', '2026-10-08T09:00:00Z',
                      request={'messages': initial, 'tools': tools}, assistant=assistant),
            io_record(session, 'second', '2026-10-08T09:00:01Z', request={'messages': second_messages, 'tools': tools}),
            io_record(session, 'third', '2026-10-08T09:00:02Z', request={'messages': third_messages, 'tools': tools})]
    attempts = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', rows), model_io=True)['model_io'][0]['attempts']
    first, second, third = [viewer._input_card(attempt) for attempt in attempts]
    assert '初始上下文 · 6 条输入消息' in first
    assert 'user 角色上下文' in first and '人类发言' in first
    assert '消息 4 · user 角色上下文' in first and '人类任务' not in first
    assert '<details class="tool-declarations"><summary>工具声明 · 39 项' in first
    assert '9 条输入消息 = 保留历史 6 条 + 新增 3 条' in second
    assert '<details class="retained-history"><summary>保留历史：6 条消息' in second
    assert '<details class="message-card environment" open><summary>消息 8 · 环境反馈' in second
    assert '11 条输入消息 = 保留历史 9 条 + 新增 2 条' in third
    assert attempts[1]['previous_attempt']['request'] == rows[0]['request']
    assert all(attempt['request'] == row['request'] for attempt, row in zip(attempts, rows))


def test_reading_thought_prefers_complete_assistant_text_without_repeating_stream(saved, tmp_path):
    run, _, session = saved
    thought = 'FULL_CURRENT_THOUGHT\n' + '原文<&>"\n' * 1200
    row = io_record(session, 'first', '2026-10-08T09:00:00Z',
                    assistant={'role': 'assistant', 'content': 'actual output', 'reasoning_content': thought})
    row['returned_reasoning'] = {'chat_fields': {'reasoning_content': thought},
                                'stream_events': [{'data': {'choices': [{'delta': {'reasoning_content': thought}}]}}]}
    attempt = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [row]), model_io=True)['model_io'][0]['attempts'][0]
    card = viewer._thought_card(attempt)
    assert viewer.escape(thought, quote=True) in card
    assert card.count('FULL_CURRENT_THOUGHT') == 1
    assert 'assistant.reasoning_content 原文' in card and 'stream_events' not in card
    assert '<script' not in card
    assert attempt['assistant']['reasoning_content'] == thought


def test_reading_actions_and_environment_keep_decoded_copy_arrays_and_actual_units(saved, tmp_path):
    run, _, session = saved
    arguments = '{"app_id": "shopping", "quantity": [1], "sku": "pack_navy_20"}'
    assistant = {'role': 'assistant', 'content': None, 'reasoning_content': 'request the actual cart',
                 'tool_calls': [{'id': 'cart', 'type': 'function', 'function': {'name': 'cart.get', 'arguments': arguments}}]}
    body = {'status': 'success', 'data': {'item_count': [1], 'total_minor': [4800],
                                        'status': ['committed'], 'items': [{'quantity': [1], 'sku': ['pack_navy_20']}]}}
    reply = {'role': 'tool', 'tool_call_id': 'cart', 'content': json.dumps(body)}
    first = io_record(session, 'first', '2026-10-08T09:00:00Z', assistant=assistant)
    second = io_record(session, 'second', '2026-10-08T09:00:01Z', request={'messages': [assistant, reply], 'tools': []})
    attempt = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [first, second]), model_io=True)['model_io'][0]['attempts'][0]
    output, feedback = viewer._output_card(attempt), viewer._feedback_card(attempt)
    assert '动作 1 · cart.get' in output and 'JSON 解码副本；原始参数字符串未改变' in output
    assert json.loads(unescape(re.search(r'<pre>(.*?)</pre>', output, re.S).group(1)))['quantity'] == [1]
    assert '内层状态：success' in feedback and 'item_count=[1]' in feedback and 'total_minor=[4800]' in feedback
    assert 'status=[&quot;committed&quot;]' in feedback and 'items 条目数=1' in feedback
    assert 'USD' not in feedback and '48.00' not in feedback
    assert '不是本轮助手生成的 completion' in feedback
    assert json.loads(unescape(re.search(r'<pre>(.*?)</pre>', feedback, re.S).group(1))) == body
    assert attempt['tool_calls'][0]['call']['function']['arguments'] == arguments
    assert attempt['tool_results'][0]['matches'][0]['message'] == reply


def test_reading_sft_maps_native_fields_and_excludes_environment_from_current_completion(saved, tmp_path):
    run, _, session = saved
    assistant = {'role': 'assistant', 'content': 'actual text', 'reasoning_content': 'actual reasoning',
                 'tool_calls': [{'id': 'call', 'type': 'function', 'function': {'name': 'os_call', 'arguments': '{}'}}]}
    request = {'messages': [{'role': 'user', 'content': 'context'},
                            {'role': 'tool', 'tool_call_id': 'older-call', 'content': 'environment history'}],
               'tools': [{'type': 'function', 'function': {'name': 'os_call'}}]}
    row = io_record(session, 'first', '2026-10-08T09:00:00Z', request=request, assistant=assistant)
    view = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [row]), model_io=True)
    attempt = view['model_io'][0]['attempts'][0]
    card = viewer._sft_card(attempt)
    native = json.loads(unescape(re.search(r'<pre>(.*?)</pre>', card, re.S).group(1)))
    assert native == {'prompt': request['messages'], 'completion': [assistant], 'tools': request['tools']}
    assert native['completion'][0]['reasoning_content'] == 'actual reasoning'
    assert 'environment history' not in json.dumps(native['completion'])
    html = viewer.render_html(view)
    assert 'records.jsonl 顶层是归档封装' in html and 'native_example 已具备结构化 prompt / completion / tools' in html
    assert 'tokenizer 和 loss mask' in html


def test_reading_responses_labels_summary_and_opaque_reasoning_without_chat_conversion(saved, tmp_path):
    run, _, session = saved
    outputs = [{'type': 'reasoning', 'summary': [{'type': 'summary_text', 'text': 'actual provider summary'}],
                'encrypted_content': 'opaque actual ciphertext'},
               {'type': 'message', 'role': 'assistant', 'content': [{'type': 'output_text', 'text': 'actual native answer'}]}]
    row = io_record(session, 'first', '2026-10-08T09:00:00Z',
                    request={'instructions': 'native instruction', 'input': 'native input', 'tools': []})
    row['source']['api_format'] = 'responses'
    row.update(assistant=outputs, response={'output': outputs}, returned_reasoning={'response_items': outputs[:1]})
    attempt = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [row]), model_io=True)['model_io'][0]['attempts'][0]
    thought, output, sft = viewer._thought_card(attempt), viewer._output_card(attempt), viewer._sft_card(attempt)
    assert 'actual provider summary' in thought and '不等同于完整思维原文' in thought
    assert '不透明加密材料' in thought and 'opaque actual ciphertext' not in thought
    assert 'actual native answer' in output
    native = json.loads(unescape(re.search(r'<pre>(.*?)</pre>', sft, re.S).group(1)))
    assert native == {**row['request'], 'output': outputs}
    assert 'prompt' not in native and 'completion' not in native
    assert viewer._input_card(attempt).count('native input') == 1


def test_reading_failed_attempt_missing_thought_and_auxiliary_remain_visible(saved, tmp_path):
    run, _, session = saved
    failed = io_record(session, 'failed', '2026-10-08T09:00:00Z')
    failed.update(assistant=None, returned_reasoning=None, response={'error': {'code': 'fixture_error'}},
                  status={'http_status': 500, 'parse_status': 'partial', 'capture_complete': False})
    auxiliary = io_record(session, 'memory', '2026-10-08T09:00:01Z', component='memory')
    view = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [failed, auxiliary, None]), model_io=True)
    html = viewer.render_html(view)
    assert sum(len(group['attempts']) for group in view['model_io']) == 3
    assert '第 1 轮 · 无工具动作 · HTTP 500' in html
    assert '没有可读的服务返回思维字段' in html and '未保存可解析的 assistant 输出' in html
    assert '<details class="auxiliary"><summary>辅助组件：memory · 1 条记录' in html
    assert '这一原记录行无法解析，仍保留占位' in html and 'fixture_error' in html
    assert '未观察到可确定时序的后继请求' in html


def test_reading_large_context_feedback_and_source_default_to_compact_views(saved, tmp_path):
    run, _, session = saved
    products = [{'sku': ['sku_' + str(index)], 'name': ['actual product ' + str(index)]} for index in range(80)]
    reply_body = {'status': 'success', 'data': {'count': [80], 'products': products}}
    reply = {'role': 'tool', 'tool_call_id': 'search', 'content': json.dumps(reply_body)}
    request = {'messages': [{'role': 'user', 'content': 'machine task-store ' * 40},
                            {'role': 'user', 'content': 'short actual task'}, reply], 'tools': []}
    row = io_record(session, 'first', '2026-10-08T09:00:00Z', request=request)
    view = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [row]), model_io=True)
    attempt = view['model_io'][0]['attempts'][0]
    card = viewer._input_card(attempt)
    assert '<details class="message-card"><summary>消息 1 · user 角色上下文' in card
    assert '<details class="message-card" open><summary>消息 2 · user 角色上下文' in card
    assert '<details class="message-card environment" open><summary>消息 3 · 环境反馈' in card
    assert '内层状态：success' in card and 'count=[80]' in card and 'products 条目数=80' in card
    assert '<details><summary>完整环境反馈正文</summary><div class="message-body">' in card
    assert json.loads(unescape(re.search(r'<pre>(.*?)</pre>', card, re.S).group(1))) == reply_body
    html = viewer.render_html(view)
    assert '.message-body{max-height:240px;overflow:auto' in html
    assert '<details class="attempt-meta"><summary>来源信息 · 原记录行 1' in html
    assert '<details><summary>已保存字段与训练适配要求</summary>' in html
    assert '历史思维与回答属于 prompt 上下文' in html
    assert 'sku_79' in html and attempt['request'] == request


def test_reading_non_list_response_summary_keeps_its_label(saved, tmp_path):
    run, _, session = saved
    row = io_record(session, 'first', '2026-10-08T09:00:00Z')
    row.update(assistant=[{'type': 'reasoning', 'summary': {'text': 'actual unusual summary'}}],
               returned_reasoning=None)
    attempt = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [row]), model_io=True)['model_io'][0]['attempts'][0]
    thought = viewer._thought_card(attempt)
    assert '服务提供的思维摘要（summary）；不等同于完整思维原文' in thought
    assert 'actual unusual summary' in thought


def test_reading_absent_chat_tools_matches_native_example_empty_list_without_changing_request(saved, tmp_path):
    run, _, session = saved
    request = {'messages': [{'role': 'user', 'content': 'auxiliary context'}]}
    row = io_record(session, 'memory', '2026-10-08T09:00:00Z', component='memory', request=request)
    attempt = viewer.build_view(run, jsonl(tmp_path / 'io.jsonl', [row]), model_io=True)['model_io'][0]['attempts'][0]
    assert '工具声明 · 0 项' in viewer._input_card(attempt)
    fields = json.loads(unescape(re.search(r'<pre>(.*?)</pre>', viewer._sft_card(attempt), re.S).group(1)))
    assert fields['tools'] == []
    assert attempt['request'] == request and 'tools' not in attempt['request']
