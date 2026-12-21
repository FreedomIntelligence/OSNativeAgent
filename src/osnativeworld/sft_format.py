"""Provider message normalization and model-template completion masking.

Independent of run directories, worker scheduling and score implementations.
"""
import copy
import hashlib
import json


def _reasoning(value):
    """Use only explicitly returned text, never summaries/encrypted/provider IDs."""
    if not isinstance(value, dict):
        return ''
    texts = []
    fields = value.get('chat_fields', {})
    for key in ('reasoning_content', 'reasoning_text', 'reasoning'):
        item = fields.get(key) if isinstance(fields, dict) else None
        if isinstance(item, str):
            texts.append(item)
    for part in value.get('chat_content_parts', []):
        if isinstance(part, dict) and part.get('type') in {'thinking', 'reasoning', 'reasoning_text'}:
            text = part.get('thinking', part.get('text'))
            if isinstance(text, str):
                texts.append(text)
    for item in value.get('response_items', []):
        if not isinstance(item, dict):
            continue
        if item.get('type') == 'thinking' and isinstance(item.get('text'), str):
            texts.append(item['text'])
        for part in item.get('content', []):
            if isinstance(part, dict) and part.get('type') == 'reasoning_text' and isinstance(part.get('text'), str):
                texts.append(part['text'])
    return '\n'.join(dict.fromkeys(text for text in texts if text.strip()))


def _content(content):
    if content is None:
        return ''
    if isinstance(content, str):
        return content
    if not isinstance(content, list):
        raise ValueError('unsupported_message_content')
    text = []
    for part in content:
        if not isinstance(part, dict) or part.get('type') not in {'text', 'input_text', 'output_text'} or not isinstance(part.get('text'), str):
            raise ValueError('requires_multimodal_trainer')
        text.append(part['text'])
    return ''.join(text)


def _call(call):
    function = call.get('function', call)
    if not isinstance(function, dict) or not isinstance(function.get('name'), str):
        raise ValueError('invalid_tool_call')
    arguments = function.get('arguments')
    if isinstance(arguments, str):
        try:
            arguments = json.loads(arguments)
        except ValueError:
            raise ValueError('invalid_tool_arguments') from None
    if not isinstance(arguments, dict):
        raise ValueError('tool_arguments_must_be_object')
    # Responses output item IDs differ from the call_id used by tool results.
    identity = call.get('call_id', call.get('id'))
    if not isinstance(identity, str) or not identity:
        raise ValueError('missing_tool_call_id')
    return {'id': identity, 'type': 'function', 'function': {'name': function['name'], 'arguments': arguments}}


def _message(message):
    role = message.get('role')
    if role not in {'system', 'developer', 'user', 'assistant', 'tool'}:
        raise ValueError('unsupported_message_role')
    if message.get('refusal'):
        raise ValueError('refused_completion')
    result = {'role': role, 'content': _content(message.get('content'))}
    if message.get('tool_calls'):
        result['tool_calls'] = [_call(call) for call in message['tool_calls']]
    if role == 'tool':
        result['tool_call_id'] = message.get('tool_call_id')
    return result


def _responses(items):
    if isinstance(items, str):
        return [{'role': 'user', 'content': items}]
    if not isinstance(items, list):
        raise ValueError('unsupported_responses_context')
    messages = []
    for item in items:
        if not isinstance(item, dict):
            raise ValueError('unsupported_responses_context')
        kind = item.get('type')
        if kind in {'reasoning', 'thinking', 'redacted_thinking'}:
            continue
        if kind == 'function_call':
            call = _call(item)
            if messages and messages[-1]['role'] == 'assistant':
                messages[-1].setdefault('tool_calls', []).append(call)
            else:
                messages.append({'role': 'assistant', 'content': '', 'tool_calls': [call]})
        elif kind == 'function_call_output':
            messages.append({'role': 'tool', 'tool_call_id': item.get('call_id'), 'content': _content(item.get('output'))})
        elif kind in {None, 'message'} and 'role' in item:
            messages.append(_message(item))
        else:
            raise ValueError('unsupported_responses_item')
    return messages


def _tool_context(prompt, completion, tools):
    pending, seen = {}, set()
    for message in prompt:
        if message['role'] == 'tool':
            identity = message.get('tool_call_id')
            if identity not in pending:
                raise ValueError('orphan_tool_result')
            message['name'] = pending.pop(identity)
        else:
            if pending:
                raise ValueError('missing_tool_result')
            for call in message.get('tool_calls', []):
                if call['id'] in seen:
                    raise ValueError('duplicate_tool_call_id')
                seen.add(call['id'])
                pending[call['id']] = call['function']['name']
    if pending:
        raise ValueError('missing_tool_result')
    available = {tool['function']['name'] for tool in tools}
    for call in completion[0].get('tool_calls', []):
        if call['id'] in seen or call['function']['name'] not in available:
            raise ValueError('completion_tool_identity_or_schema_missing')
        seen.add(call['id'])


def convert_native(native, *, reasoning='answer'):
    if reasoning not in {'answer', 'think'}:
        raise ValueError('unsupported_reasoning_encoding')
    if native['api_format'] == 'chat_completions':
        prompt = [_message(message) for message in native['prompt']]
        answer = native.get('answer_completion')
        if not isinstance(answer, list) or len(answer) != 1:
            raise ValueError('unsupported_completion')
        completion = [_message(answer[0])]
        tools = copy.deepcopy(native.get('tools', []))
    elif native['api_format'] == 'responses':
        if native.get('previous_response_id') or native.get('conversation'):
            raise ValueError('implicit_provider_history_unavailable')
        prompt = _responses(native['input'])
        if native.get('instructions'):
            prompt.insert(0, {'role': 'system', 'content': _content(native['instructions'])})
        converted = _responses(native.get('answer_output'))
        # One HTTP completion may contain text and several function calls. Keep
        # them in the current assistant message, never supervise prompt history.
        if not converted or any(message['role'] != 'assistant' for message in converted):
            raise ValueError('unsupported_completion')
        completion = [{'role': 'assistant', 'content': ''.join(message['content'] for message in converted)}]
        calls = [call for message in converted for call in message.get('tool_calls', [])]
        if calls:
            completion[0]['tool_calls'] = calls
        tools = []
        for tool in native.get('tools', []):
            if tool.get('type') != 'function':
                raise ValueError('unsupported_provider_tool')
            tools.append({'type': 'function', 'function': {key: value for key, value in tool.items() if key != 'type'}})
    else:
        raise ValueError('unsupported_api')
    if not prompt or completion[0]['role'] != 'assistant' or (not completion[0]['content'] and not completion[0].get('tool_calls')):
        raise ValueError('empty_or_invalid_completion')
    for tool in tools:
        if not isinstance(tool, dict) or tool.get('type') != 'function' or not isinstance(tool.get('function'), dict) or not isinstance(tool['function'].get('parameters'), dict):
            raise ValueError('invalid_tool_schema')
    text = _reasoning(native.get('returned_reasoning'))
    if reasoning == 'think' and text:
        completion[0]['content'] = '<think>\n' + text + '\n</think>\n' + completion[0]['content']
    _tool_context(prompt, completion, tools)
    return {'prompt': prompt, 'completion': completion, 'tools': tools}, bool(text)


def _canonical_example(example):
    value = copy.deepcopy(example)
    identities = {}
    for message in value['prompt'] + value['completion']:
        for call in message.get('tool_calls', []):
            identities.setdefault(call['id'], f'tool_{len(identities)}')
            call['id'] = identities[call['id']]
        if message.get('tool_call_id') in identities:
            message['tool_call_id'] = identities[message['tool_call_id']]
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()


def tokenize_completion(example, tokenizer, *, max_length=None):
    """Use the chosen model's own tool-aware template; mask every prompt token.

    Never guess template boundaries. A template that changes the prefix must be
    adapted explicitly before training. No truncation silently loses completion.
    """
    prompt = tokenizer.apply_chat_template(example['prompt'], tools=example['tools'], tokenize=True, add_generation_prompt=True)
    full = tokenizer.apply_chat_template(example['prompt'] + example['completion'], tools=example['tools'], tokenize=True, add_generation_prompt=False)
    if not isinstance(prompt, list) or not isinstance(full, list) or full[:len(prompt)] != prompt or len(full) <= len(prompt):
        raise ValueError('Chat template does not expose a verifiable completion boundary')
    if max_length is not None and len(full) > max_length:
        raise ValueError('Example exceeds max_length; completion was not truncated')
    return {'input_ids': full, 'attention_mask': [1] * len(full),
            'labels': [-100] * len(prompt) + full[len(prompt):]}
