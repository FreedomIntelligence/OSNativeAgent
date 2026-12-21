import base64
import hashlib
import json
from pathlib import Path
import shutil
import stat
import subprocess
import sys

import pytest

from osnativeworld.training_export import export_training


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False).encode()


def write_rows(path, rows):
    path.write_bytes(b''.join(json_bytes(row) + b'\n' for row in rows))


def read_rows(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def chat_response(text='完成', *, finish='stop'):
    return {'id': 'response-1', 'object': 'chat.completion', 'model': 'fixture-model',
            'choices': [{'index': 0, 'message': {'role': 'assistant', 'content': text}, 'finish_reason': finish}]}


def archive_call(root, *, call_id='call-one', component='agent', attempts=None,
                 finish='stop', exhausted=True, api_format='chat_completions', request=None):
    call = root / '2026-10-08' / call_id
    call.mkdir(parents=True)
    base = {'protocol': 'osnative.training.v1', 'call_id': call_id, 'component': component,
            'session_id': 'osa_session', 'provider': 'fixture', 'request_model': 'fixture-model'}
    rows = [{**base, 'event': 'model_call_started', 'recorded_at': '2026-10-08T01:00:00Z'}]
    if request is None:
        request = {'model': 'fixture-model', 'messages': [{'role': 'user', 'content': '取消约车'}],
                   'tools': [{'type': 'function', 'function': {'name': 'cancel', 'parameters': {'type': 'object'}}}]}
    if attempts is None:
        attempts = [{'status': 200, 'body': json_bytes(chat_response())}]
    for index, spec in enumerate(attempts, 1):
        attempt_id = f'attempt-{index}'
        attempt = call / attempt_id
        attempt.mkdir()
        request_body = spec.get('request_body', json_bytes(request))
        attempt_base = {**base, 'attempt_id': attempt_id, 'attempt': index,
                        'api_format': api_format, 'request_sha256': hashlib.sha256(request_body).hexdigest()}
        rows.append({**attempt_base, 'event': 'http_started'})
        events = [{**attempt_base, 'event': 'request_started', 'method': 'POST'},
                  {'event': 'request_saved', 'bytes': len(request_body)}]
        (attempt / 'request.body').write_bytes(request_body)
        if spec.get('transport_failed'):
            rows.append({**attempt_base, 'event': 'http_failed', 'error_type': 'TypeError'})
            events.append({'event': 'transport_failed'})
        else:
            rows.append({**attempt_base, 'event': 'http_headers', 'http_status': spec['status']})
            events.append({'event': 'response_headers', 'status': spec['status'],
                           'content_type': spec.get('content_type', 'application/json')})
            (attempt / 'response.body').write_bytes(spec['body'])
            events.append({'event': spec.get('terminal', 'response_complete'),
                           'capture_complete': spec.get('capture_complete', True), 'bytes': len(spec['body'])})
        write_rows(attempt / 'events.jsonl', events)
    rows.append({**base, 'event': 'model_call_finished', 'recorded_at': '2026-10-08T01:01:00Z',
                 'stream_exhausted': exhausted, 'finish': {'kind': finish}, 'http_attempts': len(attempts),
                 'usage': None, 'usage_evidence': {'complete': False, 'issues': ['missing_inputTokens']}})
    write_rows(call / 'call.jsonl', rows)
    return call


def run_export(tmp_path, **kwargs):
    root = tmp_path / 'archive'
    call = archive_call(root, **kwargs)
    output = tmp_path / 'output'
    manifest = export_training(root, output)
    return call, output, manifest


def raw_bytes(record, name):
    raw = record['raw'][name]
    if raw is None:
        return None
    return raw['body'].encode('utf-8') if raw['encoding'] == 'utf-8' else base64.b64decode(raw['body'])


def assert_retained(output, manifest, *, records=1, issue=None):
    rows = read_rows(output / 'raw_steps.jsonl')
    assert manifest['records'] == records
    assert len(rows) == records
    assert manifest['filtered_records'] == 0
    assert manifest['components'] == 'all'
    assert manifest['http_attempts'] == 'all'
    assert all(row['protocol'] == 'osnative.raw_step.v2' for row in rows)
    assert 'accepted' not in manifest and 'rejected' not in manifest
    assert not (output / 'rejected.jsonl').exists()
    if issue is not None:
        assert any(issue in row['status']['issues'] for row in rows)
        assert manifest['issue_counts'][issue] >= 1
        assert any(issue in row['issues'] for row in read_rows(output / 'issues.jsonl'))
    return rows


def test_preserves_original_request_response_logs_and_source_hashes(tmp_path):
    request = {'model': 'fixture-model', 'messages': [
        {'role': 'system', 'content': '真实系统提示'},
        {'role': 'user', 'content': [{'type': 'image_url', 'image_url': {'url': 'https://invalid.example/image.png'}}]},
        {'role': 'assistant', 'tool_calls': [{'id': 'earlier', 'type': 'function',
                                            'function': {'name': 'lookup', 'arguments': '{}'}}]},
        {'role': 'tool', 'tool_call_id': 'earlier', 'content': '实际工具结果'},
    ], 'tools': [{'type': 'function', 'function': {'name': 'cancel'}}], 'temperature': 0.3}
    call, output, manifest = run_export(tmp_path, request=request)
    record = assert_retained(output, manifest)[0]
    assert record['request'] == request
    assert record['response'] == chat_response()
    assert record['assistant'] == chat_response()['choices'][0]['message']
    assert record['source']['api_format'] == 'chat_completions'
    assert record['source']['started_at'] == '2026-10-08T01:00:00Z'
    assert record['source']['finished_at'] == '2026-10-08T01:01:00Z'
    assert record['status']['parse_status'] == 'parsed'
    assert record['usage'] == {'response': None, 'logical_call': None}
    assert manifest['parse_status'] == {'parsed': 1, 'partial': 0, 'unparsed': 0}
    for name, relative in {'request': 'attempt-1/request.body', 'response': 'attempt-1/response.body',
                           'call_log': 'call.jsonl', 'attempt_log': 'attempt-1/events.jsonl'}.items():
        original = (call / relative).read_bytes()
        assert raw_bytes(record, name) == original
        source_path = (call / relative).relative_to(tmp_path / 'archive').as_posix()
        assert record['source']['files'][source_path] == hashlib.sha256(original).hexdigest()
        assert manifest['source_files'][source_path] == hashlib.sha256(original).hexdigest()
    assert record['source']['request_sha256'] == hashlib.sha256(raw_bytes(record, 'request')).hexdigest()
    assert record['source']['response_sha256'] == hashlib.sha256(raw_bytes(record, 'response')).hexdigest()
    assert len(manifest['source_files']) == 4
    assert stat.S_IMODE(output.stat().st_mode) == 0o700
    assert all(stat.S_IMODE(path.stat().st_mode) == 0o600 for path in output.iterdir())


def test_every_http_and_transport_retry_is_preserved_without_borrowing_final_response(tmp_path):
    response1 = b'{"error":"retry private details"}'
    response3 = json_bytes(chat_response('final'))
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 429, 'body': response1}, {'transport_failed': True},
        {'status': 200, 'body': response3, 'request_body': b'{"messages":[{"role":"user","content":"retry request"}]}'}])
    records = assert_retained(output, manifest, records=3)
    assert [row['source']['attempt_id'] for row in records] == ['attempt-1', 'attempt-2', 'attempt-3']
    assert raw_bytes(records[0], 'response') == response1
    assert records[0]['response'] == {'error': 'retry private details'}
    assert records[0]['assistant'] is None
    assert 'http_error' in records[0]['status']['issues']
    assert raw_bytes(records[1], 'response') is None
    assert records[1]['response'] is None and records[1]['assistant'] is None
    assert 'transport_failed' in records[1]['status']['issues']
    assert raw_bytes(records[2], 'response') == response3
    assert records[2]['assistant']['content'] == 'final'
    assert records[2]['request']['messages'][0]['content'] == 'retry request'
    assert manifest['calls'] == 1


@pytest.mark.parametrize('attempts', [
    [{'status': 200, 'body': json_bytes(chat_response('first'))},
     {'status': 200, 'body': json_bytes(chat_response('second'))}],
    [{'status': 200, 'body': json_bytes(chat_response())}, {'status': 500, 'body': b'{"error":"failed"}'}],
    [{'status': 200, 'body': json_bytes(chat_response())}, {'transport_failed': True}],
])
def test_multiple_successes_and_a_later_failed_retry_do_not_remove_any_attempt(tmp_path, attempts):
    _, output, manifest = run_export(tmp_path, attempts=attempts)
    rows = assert_retained(output, manifest, records=2)
    assert raw_bytes(rows[0], 'response') == attempts[0]['body']
    assert raw_bytes(rows[1], 'response') == attempts[1].get('body')


@pytest.mark.parametrize('spec,issue', [
    ({'status': 500, 'body': b'{"error":"PRIVATE PROMPT"}'}, 'http_error'),
    ({'status': 200, 'body': json_bytes(chat_response()), 'terminal': 'response_cancelled'}, 'response_cancelled'),
    ({'status': 200, 'body': json_bytes(chat_response()), 'terminal': 'response_error'}, 'response_error'),
    ({'status': 200, 'body': json_bytes(chat_response()), 'capture_complete': False}, 'response_capture_incomplete'),
    ({'status': 200, 'body': json_bytes(chat_response()), 'request_body': b'PRIVATE NOT JSON'}, 'invalid_request_json'),
    ({'status': 200, 'body': b'{"choices":'}, 'invalid_response_json'),
    ({'status': 200, 'body': json_bytes(chat_response(finish='length'))}, 'unsuccessful_response_finish'),
])
def test_failures_cancellation_invalid_content_and_length_are_kept_with_diagnostics(tmp_path, spec, issue):
    _, output, manifest = run_export(tmp_path, attempts=[spec])
    record = assert_retained(output, manifest, issue=issue)[0]
    assert raw_bytes(record, 'response') == spec['body']
    if 'request_body' in spec:
        assert raw_bytes(record, 'request') == spec['request_body']
    diagnostic_text = (output / 'issues.jsonl').read_text()
    assert 'PRIVATE PROMPT' not in diagnostic_text and 'PRIVATE NOT JSON' not in diagnostic_text


@pytest.mark.parametrize('finish,exhausted', [('error', True), ('aborted', True), ('length', True), ('stop', False)])
def test_logical_error_or_unexhausted_calls_keep_the_same_attempt(tmp_path, finish, exhausted):
    _, output, manifest = run_export(tmp_path, finish=finish, exhausted=exhausted)
    record = assert_retained(output, manifest)[0]
    assert record['status']['logical_finish'] == {'kind': finish}
    assert record['assistant']['content'] == '完成'
    if not exhausted:
        assert 'logical_call_not_exhausted' in record['status']['issues']


def test_crash_before_model_call_finished_preserves_the_available_material(tmp_path):
    root = tmp_path / 'archive'
    call = archive_call(root)
    write_rows(call / 'call.jsonl', read_rows(call / 'call.jsonl')[:-1])
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='logical_call_unfinished')[0]
    assert record['status']['logical_call_finished'] is False
    assert record['assistant']['content'] == '完成'


def sse(chunks, done=True):
    return b''.join(b'data: ' + json_bytes(chunk) + b'\n\n' for chunk in chunks) + (b'data: [DONE]\n\n' if done else b'')


def test_chat_sse_assembles_text_reasoning_and_fragmented_tools_while_preserving_original_wire(tmp_path):
    body = sse([
        {'id': 'response-2', 'model': 'fixture-model', 'choices': [{'index': 0, 'delta': {'role': 'assistant', 'reasoning_content': '先'}}]},
        {'choices': [{'index': 0, 'delta': {'reasoning_content': '查询', 'content': '已', 'tool_calls': [
            {'index': 0, 'id': 'call_cancel', 'type': 'function', 'function': {'name': 'cancel', 'arguments': '{"order'}}]}}]},
        {'choices': [{'index': 0, 'delta': {'content': '找到订单', 'tool_calls': [
            {'index': 0, 'function': {'arguments': '":"123"}'}}]}}]},
        {'choices': [{'index': 0, 'delta': {}, 'finish_reason': 'tool_calls'}]},
        {'choices': [], 'usage': {'prompt_tokens': 2, 'completion_tokens': 3}},
    ])
    _, output, manifest = run_export(tmp_path, finish='tool-calls', attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream; charset=utf-8'}])
    record = assert_retained(output, manifest)[0]
    assert record['status']['parse_status'] == 'parsed'
    assert record['assistant'] == {'role': 'assistant', 'content': '已找到订单', 'reasoning_content': '先查询',
                                   'tool_calls': [{'id': 'call_cancel', 'type': 'function',
                                                   'function': {'name': 'cancel', 'arguments': '{"order":"123"}'}}]}
    assert record['usage']['response'] == {'prompt_tokens': 2, 'completion_tokens': 3}
    assert record['source']['wire_format'] == 'sse'
    assert raw_bytes(record, 'response') == body
    assert record['returned_reasoning']['chat_fields'] == {'reasoning_content': '先查询'}
    assert [item['frame_index'] for item in record['returned_reasoning']['stream_events']] == [0, 1]
    assert manifest['returned_reasoning_records'] == 1


def test_chat_sse_reasoning_tool_calls_and_tool_returns_keep_native_and_answer_views(tmp_path):
    from osnativeworld.sft_export import export_sft

    old_call = {'id': 'old-call', 'type': 'function', 'function': {'name': 'lookup', 'arguments': '{}'}}
    request = {'messages': [{'role': 'user', 'content': '检查订单'},
                           {'role': 'assistant', 'content': None, 'reasoning_content': '原请求中的实际字段',
                            'tool_calls': [old_call]},
                           {'role': 'tool', 'tool_call_id': 'old-call', 'content': '{"order":"123"}'}],
               'tools': [{'type': 'function', 'function': {'name': 'cancel'}}]}
    details = [{'type': 'reasoning.encrypted', 'data': 'opaque-signed-provider-data', 'index': 0}]
    thinking = {'type': 'thinking', 'thinking': 'provider-returned-block', 'signature': 'opaque-signature'}
    chunks = [
        {'choices': [{'index': 0, 'delta': {'reasoning_content': '检查', 'thinking': '先',
            'reasoning_details': details, 'content': [thinking]}}]},
        {'choices': [{'index': 0, 'delta': {'reasoning_content': '工具结果', 'thinking': '查询',
            'content': [{'type': 'text', 'text': '正在取消'}], 'tool_calls': [
                {'index': 0, 'id': 'cancel-call', 'type': 'function',
                 'function': {'name': 'cancel', 'arguments': '{"order":'}}]}}]},
        {'choices': [{'index': 0, 'delta': {'tool_calls': [
            {'index': 0, 'function': {'arguments': '"123"}'}}]}}]},
        {'choices': [{'index': 0, 'delta': {}, 'finish_reason': 'tool_calls'}]},
    ]
    body = sse(chunks)
    _, output, manifest = run_export(tmp_path, request=request, finish='tool-calls', attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest)[0]
    assert record['status']['parse_status'] == 'parsed'
    assert record['request'] == request and raw_bytes(record, 'response') == body
    reasoning = record['returned_reasoning']
    assert reasoning['source'] == 'provider_response'
    assert reasoning['chat_fields'] == {'reasoning_content': '检查工具结果', 'thinking': '先查询',
                                       'reasoning_details': details}
    assert reasoning['chat_content_parts'] == [thinking]
    assert [item['data'] for item in reasoning['stream_events']] == chunks[:2]
    pipeline = tmp_path/'pipeline'
    prepared = export_sft(output/'raw_steps.jsonl', pipeline)
    exported = read_rows(pipeline/'records.jsonl')[0]
    assert prepared['retained'] == prepared['returned_reasoning_records'] == 1
    assert exported['record'] == record
    native = exported['native_example']
    assert native['prompt'] == request['messages'] and native['tools'] == request['tools']
    assert native['completion'] == [record['assistant']]
    assert native['returned_reasoning'] == reasoning
    assert native['answer_completion'] == [{'role': 'assistant',
        'content': [{'type': 'text', 'text': '正在取消'}], 'tool_calls': [
            {'id': 'cancel-call', 'type': 'function', 'function': {'name': 'cancel', 'arguments': '{"order":"123"}'}}]}]


@pytest.mark.parametrize('field,value', [
    ('reasoning_content', 'returned-text'), ('reasoning', {'text': 'structured-return', 'signature': 'opaque'}),
    ('thinking', [{'type': 'thinking', 'text': 'structured-return'}]),
    ('reasoning_details', [{'type': 'reasoning.encrypted', 'data': 'opaque-data'}]),
    ('reasoning', None), ('reasoning', False),
])
def test_chat_returned_reasoning_native_json_types_are_preserved(tmp_path, field, value):
    response = chat_response()
    response['choices'][0]['message'][field] = value
    body = json_bytes(response)
    _, output, manifest = run_export(tmp_path, attempts=[{'status': 200, 'body': body}])
    record = assert_retained(output, manifest)[0]
    assert record['status']['parse_status'] == 'parsed'
    assert record['assistant'][field] == value
    assert record['returned_reasoning']['chat_fields'] == {field: value}
    assert record['returned_reasoning']['stream_events'] == []
    assert raw_bytes(record, 'response') == body


def test_sdk_reasoning_events_are_preserved_as_logs_without_inventing_api_reasoning(tmp_path):
    root = tmp_path/'archive'
    call = archive_call(root)
    rows = read_rows(call/'call.jsonl')
    rows.insert(-1, {'event': 'model_chunk', 'call_id': call.name,
                    'chunk': {'type': 'reasoning-delta', 'delta': 'SDK-only-reasoning'}})
    write_rows(call/'call.jsonl', rows)
    output = tmp_path/'output'
    manifest = export_training(root, output)
    record = assert_retained(output, manifest)[0]
    assert b'SDK-only-reasoning' in raw_bytes(record, 'call_log')
    assert record['returned_reasoning'] is None
    assert manifest['returned_reasoning_records'] == 0


def test_reasoning_stream_events_survive_unsupported_structured_merge_without_guessing(tmp_path):
    chunks = [{'choices': [{'index': 0, 'delta': {'reasoning': {'text': 'first'}}}]},
              {'choices': [{'index': 0, 'delta': {'reasoning': {'text': 'second'}, 'content': 'answer'}}]},
              {'choices': [{'index': 0, 'delta': {}, 'finish_reason': 'stop'}]}]
    body = sse(chunks)
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest, issue='unsupported_reasoning_delta')[0]
    assert record['assistant'] is None
    assert [item['data'] for item in record['returned_reasoning']['stream_events']] == chunks[:2]
    assert record['returned_reasoning']['chat_fields'] == {}
    assert raw_bytes(record, 'response') == body


def test_cancelled_reasoning_stream_keeps_duplicate_returned_events_and_every_record(tmp_path):
    from osnativeworld.sft_export import export_sft

    chunk = {'choices': [{'index': 0, 'delta': {'reasoning_content': 'same-returned-fragment'}}]}
    body = sse([chunk, chunk], done=False)
    _, output, manifest = run_export(tmp_path, exhausted=False, finish='aborted', attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream',
         'terminal': 'response_cancelled', 'capture_complete': False}])
    record = assert_retained(output, manifest, issue='response_cancelled')[0]
    assert record['assistant'] is None
    assert record['status']['capture_complete'] is False
    assert [item['data'] for item in record['returned_reasoning']['stream_events']] == [chunk, chunk]
    assert [item['frame_index'] for item in record['returned_reasoning']['stream_events']] == [0, 1]
    assert raw_bytes(record, 'response') == body
    pipeline = tmp_path/'pipeline'
    prepared = export_sft(output/'raw_steps.jsonl', pipeline)
    exported = read_rows(pipeline/'records.jsonl')[0]
    assert prepared['retained'] == prepared['returned_reasoning_records'] == 1
    assert prepared['filtered'] is False and prepared['deduplicated'] is False
    assert exported['record'] == record and exported['native_example'] is None


@pytest.mark.parametrize('tail,issue', [(b'data: {"choices":[', 'incomplete_sse_frame'),
                                       (b'data: {"reasoning_content":"\xe4', 'invalid_response_encoding')])
def test_interrupted_sse_keeps_complete_reasoning_frames_without_completing_tail(tmp_path, tail, issue):
    from osnativeworld.sft_export import export_sft

    chunk = {'choices': [{'index': 0, 'delta': {'reasoning_content': 'fully-returned-fragment'}}]}
    body = sse([chunk], done=False) + tail
    _, output, manifest = run_export(tmp_path, exhausted=False, finish='aborted', attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream',
         'terminal': 'response_cancelled', 'capture_complete': False}])
    record = assert_retained(output, manifest, issue=issue)[0]
    assert record['assistant'] is None and record['status']['parse_status'] == 'unparsed'
    assert record['returned_reasoning']['chat_fields'] == {}
    assert record['returned_reasoning']['stream_events'] == [{'frame_index': 0, 'event': None, 'data': chunk}]
    assert raw_bytes(record, 'response') == body
    assert record['source']['response_sha256'] == hashlib.sha256(body).hexdigest()
    pipeline = tmp_path/'pipeline'
    prepared = export_sft(output/'raw_steps.jsonl', pipeline)
    exported = read_rows(pipeline/'records.jsonl')[0]
    assert prepared['retained'] == prepared['returned_reasoning_records'] == 1
    assert exported['record'] == record and exported['native_example'] is None


def test_provider_packet_ids_and_timestamps_are_diagnostics_without_losing_assistant(tmp_path):
    from osnativeworld.sft_export import export_sft

    deltas = [
        {'role': 'assistant', 'reasoning_content': 'returned-reasoning'},
        {'content': 'ordinary-answer', 'tool_calls': [
            {'index': 0, 'id': 'call-cancel', 'type': 'function',
             'function': {'name': 'cancel', 'arguments': '{"id":'}}]},
        {'tool_calls': [{'index': 0, 'function': {'arguments': '"123"}'}}]},
        {},
    ]
    chunks = [{'id': f'provider-packet-{index}', 'created': 1760000000 + index,
               'model': 'glm-5.3-flash', 'system_fingerprint': 'stable-provider',
               'choices': [{'index': 0, 'delta': delta,
                            'finish_reason': 'tool_calls' if index == 3 else None}]}
              for index, delta in enumerate(deltas)]
    body = sse(chunks)
    _, output, manifest = run_export(tmp_path, finish='tool-calls', attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest)[0]
    assert record['status']['parse_status'] == 'parsed'
    assert set(record['status']['issues']) == {'chat_chunk_id_changed', 'chat_chunk_created_changed'}
    assert 'id' not in record['response'] and 'created' not in record['response']
    assert record['response']['model'] == 'glm-5.3-flash'
    assert record['assistant']['content'] == 'ordinary-answer'
    assert record['assistant']['tool_calls'][0]['function']['arguments'] == '{"id":"123"}'
    assert raw_bytes(record, 'response') == body
    pipeline = tmp_path/'pipeline'
    assert export_sft(output/'raw_steps.jsonl', pipeline)['native_examples'] == {'chat_completions': 1}
    native = read_rows(pipeline/'records.jsonl')[0]['native_example']
    assert native['completion'] == [record['assistant']]
    assert native['answer_completion'][0]['content'] == 'ordinary-answer'
    assert 'reasoning_content' not in native['answer_completion'][0]


def test_stream_model_changes_still_prevent_guessing_assistant_while_preserving_reasoning(tmp_path):
    chunks = [{'model': 'model-a', 'choices': [{'index': 0, 'delta': {'reasoning_content': 'returned-fragment'}}]},
              {'model': 'model-b', 'choices': [{'index': 0, 'delta': {'content': 'answer'}, 'finish_reason': 'stop'}]}]
    body = sse(chunks)
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest, issue='inconsistent_chat_chunks')[0]
    assert record['assistant'] is None
    assert record['returned_reasoning']['stream_events'][0]['data'] == chunks[0]
    assert raw_bytes(record, 'response') == body


def test_redacted_thinking_block_is_opaque_reasoning_and_never_answer_content(tmp_path):
    from osnativeworld.sft_export import export_sft

    redacted = {'type': 'redacted_thinking', 'data': 'opaque-provider-payload'}
    response = chat_response()
    response['choices'][0]['message']['content'] = [redacted, {'type': 'text', 'text': 'answer'}]
    body = json_bytes(response)
    _, output, manifest = run_export(tmp_path, attempts=[{'status': 200, 'body': body}])
    record = assert_retained(output, manifest)[0]
    assert record['status']['parse_status'] == 'parsed'
    assert record['returned_reasoning']['chat_content_parts'] == [redacted]
    assert raw_bytes(record, 'response') == body
    pipeline = tmp_path/'pipeline'
    assert export_sft(output/'raw_steps.jsonl', pipeline)['retained'] == 1
    native = read_rows(pipeline/'records.jsonl')[0]['native_example']
    assert native['completion'] == [record['assistant']]
    assert native['answer_completion'] == [{'role': 'assistant', 'content': [{'type': 'text', 'text': 'answer'}]}]


@pytest.mark.parametrize('body,issue', [
    (sse([{'choices': [{'index': 0, 'delta': {'content': 'unfinished'}}]}]), 'unsuccessful_response_finish'),
    (sse([{'choices': [{'index': 0, 'delta': {'content': 'text'}, 'finish_reason': 'stop'}]}], done=False), 'missing_or_duplicate_sse_done'),
    (b'data: {"choices":[]}\n', 'incomplete_sse_frame'),
    (b'event: unknown\ndata: {"unknown":"bytes"}\n\n', 'missing_or_duplicate_sse_done'),
])
def test_incomplete_and_unknown_chat_streams_keep_exact_bytes(tmp_path, body, issue):
    _, output, manifest = run_export(tmp_path, attempts=[{'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest, issue=issue)[0]
    assert raw_bytes(record, 'response') == body
    assert record['status']['parse_status'] == 'unparsed'


@pytest.mark.parametrize('stream', [False, True])
def test_responses_api_preserves_input_output_and_completed_response(tmp_path, stream):
    request = {'model': 'fixture-model', 'instructions': '真实系统提示',
               'input': [{'role': 'user', 'content': [{'type': 'input_text', 'text': '取消约车'}]}],
               'tools': [{'type': 'function', 'name': 'cancel', 'parameters': {'type': 'object'}}]}
    response = {'id': 'resp_fixture', 'object': 'response', 'status': 'completed', 'error': None,
                'output': [{'type': 'reasoning', 'id': 'rs_1',
                            'summary': [{'type': 'summary_text', 'text': 'returned-summary'}],
                            'content': [{'type': 'reasoning_text', 'text': 'returned-reasoning-text'}],
                            'encrypted_content': 'opaque-encrypted-content'},
                           {'type': 'message', 'role': 'assistant', 'status': 'completed',
                            'content': [{'type': 'output_text', 'text': '正在取消', 'annotations': []}]},
                           {'type': 'function_call', 'call_id': 'fc_1', 'name': 'cancel', 'arguments': '{"id":"123"}'}],
                'usage': {'input_tokens': 2, 'output_tokens': 4}}
    body = json_bytes(response)
    content_type = 'application/json'
    if stream:
        body = sse([{'type': 'response.created', 'response': {'id': 'resp_fixture', 'status': 'in_progress'}},
                    {'type': 'response.output_text.delta', 'delta': '正在取消'},
                    {'type': 'response.completed', 'response': response}], done=False)
        content_type = 'text/event-stream'
    _, output, manifest = run_export(tmp_path, api_format='responses', request=request,
                                    attempts=[{'status': 200, 'body': body, 'content_type': content_type}])
    record = assert_retained(output, manifest)[0]
    assert record['status']['parse_status'] == 'parsed'
    assert record['request'] == request
    assert record['response'] == response
    assert record['assistant'] == response['output']
    assert record['source']['api_format'] == 'responses'
    assert raw_bytes(record, 'response') == body
    assert record['returned_reasoning']['response_items'] == [response['output'][0]]


def test_responses_sse_only_reasoning_events_remain_evidence_without_synthetic_items(tmp_path):
    from osnativeworld.sft_export import export_sft

    response = {'id': 'resp-1', 'status': 'completed', 'output': [
        {'type': 'message', 'role': 'assistant', 'content': [{'type': 'output_text', 'text': 'answer'}]}]}
    reasoning_events = [
        {'type': 'response.output_item.added', 'output_index': 0,
         'item': {'type': 'reasoning', 'id': 'rs-1', 'summary': [], 'encrypted_content': 'partial-opaque'}},
        {'type': 'response.reasoning_summary_text.delta', 'item_id': 'rs-1', 'output_index': 0,
         'summary_index': 0, 'delta': 'returned-summary-fragment'},
        {'type': 'response.reasoning_text.done', 'item_id': 'rs-1', 'output_index': 0,
         'content_index': 0, 'text': 'returned-reasoning-text'},
        {'type': 'response.output_item.done', 'output_index': 0,
         'item': {'type': 'reasoning', 'id': 'rs-1', 'summary': [], 'encrypted_content': 'completed-opaque'}},
    ]
    body = sse(reasoning_events + [{'type': 'response.completed', 'response': response}], done=False)
    _, output, manifest = run_export(tmp_path, api_format='responses', request={'input': 'request'}, attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest)[0]
    assert record['assistant'] == response['output']
    assert record['returned_reasoning']['response_items'] == []
    assert [item['data'] for item in record['returned_reasoning']['stream_events']] == reasoning_events
    assert raw_bytes(record, 'response') == body
    pipeline = tmp_path/'pipeline'
    assert export_sft(output/'raw_steps.jsonl', pipeline)['retained'] == 1
    native = read_rows(pipeline/'records.jsonl')[0]['native_example']
    assert native['output'] == native['answer_output'] == response['output']
    assert native['returned_reasoning'] == record['returned_reasoning']


@pytest.mark.parametrize('body,issue', [
    (sse([{'type': 'response.output_text.delta', 'delta': 'hi'}], done=False), 'missing_or_duplicate_response_completed'),
    (sse([{'type': 'response.unknown_output.delta', 'delta': 'hi'}], done=False), 'unsupported_responses_event'),
])
def test_unknown_or_incomplete_responses_sse_is_retained_for_later_rewriting(tmp_path, body, issue):
    _, output, manifest = run_export(tmp_path, api_format='responses', request={'input': 'hi'}, attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest, issue=issue)[0]
    assert raw_bytes(record, 'response') == body


@pytest.mark.parametrize('extra', [{'previous_response_id': 'resp_earlier'},
                                  {'conversation': 'conv_earlier'}, {'conversation': {'id': 'conv_earlier'}}])
def test_implicit_provider_context_is_preserved_without_filtering(tmp_path, extra):
    _, output, manifest = run_export(tmp_path, api_format='responses', request={'input': 'hi', **extra})
    record = assert_retained(output, manifest)[0]
    assert record['request'] == {'input': 'hi', **extra}


@pytest.mark.parametrize('request_body', [b'{"messages":[],"messages":[]}', b'{"messages":[],"temperature":NaN}',
                                          b'\x00\xff\x80\xfe'])
def test_unparseable_or_binary_request_material_is_losslessly_preserved(tmp_path, request_body):
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 200, 'body': json_bytes(chat_response()), 'request_body': request_body}])
    record = assert_retained(output, manifest, issue='invalid_request_json')[0]
    assert record['request'] is None
    assert raw_bytes(record, 'request') == request_body
    assert record['source']['request_sha256'] == hashlib.sha256(request_body).hexdigest()
    if b'\xff' in request_body:
        assert record['raw']['request']['encoding'] == 'base64'


def test_binary_response_and_invalid_event_logs_are_losslessly_preserved(tmp_path):
    root = tmp_path / 'archive'
    body = b'\xff\x00\xfe'
    call = archive_call(root, attempts=[{'status': 200, 'body': body}])
    malformed_log = (call / 'attempt-1/events.jsonl').read_bytes() + b'\xffbad event\n'
    (call / 'attempt-1/events.jsonl').write_bytes(malformed_log)
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='invalid_attempt_log')[0]
    assert record['raw']['response']['encoding'] == 'base64'
    assert record['raw']['attempt_log']['encoding'] == 'base64'
    assert raw_bytes(record, 'response') == body
    assert raw_bytes(record, 'attempt_log') == malformed_log
    assert record['source']['response_sha256'] == hashlib.sha256(body).hexdigest()


@pytest.mark.parametrize('event', [[], {'kind': 'cancelled'}, 123, None])
def test_bad_event_field_types_do_not_abort_export_or_drop_raw_logs(tmp_path, event):
    root = tmp_path / 'archive'
    call = archive_call(root)
    events = read_rows(call / 'attempt-1/events.jsonl')
    events.append({'event': event, 'detail': 'preserved'})
    write_rows(call / 'attempt-1/events.jsonl', events)
    original = (call / 'attempt-1/events.jsonl').read_bytes()
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='invalid_attempt_log')[0]
    assert raw_bytes(record, 'attempt_log') == original


def test_unknown_api_format_is_diagnostic_without_dropping_a_valid_json_body(tmp_path):
    response = {'status': 'completed', 'output': [{'type': 'message', 'role': 'assistant',
                'content': [{'type': 'output_text', 'text': 'kept'}]}]}
    _, output, manifest = run_export(tmp_path, api_format='custom', request={'input': 'hi'}, attempts=[
        {'status': 200, 'body': json_bytes(response)}])
    record = assert_retained(output, manifest, issue='unsupported_api_format')[0]
    assert record['response'] == response
    assert record['status']['parse_status'] == 'partial'
    assert raw_bytes(record, 'response') == json_bytes(response)


def test_escaped_unpaired_surrogate_does_not_prevent_raw_archival(tmp_path):
    request_body = b'{"messages":[{"role":"user","content":"\\ud800"}]}'
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 200, 'body': json_bytes(chat_response()), 'request_body': request_body}])
    record = assert_retained(output, manifest)[0]
    assert raw_bytes(record, 'request') == request_body


def test_excessively_nested_json_remains_a_raw_record_without_aborting_the_export(tmp_path):
    request_body = b'{"messages":' + b'[' * 10000 + b'0' + b']' * 10000 + b'}'
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 200, 'body': json_bytes(chat_response()), 'request_body': request_body}])
    record = assert_retained(output, manifest, issue='invalid_request_json')[0]
    assert raw_bytes(record, 'request') == request_body


def test_source_sse_crlf_framing_is_preserved_exactly(tmp_path):
    body = sse([{'choices': [{'index': 0, 'delta': {'content': '完成'}, 'finish_reason': 'stop'}]}])
    body = body.replace(b'\n', b'\r\n')
    _, output, manifest = run_export(tmp_path, attempts=[
        {'status': 200, 'body': body, 'content_type': 'text/event-stream'}])
    record = assert_retained(output, manifest)[0]
    assert raw_bytes(record, 'response') == body
    assert record['assistant']['content'] == '完成'
    assert record['source']['response_sha256'] == hashlib.sha256(body).hexdigest()


def test_orphan_attempt_with_missing_call_log_has_a_record(tmp_path):
    root = tmp_path / 'archive'
    call = archive_call(root)
    (call / 'call.jsonl').unlink()
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='missing_call_log')[0]
    assert manifest['calls'] == 1
    assert raw_bytes(record, 'call_log') is None
    assert raw_bytes(record, 'request') == (call / 'attempt-1/request.body').read_bytes()
    assert record['source']['attempt_id'] == 'attempt-1'


def test_orphan_request_body_is_discovered_without_either_event_log(tmp_path):
    root = tmp_path / 'archive'
    attempt = root / '2026-10-08/orphan/attempt-only'
    attempt.mkdir(parents=True)
    original = b'{"messages":[{"role":"user","content":"partial"}]}'
    (attempt / 'request.body').write_bytes(original)
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='missing_call_log')[0]
    assert 'missing_attempt_log' in record['status']['issues']
    assert 'missing_response_body' in record['status']['issues']
    assert raw_bytes(record, 'request') == original
    assert record['source']['call_path'] == '2026-10-08/orphan'
    assert record['source']['attempt_id'] == 'attempt-only'


def test_call_with_no_attempt_has_a_placeholder_record(tmp_path):
    root = tmp_path / 'archive'
    call = archive_call(root, attempts=[])
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='http_attempt_unavailable')[0]
    assert record['source']['attempt_id'] is None and record['source']['attempt_path'] is None
    assert raw_bytes(record, 'call_log') == (call / 'call.jsonl').read_bytes()
    assert raw_bytes(record, 'request') is None and raw_bytes(record, 'response') is None


def test_ledger_attempt_with_missing_files_has_its_own_placeholder(tmp_path):
    root = tmp_path / 'archive'
    call = archive_call(root)
    shutil.rmtree(call / 'attempt-1')
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='missing_attempt_log')[0]
    assert record['source']['attempt_id'] == 'attempt-1'
    assert raw_bytes(record, 'call_log') == (call / 'call.jsonl').read_bytes()
    assert raw_bytes(record, 'request') is None and raw_bytes(record, 'response') is None


def test_duplicate_ids_and_every_component_remain_separate_records(tmp_path):
    root = tmp_path / 'archive'
    original = archive_call(root, call_id='same-id')
    second_day = root / '2026-10-09'
    second_day.mkdir()
    shutil.copytree(original, second_day / original.name)
    for component in ('memory', 'routing', 'notification_triage', 'auxiliary_unknown', 'judge', 'user_simulator'):
        archive_call(root, call_id='call-' + component, component=component)
    manifest = export_training(root, tmp_path / 'out')
    records = assert_retained(tmp_path / 'out', manifest, records=8)
    assert manifest['calls'] == 8
    assert {row['source']['component'] for row in records} == {
        'agent', 'memory', 'routing', 'notification_triage', 'auxiliary_unknown', 'judge', 'user_simulator'}
    assert len([row for row in records if row['source']['call_id'] == 'same-id']) == 2
    assert len({row['source']['call_path'] for row in records}) == 8


def test_reproducible_manifest_hashes_and_refusal_to_overwrite(tmp_path):
    root = tmp_path / 'archive'
    archive_call(root)
    manifest = export_training(root, tmp_path / 'one')
    assert export_training(root, tmp_path / 'two') == manifest
    for filename in ('raw_steps.jsonl', 'issues.jsonl', 'manifest.json'):
        assert (tmp_path / 'one' / filename).read_bytes() == (tmp_path / 'two' / filename).read_bytes()
    for name, value in manifest['output_sha256'].items():
        assert hashlib.sha256((tmp_path / 'one' / name).read_bytes()).hexdigest() == value
    source_index = json.dumps(manifest['source_files'], sort_keys=True, separators=(',', ':')).encode()
    assert manifest['source_index_sha256'] == hashlib.sha256(source_index).hexdigest()
    with pytest.raises(ValueError, match='already exists'):
        export_training(root, tmp_path / 'one')
    with pytest.raises(ValueError, match='outside'):
        export_training(root, root / 'output')
    with pytest.raises(ValueError, match='existing directory'):
        export_training(tmp_path / 'missing', tmp_path / 'three')
    empty = tmp_path / 'empty'
    empty.mkdir()
    with pytest.raises(ValueError, match='no captured'):
        export_training(empty, tmp_path / 'four')


@pytest.mark.parametrize('change,issue', [
    ('call_id', 'inconsistent_call_identity'), ('attempt_id', 'inconsistent_attempt_identity'),
    ('request_bytes', 'request_size_mismatch'), ('request_hash', 'request_hash_mismatch'),
])
def test_identity_size_or_hash_disagreement_is_diagnostic_not_a_filter(tmp_path, change, issue):
    root = tmp_path / 'archive'
    call = archive_call(root)
    rows = read_rows(call / 'call.jsonl')
    if change == 'call_id':
        rows[0]['call_id'] = 'different'
    elif change == 'attempt_id':
        events = read_rows(call / 'attempt-1/events.jsonl')
        events[0]['attempt_id'] = 'different'
        write_rows(call / 'attempt-1/events.jsonl', events)
    elif change == 'request_bytes':
        with (call / 'attempt-1/request.body').open('ab') as handle:
            handle.write(b' ')
    elif change == 'request_hash':
        rows[1]['request_sha256'] = 'wrong'
    write_rows(call / 'call.jsonl', rows)
    manifest = export_training(root, tmp_path / 'out')
    records = assert_retained(tmp_path / 'out', manifest, issue=issue)
    own = next(row for row in records if row['source']['attempt_id'] == 'attempt-1')
    assert raw_bytes(own, 'request') == (call / 'attempt-1/request.body').read_bytes()


def test_symlink_capture_files_are_not_read_but_the_attempt_is_preserved(tmp_path):
    root = tmp_path / 'archive'
    call = archive_call(root)
    target = tmp_path / 'outside.json'
    target.write_bytes((call / 'attempt-1/request.body').read_bytes())
    (call / 'attempt-1/request.body').unlink()
    (call / 'attempt-1/request.body').symlink_to(target)
    manifest = export_training(root, tmp_path / 'out')
    record = assert_retained(tmp_path / 'out', manifest, issue='unsafe_request_body')[0]
    assert record['raw']['request'] is None
    assert record['raw']['response'] is not None


def test_cli_runs_outside_checkout_and_only_prints_counts(tmp_path):
    root = tmp_path / 'archive'
    archive_call(root)
    script = Path(__file__).resolve().parents[1] / 'scripts/export_training.py'
    result = subprocess.run([sys.executable, str(script), '--archive', str(root), '--output', str(tmp_path / 'out')],
                            cwd=tmp_path, capture_output=True, text=True, check=True)
    assert json.loads(result.stdout) == {'calls': 1, 'records': 1, 'parse_status': {'parsed': 1, 'partial': 0, 'unparsed': 0},
                                        'filtered_records': 0}
