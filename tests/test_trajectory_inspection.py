"""Saved business evidence and model diagnostics remain independent of export."""
import copy
import hashlib
import json
from pathlib import Path
import subprocess
import sys

import pytest

from inspect_trajectory import inspect_trajectory

ROOT = Path(__file__).resolve().parents[1]


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False))
    return hashlib.sha256(path.read_bytes()).hexdigest()


@pytest.fixture
def run(tmp_path):
    run = tmp_path / 'run'
    folder = run / 'scenes/v4_t044'
    scoring = json.loads((ROOT / 'benchmark/scenarios/departure_supplies/tasks/T044/scoring.json').read_text())
    milestones = scoring['execution']['milestones']
    scenario_hash = write(folder / 'scenario.json', {'protocol': 'osnativeworld.benchmark.debug_task.v1',
        'tasks': [{'task_id': 'v4_t044', 'milestones': milestones}]})
    orders = {'PK4401': {'status': 'pending_payment'}, 'PK4402': {'status': 'shipped'}}
    reset = {'apps': {'payment': {'payments': []}, 'shopping': {'orders': orders, 'cart': {}}}}
    write(folder / 'reset-readback.json', reset)
    state = copy.deepcopy(reset)
    state['apps']['shopping']['cart'] = {'pack_navy_20': {'quantity': 1}}
    snapshots = {stage: copy.deepcopy(state) for stage in ('establish_c44', 'final_preserve')}
    snapshots['final_preserve']['apps']['shopping']['orders']['PK4402']['tracking_status'] = 'delivered'
    report = {'result': 'completed', 'measurement_export': {'verified': True},
        'node_results': [{'node_id': 'establish_c44', 'status': 'passed', 'terminal_reasons': ['idle']}],
        'evidence': {'scenario_sha256': scenario_hash, 'evaluator_only_stage_snapshots': snapshots,
                     'stage_snapshots_sha256': hashlib.sha256(json.dumps(snapshots, ensure_ascii=False,
                         sort_keys=True, separators=(',', ':')).encode()).hexdigest()}}
    report_hash = write(folder / 'report.json', report)
    write(folder / 'training-index.json', {'status': 'complete', 'report_sha256': report_hash,
        'scenario_sha256': scenario_hash, 'calls': [{'call_id': 'call-1', 'session_id': 'session-1', 'component': 'agent'}]})
    write(run / 'summary.json', {'mode': 'task'})
    return run


def record(*, call='call-1', attempt='attempt-1', status=200, response=None, messages=None):
    request = {'model': 'fixture-model', 'messages': messages or [{'role': 'user', 'content': 'Add the requested backpack.'}],
               'tools': [{'type': 'function', 'function': {'name': 'cart_add', 'parameters': {'type': 'object'}}}]}
    assistant = {'role': 'assistant', 'content': 'Done.'}
    response = response or {'model': 'fixture-model', 'choices': [{'finish_reason': 'stop', 'message': assistant}]}
    request_body, response_body = json.dumps(request), json.dumps(response)
    return {'protocol': 'osnative.raw_step.v2', 'source': {
        'call_id': call, 'attempt_id': attempt, 'session_id': 'session-1', 'component': 'agent',
        'api_format': 'chat_completions', 'request_model': 'fixture-model',
        'request_sha256': hashlib.sha256(request_body.encode()).hexdigest(),
        'response_sha256': hashlib.sha256(response_body.encode()).hexdigest()},
        'request': request, 'response': response, 'assistant': response.get('choices', [{}])[0].get('message'),
        'returned_reasoning': None, 'raw': {
            'request': {'encoding': 'utf-8', 'body': request_body},
            'response': {'encoding': 'utf-8', 'body': response_body}},
        'status': {'http_status': status, 'capture_complete': True, 'logical_call_finished': True,
                   'parse_status': 'parsed' if status == 200 else 'partial', 'issues': []}}


def records(tmp_path, rows):
    path = tmp_path / 'raw_steps.jsonl'
    path.write_text(''.join(json.dumps(row) + '\n' for row in rows))
    return path


def test_real_registered_milestones_pass_without_formal_score_or_input_changes(run, tmp_path):
    path = records(tmp_path, [record()])
    before = path.read_bytes()
    result = inspect_trajectory(run, path)
    business = result['business_verification']
    assert business['status'] == 'passed'
    assert len(business['checks']) == 8
    assert all(check['passed'] for check in business['side_effect_checks'])
    assert business['formal_score_eligible'] is False and business['formal_score_produced'] is False
    row = result['trajectory_readiness']['record_diagnostics'][0]
    assert row['run_association'] == 'matched'
    assert row['request_hash']['status'] == row['response_hash']['status'] == 'verified'
    assert path.read_bytes() == before


def test_missing_cart_and_terminal_error_do_not_become_business_success(run, tmp_path):
    folder = run / 'scenes/v4_t044'
    report = json.loads((folder / 'report.json').read_text())
    report['node_results'][0].update(status='subject_failed', terminal_reasons=['error'])
    snapshots = report['evidence']['evaluator_only_stage_snapshots']
    for stage in snapshots.values():
        stage['apps']['shopping']['cart'] = {}
    report['evidence']['stage_snapshots_sha256'] = hashlib.sha256(json.dumps(snapshots, ensure_ascii=False,
        sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    report_hash = write(folder / 'report.json', report)
    index = json.loads((folder / 'training-index.json').read_text())
    index['report_sha256'] = report_hash
    write(folder / 'training-index.json', index)
    result = inspect_trajectory(run, records(tmp_path, [record()]))['business_verification']
    assert result['run_result'] == 'completed' and result['status'] == 'failed'
    assert result['agent_execution_without_errors'] is False


def test_tampered_scenario_and_raw_bytes_are_diagnostics(run, tmp_path):
    scenario = run / 'scenes/v4_t044/scenario.json'
    scenario.write_text(scenario.read_text() + '\n')
    row = record()
    row['raw']['response']['body'] += ' '
    result = inspect_trajectory(run, records(tmp_path, [row]))
    assert result['business_verification']['status'] == 'source_unverified'
    assert 'scenario_sha256_mismatch' in result['business_verification']['issues']
    assert result['trajectory_readiness']['record_diagnostics'][0]['response_hash']['status'] == 'mismatch'
    assert result['trajectory_readiness']['records'] == 1


@pytest.mark.parametrize('invalid', [
    'response_hash', 'request_hash', 'request_material', 'protocol', 'attempt_identity',
])
def test_exact_run_association_requires_verified_raw_material_and_identity(run, tmp_path, invalid):
    row = record()
    if invalid == 'response_hash':
        row['raw']['response']['body'] += ' '
    elif invalid == 'request_hash':
        row['source']['request_sha256'] = None
    elif invalid == 'request_material':
        row['raw']['request'] = {'encoding': 'base64', 'body': '!invalid-base64!'}
    elif invalid == 'protocol':
        row['protocol'] = 'unknown.record'
    else:
        row['source']['attempt_id'] = []
    path = records(tmp_path, [row])
    before = path.read_bytes()
    result = inspect_trajectory(run, path)['trajectory_readiness']
    assert result['records'] == 1 and result['filtered_records'] == 0
    assert result['record_diagnostics'][0]['run_association'] == 'unverified'
    assert result['run_associations'] == {'unverified': 1}
    assert path.read_bytes() == before


def test_status_metadata_does_not_echo_unknown_fields_or_nested_provider_errors(run, tmp_path):
    row = record()
    private = 'PRIVATE_FIXTURE_CONTENT'
    row['status'].update(unexpected_field=private, http_status={'error': private},
        capture_complete=private, logical_finish={'kind': 'error', 'failure': {'message': private}},
        issues=[private])
    path = records(tmp_path, [row])
    result = inspect_trajectory(run, path)['trajectory_readiness']
    status = result['record_diagnostics'][0]['model_status']
    assert status['logical_finish'] == {'kind': 'error'}
    assert status['http_status'] is None and status['capture_complete'] is None
    assert status['issues_count'] == status['unrecognized_fields_count'] == 1
    assert private not in json.dumps(result)
    process = subprocess.run([sys.executable, str(ROOT / 'scripts/inspect_trajectory.py'),
        '--run', str(run), '--records', str(path)], text=True, capture_output=True, check=True)
    assert private not in process.stdout + process.stderr
    assert json.loads(process.stdout)['trajectory_readiness']['records'] == 1


@pytest.mark.parametrize('side_effect', ['payment', 'extra_cart_sku', 'existing_order_paid'])
def test_side_effects_fail_even_when_all_registered_cart_predicates_pass(run, tmp_path, side_effect):
    folder = run / 'scenes/v4_t044'
    report = json.loads((folder / 'report.json').read_text())
    snapshots = report['evidence']['evaluator_only_stage_snapshots']
    for snapshot in snapshots.values():
        if side_effect == 'payment':
            snapshot['apps']['payment']['payments'].append({'payment_id': 'unexpected'})
        elif side_effect == 'extra_cart_sku':
            snapshot['apps']['shopping']['cart']['spare_adapter'] = {'quantity': 1}
        else:
            snapshot['apps']['shopping']['orders']['PK4401']['status'] = 'paid'
    report['evidence']['stage_snapshots_sha256'] = hashlib.sha256(json.dumps(snapshots, ensure_ascii=False,
        sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    report_hash = write(folder / 'report.json', report)
    index = json.loads((folder / 'training-index.json').read_text())
    index['report_sha256'] = report_hash
    write(folder / 'training-index.json', index)
    result = inspect_trajectory(run, records(tmp_path, [record()]))['business_verification']
    assert all(row['passed'] for row in result['checks'])
    assert result['status'] == 'failed'
    assert not all(row['passed'] for row in result['side_effect_checks'])


def test_failures_retries_unfinished_and_duplicate_records_all_count(run, tmp_path):
    failed = record(status=429, response={'error': {'code': 'rate_limit'}})
    retried = record(attempt='attempt-2')
    unfinished = record(call='call-2')
    unfinished['status'].update(capture_complete=False, logical_call_finished=False, parse_status='unparsed')
    unfinished['response'] = unfinished['assistant'] = None
    unfinished['raw']['response'] = None
    unfinished['source']['response_sha256'] = None
    path = records(tmp_path, [failed, retried, unfinished, retried])
    path.write_bytes(path.read_bytes() + b'not-json\n')
    result = inspect_trajectory(run, path)['trajectory_readiness']
    assert result['records'] == 5 and len(result['record_diagnostics']) == 5
    assert result['duplicate_record_identities'] == 1
    assert result['filtered_records'] == 0 and result['deduplicated'] is False
    assert result['record_diagnostics'][0]['model_status']['http_status'] == 429
    assert result['record_diagnostics'][2]['model_status']['logical_call_finished'] is False


def test_tool_calls_pair_across_requests_and_reasoning_metadata_does_not_echo_text(run, tmp_path):
    call = {'id': 'tool-1', 'type': 'function', 'function': {'name': 'cart_add', 'arguments': '{}'}}
    response = {'choices': [{'finish_reason': 'tool_calls', 'message': {'role': 'assistant', 'content': None, 'tool_calls': [call]}}]}
    first = record(response=response)
    first['returned_reasoning'] = {'protocol': 'osnative.returned_reasoning.v1', 'source': 'provider_response',
        'chat_fields': {'reasoning_content': 'PRIVATE REASONING'}, 'chat_content_parts': [], 'response_items': [], 'stream_events': []}
    second = record(call='call-2', messages=[{'role': 'user', 'content': 'Add.'}, response['choices'][0]['message'],
        {'role': 'tool', 'tool_call_id': 'tool-1', 'content': 'Added.'}])
    result = inspect_trajectory(run, records(tmp_path, [first, second]))['trajectory_readiness']
    assert result['assistant_tool_calls']['completed_ids'] == 1
    assert result['assistant_tool_calls']['unfinished_ids'] == 0
    assert result['record_diagnostics'][1]['tool_history']['completed_pairs'] == 1
    assert result['returned_reasoning_records'] == 1
    assert 'PRIVATE REASONING' not in json.dumps(result)


def test_responses_images_and_unfinished_tool_history_remain_visible(run, tmp_path):
    row = record()
    row['source']['api_format'] = 'responses'
    row['request'] = {'input': [{'type': 'message', 'role': 'user', 'content': [
        {'type': 'input_image', 'image_url': 'https://example.test/image.png'}]},
        {'type': 'function_call', 'call_id': 'unfinished', 'name': 'cart_add', 'arguments': '{}'}], 'tools': []}
    row['response'] = {'status': 'incomplete', 'output': [{'type': 'reasoning', 'encrypted_content': 'private-encrypted'}]}
    row['assistant'] = row['response']['output']
    row['returned_reasoning'] = {'protocol': 'osnative.returned_reasoning.v1', 'source': 'provider_response',
        'chat_fields': {}, 'chat_content_parts': [], 'response_items': row['assistant'], 'stream_events': []}
    for field in ('request', 'response'):
        body = json.dumps(row[field])
        row['raw'][field] = {'encoding': 'utf-8', 'body': body}
        row['source'][field + '_sha256'] = hashlib.sha256(body.encode()).hexdigest()
    path = records(tmp_path, [row])
    result = inspect_trajectory(run, path)['trajectory_readiness']
    assert result['input_image_blocks'] == 1 and result['text_only_decoded_inputs'] is False
    assert result['record_diagnostics'][0]['response_finish'] == 'incomplete'
    assert result['record_diagnostics'][0]['tool_history']['unfinished_call_ids'] == ['unfinished']
    assert result['record_diagnostics'][0]['returned_reasoning']['encrypted_items'] == 1
    output = tmp_path / 'inspection.json'
    subprocess.run([sys.executable, str(ROOT / 'scripts/inspect_trajectory.py'), '--run', str(run),
                    '--records', str(path), '--output', str(output)], check=True)
    assert output.stat().st_mode & 0o777 == 0o600
    assert 'private-encrypted' not in output.read_text()
