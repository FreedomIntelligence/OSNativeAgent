"""Successful scene labels, group splits, tool/reasoning encoding and loss masks."""
import copy
import hashlib
import json
from pathlib import Path

import pytest

from osnativeworld.sft_dataset import collection_records, prepare_dataset, quality_issue
from osnativeworld.sft_format import convert_native, tokenize_completion


def row(group='family-a', *, api='chat_completions', role='training', text='Do this task'):
    tools = [{'type': 'function', 'function': {'name': 'lookup', 'parameters': {'type': 'object'}}}]
    prompt = [{'role': 'system', 'content': 'Use tools'}, {'role': 'user', 'content': text},
              {'role': 'assistant', 'content': '', 'tool_calls': [{'id': 'prior', 'function': {'name': 'lookup', 'arguments': '{"q":"old"}'}}]},
              {'role': 'tool', 'tool_call_id': 'prior', 'content': 'Earlier result'}]
    answer = {'role': 'assistant', 'content': '', 'tool_calls': [{'id': 'current', 'function': {'name': 'lookup', 'arguments': '{"q":"new"}'}}]}
    native = {'api_format': api, 'prompt': prompt, 'answer_completion': [answer], 'tools': tools,
              'returned_reasoning': {'chat_fields': {'reasoning_content': 'Returned thinking', 'reasoning_summary': 'Do not train summary'}}}
    response = {'choices': [{'finish_reason': 'tool_calls', 'message': answer}]}
    if api == 'responses':
        native = {'api_format': api, 'instructions': 'Use tools', 'input': [
            {'role': 'user', 'content': text}, {'type': 'function_call', 'id': 'fc_prior', 'call_id': 'prior', 'name': 'lookup', 'arguments': '{"q":"old"}'},
            {'type': 'function_call_output', 'call_id': 'prior', 'output': 'Earlier result'}],
            'answer_output': [{'type': 'function_call', 'id': 'fc_current', 'call_id': 'current', 'name': 'lookup', 'arguments': '{"q":"new"}'}],
            'tools': [{'type': 'function', 'name': 'lookup', 'parameters': {'type': 'object'}}],
            'returned_reasoning': {'response_items': [{'type': 'reasoning', 'encrypted_content': 'secret',
                'summary': [{'type': 'summary_text', 'text': 'Not returned thinking'}], 'content': [{'type': 'reasoning_text', 'text': 'Returned thinking'}]}]}}
        response = {'status': 'completed'}
    return {'protocol': 'osnative.pipeline_record.v1', 'record': {
        'source': {'component': 'agent', 'api_format': api, 'call_id': 'call', 'attempt_id': 'final'},
        'status': {'http_status': 200, 'capture_complete': True, 'logical_call_finished': True,
                   'parse_status': 'parsed', 'issues': [], 'is_final_attempt': True}, 'response': response},
        'native_example': native, 'metadata': {'issues': [], 'run_association': {'status': 'matched', 'matches': [{'scene': {
            'scenario_id': group + '-scene', 'run_id': 'run', 'split_group': group, 'source_dataset_role': role,
            'execution_valid': True, 'score_source_verified': True, 'task_ids': ['first', 'second'],
            'score': {'status': 'complete', 'tasks': [{'task_id': task, 'score': 1, 'evaluation_status': 'complete'} for task in ('first', 'second')]}}}]}}}


def records(tmp_path, rows):
    tmp_path.mkdir(parents=True, exist_ok=True)
    path = tmp_path / 'records.jsonl'
    path.write_text(''.join(json.dumps(value, ensure_ascii=False) + '\n' for value in rows))
    (tmp_path / 'manifest.json').write_text(json.dumps({'protocol': 'osnative.pipeline_records_manifest.v1',
        'output_sha256': {'records.jsonl': hashlib.sha256(path.read_bytes()).hexdigest()}}))
    return path


def output_rows(path):
    return [json.loads(line) for split in ('train', 'validation', 'test') for line in (path / f'{split}.jsonl').read_text().splitlines()]


@pytest.mark.parametrize('api', ['chat_completions', 'responses'])
def test_format_keeps_tools_history_and_only_returned_clear_reasoning(api):
    native = row(api=api)['native_example']
    answer, has_reasoning = convert_native(native)
    thought, _ = convert_native(native, reasoning='think')
    assert has_reasoning
    assert answer['prompt'][-1] == {'role': 'tool', 'content': 'Earlier result', 'tool_call_id': 'prior', 'name': 'lookup'}
    assert answer['completion'][0]['tool_calls'][0]['function']['arguments'] == {'q': 'new'}
    assert thought['completion'][0]['content'] == '<think>\nReturned thinking\n</think>\n'
    assert answer['completion'][0]['content'] == ''
    assert 'summary' not in json.dumps(thought).lower() and 'secret' not in json.dumps(thought)


@pytest.mark.parametrize('change,reason', [
    (lambda r: r['record']['source'].update(component='routing'), 'auxiliary_component'),
    (lambda r: r['record']['status'].update(is_final_attempt=False), 'not_verified_final_attempt'),
    (lambda r: r['record']['status'].update(http_status=503), 'incomplete_or_failed_attempt'),
    (lambda r: r['record']['status'].update(capture_complete=False), 'incomplete_or_failed_attempt'),
    (lambda r: r['metadata']['run_association']['matches'][0]['scene'].update(score_source_verified=False), 'invalid_execution_or_score_source'),
    (lambda r: r['metadata']['run_association']['matches'][0]['scene']['score']['tasks'][1].update(score=0), 'scene_not_fully_successful'),
    (lambda r: r['metadata']['run_association']['matches'][0]['scene']['score']['tasks'].pop(), 'scene_not_fully_successful'),
    (lambda r: r['metadata']['run_association']['matches'][0]['scene'].update(source_dataset_role='evaluation'), 'evaluation_or_unknown_dataset_role'),
])
def test_quality_requires_complete_success_for_every_task_in_session(change, reason):
    value = row()
    change(value)
    assert quality_issue(value) == reason


def test_template_splits_and_id_normalized_dedupe_prevent_leakage(tmp_path):
    values = [row(f'family-{i}', text=f'Task {i}') for i in range(4)]
    duplicate = copy.deepcopy(values[0])
    duplicate['metadata']['run_association']['matches'][0]['scene']['split_group'] = 'other-family'
    duplicate['native_example']['prompt'][2]['tool_calls'][0]['id'] = 'other-prior'
    duplicate['native_example']['prompt'][3]['tool_call_id'] = 'other-prior'
    duplicate['native_example']['answer_completion'][0]['tool_calls'][0]['id'] = 'other-current'
    same_family = row('family-0', text='A different variant')
    source = records(tmp_path / 'input', values + [duplicate, same_family])
    result = prepare_dataset([source], tmp_path / 'dataset', reasoning='think')
    assert result['selected'] == 5 and result['rejection_reasons'] == {'duplicate': 1}
    assert result['group_assignment']['family-0'] == result['group_assignment']['other-family']
    assert all(result['splits'][split] for split in ('train', 'validation', 'test'))
    material = output_rows(tmp_path / 'dataset')
    assert all(example['metadata']['loss_scope'] == 'current_completion' for example in material)
    assert len({example['metadata']['example_id'] for example in material}) == 5
    for split in ('train', 'validation', 'test'):
        for line in (tmp_path / f'dataset/{split}.jsonl').read_text().splitlines():
            assert result['group_assignment'][json.loads(line)['metadata']['split_group']] == split


def test_evaluation_opt_in_forces_duplicate_connected_training_family_to_test(tmp_path):
    training, evaluation = row('training'), row('evaluation', role='evaluation')
    source = records(tmp_path / 'input', [training, evaluation])
    excluded = prepare_dataset([source], tmp_path / 'excluded')
    assert excluded['rejection_reasons'] == {'evaluation_or_unknown_dataset_role': 1}
    included = prepare_dataset([source], tmp_path / 'included', include_evaluation=True)
    assert included['splits'] == {'train': 0, 'validation': 0, 'test': 1}
    assert set(included['group_assignment'].values()) == {'test'}


def test_input_hashes_and_collected_relative_references_are_checked(tmp_path):
    source = records(tmp_path / 'collection/worker', [row()])
    collection = tmp_path / 'collection/collection.json'
    collection.write_text(json.dumps({'protocol': 'osnative.training_collection.v1', 'archives': [{
        'status': 'complete', 'records': 'worker/records.jsonl', 'records_sha256': hashlib.sha256(source.read_bytes()).hexdigest()}]}))
    assert collection_records(collection) == [source]
    source.write_text('{}\n')
    with pytest.raises(ValueError, match='changed'):
        collection_records(collection)
    with pytest.raises(ValueError, match='hash check'):
        prepare_dataset([source], tmp_path / 'output')
    assert not (tmp_path / 'output').exists()


@pytest.mark.parametrize('case', ['image', 'implicit_history', 'orphan', 'missing_result'])
def test_unsupported_context_is_rejected_instead_of_training_incomplete_prompts(case):
    native = row(api='responses' if case == 'implicit_history' else 'chat_completions')['native_example']
    if case == 'image':
        native['prompt'][1]['content'] = [{'type': 'image_url', 'image_url': {'url': 'data:image/png;base64,AAAA'}}]
    elif case == 'implicit_history':
        native['previous_response_id'] = 'provider-only-context'
    elif case == 'orphan':
        native['prompt'][3]['tool_call_id'] = 'absent'
    else:
        native['prompt'].pop()
    with pytest.raises(ValueError):
        convert_native(native)


class Template:
    def apply_chat_template(self, messages, *, tools, tokenize, add_generation_prompt):
        rendered = json.dumps(tools, sort_keys=True)
        for message in messages:
            rendered += '[' + message['role'] + ']' + json.dumps(message, sort_keys=True) + '[end]'
        if add_generation_prompt:
            rendered += '[assistant]'
        return list(rendered.encode())


def test_loss_masks_all_history_including_prior_assistant_and_tool_result():
    example, _ = convert_native(row()['native_example'], reasoning='think')
    tokenizer = Template()
    prompt = tokenizer.apply_chat_template(example['prompt'], tools=example['tools'], tokenize=True, add_generation_prompt=True)
    encoded = tokenize_completion(example, tokenizer)
    assert encoded['labels'][:len(prompt)] == [-100] * len(prompt)
    assert encoded['labels'][len(prompt):] == encoded['input_ids'][len(prompt):]
    assert len(encoded['labels']) == len(encoded['attention_mask'])
    with pytest.raises(ValueError, match='not truncated'):
        tokenize_completion(example, tokenizer, max_length=10)
    class BadTemplate(Template):
        def apply_chat_template(self, messages, **kwargs):
            return [len(messages)] + super().apply_chat_template(messages, **kwargs)
    with pytest.raises(ValueError, match='boundary'):
        tokenize_completion(example, BadTemplate())
