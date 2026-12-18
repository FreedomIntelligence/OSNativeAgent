"""Pipeline export preserves failures, retries and every original record."""
import base64
import hashlib
import json
from pathlib import Path
import stat
import subprocess
import sys

import pytest

from osnativeworld.sft_export import export_sft


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False) + '\n')


def lines(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def record(api='chat_completions', component='agent', attempt='attempt-a', status='parsed'):
    if api == 'chat_completions':
        request = {'model': 'model-x', 'messages': [
            {'role': 'system', 'content': 'Use public tools.'},
            {'role': 'user', 'content': [{'type': 'text', 'text': 'Arrange both tasks.'},
                                      {'type': 'image_url', 'image_url': {'url': 'https://example.invalid/screen.png'}}]}],
            'tools': [{'type': 'function', 'function': {'name': 'check', 'parameters': {'type': 'object'}}}]}
        assistant = {'role': 'assistant', 'content': None, 'tool_calls': [
            {'id': 'tool-a', 'type': 'function', 'function': {'name': 'check', 'arguments': '{}'}}]}
        response = {'choices': [{'index': 0, 'finish_reason': 'tool_calls', 'message': assistant}]}
    else:
        request = {'model': 'model-x', 'instructions': 'Use public tools.',
                   'input': [{'role': 'user', 'content': [{'type': 'input_text', 'text': 'Arrange both tasks.'}]}],
                   'tools': [{'type': 'function', 'name': 'check', 'parameters': {'type': 'object'}}]}
        assistant = [{'type': 'function_call', 'status': 'completed', 'call_id': 'tool-a',
                      'name': 'check', 'arguments': '{}'}]
        response = {'status': 'completed', 'output': assistant}
    return {'protocol': 'osnative.raw_step.v2', 'source': {
        'call_id': 'call-a', 'attempt_id': attempt, 'session_id': 'session-a', 'component': component,
        'request_model': 'model-x', 'api_format': api, 'call_path': '2026-10-08/call-a',
        'attempt_path': '2026-10-08/call-a/' + (attempt or ''), 'files': {'call.jsonl': 'a' * 64}},
        'request': request, 'response': response, 'assistant': assistant,
        'raw': {'request': {'encoding': 'utf-8', 'body': json.dumps(request)},
                'response': {'encoding': 'utf-8', 'body': json.dumps(response)},
                'call_log': {'encoding': 'utf-8', 'body': 'original call log\n'},
                'attempt_log': {'encoding': 'utf-8', 'body': 'original attempt log\n'}},
        'status': {'http_status': 200, 'capture_complete': True, 'logical_call_finished': True,
                   'parse_status': status, 'issues': []}, 'usage': {'response': {'input_tokens': 12}}}


def inputs(tmp_path, rows):
    raw = tmp_path / 'raw_steps.jsonl'
    raw.write_text(''.join(json.dumps(row, ensure_ascii=False) + '\n' for row in rows))
    return raw, tmp_path / 'output'


def run_metadata(tmp_path, *, score=0, complete=False, call='call-a', session='session-a'):
    root = tmp_path / 'run'
    folder = root / 'scenes/shared'
    report_path, scenario_path = folder / 'report.json', folder / 'scenario.json'
    save(report_path, {'run_id': 'run-a', 'scenario_id': 'shared_benchmark_v4',
                       'evidence': {'secret': 'hidden evaluator answer'}})
    save(scenario_path, {'scenario_id': 'shared_benchmark_v4'})
    save(folder / 'training-index.json', {'protocol': 'osnative.training_index.v1', 'status': 'complete',
         'run_id': 'run-a', 'scenario_id': 'shared_benchmark_v4',
         'report_sha256': hashlib.sha256(report_path.read_bytes()).hexdigest(),
         'scenario_sha256': hashlib.sha256(scenario_path.read_bytes()).hexdigest(),
         'calls': [{'call_id': call, 'session_id': session, 'component': 'agent'}]})
    score_path = root / 'scores/shared/score-summary.json'
    save(score_path, {'status': 'complete' if complete else 'evaluation_incomplete',
                     'tasks': [{'task_id': 'task-a', 'score': score}], 'task_summary': {'total': 1}})
    save(root / 'summary.json', {'scenes': [{'name': 'shared', 'execution_valid': False,
         'formal_score_eligible': False, 'score_status': 'complete' if complete else 'evaluation_incomplete',
         'report': 'scenes/shared/report.json', 'score_summary': 'scores/shared/score-summary.json'}]})
    return root


def test_every_record_preserves_original_material_and_prompt(tmp_path):
    original = record()
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output / 'records.jsonl')[0]
    assert exported['record'] == original
    assert exported['native_example']['prompt'] == original['request']['messages']
    assert exported['native_example']['completion'] == [original['assistant']]
    assert exported['native_example']['tools'] == original['request']['tools']
    assert exported['metadata']['external_images'] == ['https://example.invalid/screen.png']
    assert exported['metadata']['run_association']['status'] == 'not_requested'
    assert manifest['retained'] == 1
    assert manifest['filtered'] is False and manifest['deduplicated'] is False
    assert manifest['records_sha256'] == hashlib.sha256(raw.read_bytes()).hexdigest()
    assert stat.S_IMODE(output.stat().st_mode) == 0o700
    assert all(stat.S_IMODE(path.stat().st_mode) == 0o600 for path in output.iterdir())
    assert not (output / 'rejected.jsonl').exists()


@pytest.mark.parametrize('component', ['agent', 'routing', 'notification', 'memory'])
def test_all_components_are_retained(tmp_path, component):
    original = record(component=component)
    raw, output = inputs(tmp_path, [original])
    assert export_sft(raw, output)['retained'] == 1
    assert lines(output / 'records.jsonl')[0]['record'] == original


@pytest.mark.parametrize('status', ['partial', 'unparsed'])
def test_incomplete_or_unparsed_attempt_material_is_retained(tmp_path, status):
    original = record(status=status)
    original.update(request=None, response=None, assistant=None)
    original['raw']['response'] = {'encoding': 'base64', 'body': base64.b64encode(b'\xff incomplete').decode()}
    original['status'].update(http_status=503, capture_complete=False, logical_call_finished=False,
                              issues=['http_error', 'missing_response_complete'])
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output / 'records.jsonl')[0]
    assert manifest['retained'] == 1 and manifest['parse_statuses'] == {status: 1}
    assert exported['record'] == original and exported['native_example'] is None


def test_retries_and_duplicate_attempts_are_all_retained(tmp_path):
    first = record(attempt='attempt-a', status='partial')
    first['status']['http_status'] = 429
    second = record(attempt='attempt-b')
    raw, output = inputs(tmp_path, [first, second, second])
    manifest = export_sft(raw, output)
    assert manifest['retained'] == 3
    assert [row['record'] for row in lines(output / 'records.jsonl')] == [first, second, second]


def test_missing_attempt_and_missing_ids_do_not_drop_placeholder(tmp_path):
    original = record(attempt=None, status='unparsed')
    original['source']['call_id'] = None
    original['source']['session_id'] = None
    original['request'] = original['response'] = original['assistant'] = None
    original['raw']['request'] = original['raw']['response'] = None
    raw, output = inputs(tmp_path, [original])
    assert export_sft(raw, output)['retained'] == 1
    assert lines(output / 'records.jsonl')[0]['record'] == original


def test_native_responses_preview_preserves_api_context_without_conversion(tmp_path):
    original = record(api='responses')
    original['request']['previous_response_id'] = 'previous-response'
    original['request']['conversation'] = {'id': 'conversation-a'}
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output / 'records.jsonl')[0]
    native = exported['native_example']
    assert manifest['native_examples'] == {'responses': 1}
    assert exported['record'] == original
    for key in ('instructions', 'input', 'tools', 'previous_response_id', 'conversation'):
        assert native[key] == original['request'][key]
    assert native['output'] == original['assistant']
    assert 'prompt' not in native and 'completion' not in native


def test_native_chat_keeps_returned_reasoning_types_and_separates_answer_view(tmp_path):
    original = record()
    thinking = {'type': 'thinking', 'thinking': 'returned-provider-text', 'signature': 'opaque-signature'}
    original['assistant'].update(reasoning={'text': 'structured-reasoning'},
                                 reasoning_details=[{'type': 'reasoning.encrypted', 'data': 'opaque-data'}],
                                 content=[thinking, {'type': 'text', 'text': 'ordinary-answer'}])
    original['request']['messages'].append({'role': 'tool', 'tool_call_id': 'old-call', 'content': 'tool-result'})
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output/'records.jsonl')[0]
    native = exported['native_example']
    assert exported['record'] == original
    assert native['completion'] == [original['assistant']]
    assert native['prompt'] == original['request']['messages']
    assert native['returned_reasoning']['chat_fields'] == {
        'reasoning': {'text': 'structured-reasoning'},
        'reasoning_details': [{'type': 'reasoning.encrypted', 'data': 'opaque-data'}]}
    assert native['returned_reasoning']['chat_content_parts'] == [thinking]
    assert native['answer_completion'] == [{'role': 'assistant', 'tool_calls': original['assistant']['tool_calls'],
                                            'content': [{'type': 'text', 'text': 'ordinary-answer'}]}]
    assert manifest['retained'] == manifest['returned_reasoning_records'] == 1


def test_native_responses_keeps_summary_encrypted_items_and_tool_return_context_separate(tmp_path):
    original = record(api='responses')
    reasoning = {'id': 'reasoning-a', 'type': 'reasoning', 'status': 'completed',
                 'summary': [{'type': 'summary_text', 'text': 'returned-summary'}],
                 'content': [{'type': 'reasoning_text', 'text': 'returned-reasoning-text'}],
                 'encrypted_content': 'opaque-encrypted-provider-data'}
    original['assistant'].insert(0, reasoning)
    original['request']['input'].extend([
        {'type': 'function_call', 'call_id': 'old-call', 'name': 'lookup', 'arguments': '{}'},
        {'type': 'function_call_output', 'call_id': 'old-call', 'output': '{"actual":"tool-result"}'}])
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output/'records.jsonl')[0]
    native = exported['native_example']
    assert exported['record'] == original
    assert native['input'] == original['request']['input'] and native['output'] == original['assistant']
    assert native['answer_output'] == original['assistant'][1:]
    assert native['returned_reasoning']['response_items'] == [reasoning]
    assert 'opaque-encrypted-provider-data' not in json.dumps(native['answer_output'])
    assert manifest['retained'] == manifest['returned_reasoning_records'] == 1


def test_plain_answer_text_and_sdk_log_do_not_become_reasoning_supervision(tmp_path):
    original = record()
    original['assistant'] = {'role': 'assistant', 'content': '<think>ordinary returned content</think>'}
    original['raw']['call_log'] = {'encoding': 'utf-8', 'body': json.dumps({
        'event': 'model_chunk', 'chunk': {'type': 'reasoning-delta', 'text': 'SDK-event-only'}})}
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output/'records.jsonl')[0]
    native = exported['native_example']
    assert exported['record'] == original
    assert native['completion'] == native['answer_completion'] == [original['assistant']]
    assert native['returned_reasoning'] is None
    assert manifest['returned_reasoning_records'] == 0


@pytest.mark.parametrize('reasoning', [
    {'type': 'thinking', 'text': 'provider-returned-thought'},
    {'type': 'redacted_thinking', 'data': 'opaque-provider-payload'},
])
def test_responses_reasoning_alias_items_stay_outside_answer_output(tmp_path, reasoning):
    original = record(api='responses', status='partial')
    original['assistant'].insert(0, reasoning)
    original['status']['issues'] = ['unsupported_response_content']
    raw, output = inputs(tmp_path, [original])
    assert export_sft(raw, output)['retained'] == 1
    exported = lines(output/'records.jsonl')[0]
    native = exported['native_example']
    assert exported['record'] == original
    assert native['output'] == original['assistant']
    assert native['returned_reasoning']['response_items'] == [reasoning]
    assert native['answer_output'] == original['assistant'][1:]


@pytest.mark.parametrize('api,unknown', [
    ('chat_completions', {'type': 'unknown_opaque_block', 'data': 'opaque-data'}),
    ('responses', {'type': 'unknown_output_item', 'data': 'opaque-data'}),
])
def test_unsupported_content_does_not_silently_become_answer_supervision(tmp_path, api, unknown):
    original = record(api=api, status='partial')
    if api == 'chat_completions':
        original['assistant']['content'] = [unknown, {'type': 'text', 'text': 'answer'}]
    else:
        original['assistant'].insert(0, unknown)
    original['status']['issues'] = ['unsupported_response_content']
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output)
    exported = lines(output/'records.jsonl')[0]
    native = exported['native_example']
    assert manifest['retained'] == 1 and manifest['filtered'] is False
    assert exported['record'] == original
    assert native['completion' if api == 'chat_completions' else 'output'] == (
        [original['assistant']] if api == 'chat_completions' else original['assistant'])
    assert native['answer_completion' if api == 'chat_completions' else 'answer_output'] is None
    assert native['returned_reasoning'] is None
    assert exported['metadata']['issues'] == ['answer_view_unavailable']


def test_unknown_assistant_fields_remain_native_without_becoming_answer_fields(tmp_path):
    original = record(status='partial')
    original['assistant']['unrecognized_private_payload'] = {'data': 'opaque-payload'}
    raw, output = inputs(tmp_path, [original])
    assert export_sft(raw, output)['retained'] == 1
    exported = lines(output/'records.jsonl')[0]
    assert exported['native_example']['completion'] == [original['assistant']]
    assert exported['native_example']['answer_completion'] is None
    assert exported['record'] == original
    assert exported['metadata']['issues'] == ['answer_view_unavailable']


@pytest.mark.parametrize('complete,score', [(False, 0), (True, 0), (True, 1)])
def test_run_and_business_results_annotate_without_selecting(tmp_path, complete, score):
    original = record()
    raw, output = inputs(tmp_path, [original])
    run = run_metadata(tmp_path, complete=complete, score=score)
    assert export_sft(raw, output, run=run)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    association = exported['metadata']['run_association']
    assert association['status'] == 'matched'
    assert association['matches'][0]['scene']['score']['tasks'][0]['score'] == score
    assert exported['record'] == original
    assert exported['native_example']['prompt'] == original['request']['messages']
    assert 'hidden evaluator answer' not in json.dumps(exported)


def test_missing_run_metadata_does_not_drop_records(tmp_path):
    original = record()
    raw, output = inputs(tmp_path, [original])
    manifest = export_sft(raw, output, run=tmp_path / 'missing-run')
    assert manifest['retained'] == 1 and manifest['run_metadata']['status'] == 'unavailable'
    assert lines(output / 'records.jsonl')[0]['record'] == original


def test_unmatched_call_or_wrong_session_is_preserved(tmp_path):
    raw, output = inputs(tmp_path, [record(), record(attempt='attempt-b')])
    run = run_metadata(tmp_path, call='different-call')
    assert export_sft(raw, output, run=run)['retained'] == 2
    assert all(row['metadata']['run_association']['status'] == 'unmatched' for row in lines(output / 'records.jsonl'))


def test_mismatched_run_source_hash_only_marks_metadata(tmp_path):
    original = record()
    raw, output = inputs(tmp_path, [original])
    run = run_metadata(tmp_path)
    index = run / 'scenes/shared/training-index.json'
    value = json.loads(index.read_text()); value['report_sha256'] = '0' * 64; save(index, value)
    assert export_sft(raw, output, run=run)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    assert exported['metadata']['run_association']['matches'][0]['scene']['source_identity_verified'] is False
    assert exported['metadata']['run_association']['status'] == 'unverified'
    assert exported['record'] == original


@pytest.mark.parametrize('material', [b'{bad json\n', b'\xffbinary\n', b'\n', b'{"a":1,"a":2}\n'])
def test_unparseable_input_rows_keep_original_bytes(tmp_path, material):
    raw = tmp_path / 'raw_steps.jsonl'; raw.write_bytes(material)
    output = tmp_path / 'output'
    assert export_sft(raw, output)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    original = exported['raw_input']
    restored = original['body'].encode() if original['encoding'] == 'utf-8' else base64.b64decode(original['body'])
    assert restored == material and exported['record'] is None


def test_no_final_newline_and_unknown_record_format_are_retained(tmp_path):
    raw = tmp_path / 'raw_steps.jsonl'; raw.write_bytes(b'{"unknown":"record"}')
    output = tmp_path / 'output'
    assert export_sft(raw, output)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    assert exported['record'] == {'unknown': 'record'}
    assert exported['metadata']['issues'] == ['missing_record_newline']


def test_nonstandard_source_identity_is_preserved_without_association(tmp_path):
    original = record(); original['source']['call_id'] = ['unexpected', 'identity']
    raw, output = inputs(tmp_path, [original])
    run = run_metadata(tmp_path)
    assert export_sft(raw, output, run=run)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    assert exported['record'] == original
    assert exported['metadata']['run_association']['status'] == 'unmatched'


def test_unavailable_index_and_missing_score_metadata_do_not_remove_record(tmp_path):
    original = record(); raw, output = inputs(tmp_path, [original])
    run = run_metadata(tmp_path)
    index = run / 'scenes/shared/training-index.json'
    value = json.loads(index.read_text()); value['status'] = 'unavailable'; save(index, value)
    (run / 'scores/shared/score-summary.json').unlink()
    assert export_sft(raw, output, run=run)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    assert exported['record'] == original
    annotation = exported['metadata']['run_association']['matches'][0]['scene']
    assert annotation['index_status'] == 'unavailable'
    assert 'score_metadata_issue' in annotation
    assert exported['metadata']['run_association']['status'] == 'unverified'


@pytest.mark.parametrize('kind', [[], {}, ['image_url']])
def test_malformed_image_type_is_preserved_without_breaking_export(tmp_path, kind):
    original = record()
    original['request']['messages'][1]['content'].append({'type': kind, 'image_url': 'unknown'})
    raw, output = inputs(tmp_path, [original])
    assert export_sft(raw, output)['retained'] == 1
    assert lines(output / 'records.jsonl')[0]['record'] == original


def test_run_directory_symlink_loop_does_not_interrupt_records(tmp_path):
    raw, output = inputs(tmp_path, [record()])
    loop = tmp_path / 'run-loop'; loop.symlink_to(loop)
    manifest = export_sft(raw, output, run=loop)
    assert manifest['retained'] == 1
    assert manifest['run_metadata']['status'] == 'unavailable'


def test_run_source_symlink_loop_only_marks_unverified_association(tmp_path):
    original = record(); raw, output = inputs(tmp_path, [original])
    run = run_metadata(tmp_path)
    report = run / 'scenes/shared/report.json'
    report.unlink(); report.symlink_to(report)
    assert export_sft(raw, output, run=run)['retained'] == 1
    exported = lines(output / 'records.jsonl')[0]
    assert exported['record'] == original
    assert exported['metadata']['run_association']['status'] == 'unverified'


def test_raw_v2_to_pipeline_cli_preserves_failed_retries_and_unfinished_calls(tmp_path):
    archive = tmp_path / 'archive'
    call = archive / '2026-10-08/call-a'
    call.mkdir(parents=True)
    source = {'protocol': 'osnative.training.v1', 'call_id': 'call-a', 'component': 'agent',
              'session_id': 'session-a', 'request_model': 'model-a'}
    call_events = [{**source, 'event': 'model_call_started'}]

    def events(path, values):
        path.write_text(''.join(json.dumps(value) + '\n' for value in values))

    cases = [(429, b'{"error":"retry"}', True),
             (200, b'{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"retry complete"}}]}', True),
             (200, b'data: {"choices":', False)]
    for number, (http_status, body, complete) in enumerate(cases, 1):
        attempt = call / f'attempt-{number}'; attempt.mkdir()
        metadata = {**source, 'attempt_id': attempt.name, 'api_format': 'chat_completions'}
        call_events.append({**metadata, 'event': 'http_started'})
        request = json.dumps({'messages': [{'role': 'user', 'content': f'attempt {number}'}]}).encode()
        (attempt / 'request.body').write_bytes(request)
        (attempt / 'response.body').write_bytes(body)
        events(attempt / 'events.jsonl', [{**metadata, 'event': 'request_started'},
              {'event': 'request_saved', 'bytes': len(request)},
              {'event': 'response_headers', 'status': http_status, 'content_type': 'application/json'},
              {'event': 'response_complete' if complete else 'response_cancelled',
               'capture_complete': complete, 'bytes': len(body)}])
    events(call / 'call.jsonl', call_events)
    other = archive / '2026-10-08/call-memory'; other.mkdir()
    events(other / 'call.jsonl', [{'event': 'model_call_started', 'call_id': 'call-memory', 'component': 'memory'}])
    scripts = Path(__file__).resolve().parents[1] / 'scripts'
    raw_output, output = tmp_path / 'raw', tmp_path / 'pipeline'
    raw_result = subprocess.run([sys.executable, str(scripts / 'export_training.py'), '--archive', str(archive),
                                 '--output', str(raw_output)], capture_output=True, text=True, check=True)
    prepared = subprocess.run([sys.executable, str(scripts / 'export_sft.py'), '--records',
                               str(raw_output / 'raw_steps.jsonl'), '--output', str(output)],
                              capture_output=True, text=True, check=True)
    raw_rows = lines(raw_output / 'raw_steps.jsonl')
    final_rows = lines(output / 'records.jsonl')
    assert json.loads(raw_result.stdout)['records'] == json.loads(prepared.stdout)['retained'] == 4
    assert [row['record'] for row in final_rows] == raw_rows
    assert all(row['protocol'] == 'osnative.raw_step.v2' for row in raw_rows)
    assert any('http_error' in row['status']['issues'] for row in raw_rows)
    assert any('response_cancelled' in row['status']['issues'] for row in raw_rows)
    assert all('logical_call_unfinished' in row['status']['issues'] for row in raw_rows)
    assert {row['source']['component'] for row in raw_rows} == {'agent', 'memory'}


def test_existing_output_is_never_overwritten(tmp_path):
    raw, output = inputs(tmp_path, [record()])
    output.mkdir(); (output / 'keep.txt').write_text('preserve')
    with pytest.raises(ValueError, match='already exists'):
        export_sft(raw, output)
    assert (output / 'keep.txt').read_text() == 'preserve'


def test_cli_needs_no_run_and_outputs_full_count(tmp_path):
    raw, output = inputs(tmp_path, [record(), record(status='unparsed')])
    script = Path(__file__).resolve().parents[1] / 'scripts/export_sft.py'
    result = subprocess.run([sys.executable, str(script), '--records', str(raw), '--output', str(output)],
                             capture_output=True, text=True, check=True)
    assert json.loads(result.stdout)['retained'] == 2
