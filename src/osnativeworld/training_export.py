"""Export every captured model attempt without quality or outcome filtering."""
from __future__ import annotations

import argparse
import base64
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
from typing import Any


class ParseError(ValueError):
    """A diagnostic for content that cannot be fully normalized."""


def _require(condition: bool, reason: str) -> None:
    if not condition:
        raise ParseError(reason)


def _json(data: bytes | str, reason: str) -> Any:
    def unique_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError('duplicate JSON key')
            result[key] = value
        return result

    def invalid_constant(_: str) -> Any:
        raise ValueError('non-finite JSON number')

    try:
        return json.loads(data, object_pairs_hook=unique_keys, parse_constant=invalid_constant)
    except (ValueError, UnicodeError, RecursionError):
        raise ParseError(reason) from None


def _sse(data: bytes) -> list[tuple[str | None, dict[str, Any] | str]]:
    try:
        wire = data.decode('utf-8').replace('\r\n', '\n').replace('\r', '\n')
    except UnicodeError:
        raise ParseError('invalid_response_encoding') from None
    blocks = wire.split('\n\n')
    _require(not blocks[-1].strip(), 'incomplete_sse_frame')
    frames = []
    for block in blocks[:-1]:
        event = None
        values = []
        for line in block.split('\n'):
            if not line or line.startswith(':'):
                continue
            field, separator, value = line.partition(':')
            if not separator:
                value = ''
            if value.startswith(' '):
                value = value[1:]
            if field == 'data':
                values.append(value)
            elif field == 'event':
                event = value
            else:
                _require(field in {'id', 'retry'}, 'unsupported_sse_field')
        if not values:
            continue
        payload = '\n'.join(values)
        if payload == '[DONE]':
            frames.append((event, payload))
        else:
            decoded = _json(payload, 'invalid_sse_json')
            _require(isinstance(decoded, dict), 'invalid_sse_json')
            frames.append((event, decoded))
    _require(bool(frames), 'empty_response')
    return frames


def _tool_calls(calls: Any) -> None:
    _require(isinstance(calls, list) and bool(calls), 'invalid_tool_calls')
    ids = set()
    for call in calls:
        _require(isinstance(call, dict) and call.get('type') == 'function'
                 and isinstance(call.get('id'), str) and bool(call['id']), 'unsupported_tool_call')
        _require(call['id'] not in ids, 'duplicate_tool_call_id')
        ids.add(call['id'])
        function = call.get('function')
        _require(isinstance(function, dict) and isinstance(function.get('name'), str)
                 and bool(function['name']) and isinstance(function.get('arguments'), str), 'invalid_tool_call')
        _require(isinstance(_json(function['arguments'], 'invalid_tool_arguments'), dict), 'invalid_tool_arguments')


_CHAT_REASONING_FIELDS = {'reasoning_content', 'reasoning', 'thinking', 'reasoning_details'}
_REASONING_PART_TYPES = {'reasoning', 'reasoning_text', 'reasoning_content', 'thinking', 'redacted_thinking'}


def _is_reasoning_part(part: Any) -> bool:
    return (isinstance(part, dict) and isinstance(part.get('type'), str)
            and part['type'] in _REASONING_PART_TYPES)


def _chat_content(content: Any) -> None:
    _require(content is None or isinstance(content, (str, list)), 'unsupported_response_content')
    if isinstance(content, list):
        for part in content:
            _require(isinstance(part, dict), 'unsupported_response_content')
            if not _is_reasoning_part(part):
                _require(part.get('type') in ('text', 'output_text')
                         and isinstance(part.get('text'), str), 'unsupported_response_content')


def _has_answer(content: Any) -> bool:
    if isinstance(content, str):
        return bool(content)
    return isinstance(content, list) and any(
        isinstance(part, dict) and part.get('type') in ('text', 'output_text')
        and bool(part.get('text')) for part in content)


def _chat_response(response: Any) -> tuple[dict[str, Any], str]:
    _require(isinstance(response, dict) and 'error' not in response, 'invalid_chat_response')
    choices = response.get('choices')
    _require(isinstance(choices, list) and len(choices) == 1, 'unsupported_response_choices')
    choice = choices[0]
    _require(isinstance(choice, dict) and choice.get('index', 0) == 0, 'unsupported_response_choices')
    finish = choice.get('finish_reason')
    _require(isinstance(finish, str) and finish in {'stop', 'tool_calls'}, 'unsuccessful_response_finish')
    message = choice.get('message')
    _require(isinstance(message, dict) and message.get('role') == 'assistant', 'invalid_assistant_message')
    _require(set(message) <= {'role', 'content', 'tool_calls', 'refusal'} | _CHAT_REASONING_FIELDS,
             'unsupported_response_content')
    _require(message.get('refusal') in (None, ''), 'response_refusal')
    _chat_content(message.get('content'))
    if 'tool_calls' in message:
        _tool_calls(message['tool_calls'])
    _require(_has_answer(message.get('content')) or bool(message.get('tool_calls')), 'empty_assistant_output')
    _require(finish != 'tool_calls' or bool(message.get('tool_calls')), 'invalid_tool_calls')
    return message, finish


def _chat_stream(data: bytes, issues: list[str] | None = None) -> dict[str, Any]:
    frames = _sse(data)
    _require(frames[-1][1] == '[DONE]' and sum(value == '[DONE]' for _, value in frames) == 1,
             'missing_or_duplicate_sse_done')
    result: dict[str, Any] = {'object': 'chat.completion'}
    message: dict[str, Any] = {'role': 'assistant', 'content': None}
    tools: dict[int, dict[str, Any]] = {}
    changing_metadata = set()
    finish = None
    for _, chunk in frames[:-1]:
        _require(isinstance(chunk, dict) and 'error' not in chunk, 'invalid_chat_chunk')
        for field in ('id', 'model', 'created', 'system_fingerprint', 'service_tier'):
            if field in chunk:
                if field in changing_metadata:
                    continue
                if field in result and result[field] != chunk[field]:
                    _require(field in {'id', 'created'}, 'inconsistent_chat_chunks')
                    # Per-packet provider IDs/timestamps cannot identify a
                    # canonical final value. Keep raw frames and diagnose the
                    # change while assembling this same HTTP attempt's deltas.
                    changing_metadata.add(field)
                    result.pop(field)
                    if issues is not None:
                        issues.append('chat_chunk_' + field + '_changed')
                else:
                    result[field] = chunk[field]
        if chunk.get('usage') is not None:
            _require('usage' not in result, 'duplicate_response_usage')
            result['usage'] = chunk['usage']
        choices = chunk.get('choices')
        _require(isinstance(choices, list) and len(choices) <= 1, 'unsupported_response_choices')
        if not choices:
            continue
        choice = choices[0]
        _require(isinstance(choice, dict) and choice.get('index', 0) == 0, 'unsupported_response_choices')
        delta = choice.get('delta')
        _require(isinstance(delta, dict), 'invalid_chat_chunk')
        _require(set(delta) <= {'role', 'content', 'tool_calls', 'refusal'} | _CHAT_REASONING_FIELDS,
                 'unsupported_response_content')
        _require(delta.get('role', 'assistant') == 'assistant', 'invalid_assistant_message')
        _require(delta.get('refusal') in (None, ''), 'response_refusal')
        _require(finish is None or not any(value for value in delta.values()), 'output_after_finish')
        for field in ('content', *sorted(_CHAT_REASONING_FIELDS)):
            value = delta.get(field)
            if value is not None:
                if field == 'content':
                    _chat_content(value)
                previous = message.get(field)
                if previous is None:
                    message[field] = value
                elif isinstance(previous, str) and isinstance(value, str):
                    message[field] = previous + value
                elif isinstance(previous, list) and isinstance(value, list):
                    message[field] = previous + value
                else:
                    # Unknown structured delta merge rules cannot establish a
                    # final assistant field. The exact events remain available.
                    _require(False, 'unsupported_reasoning_delta' if field in _CHAT_REASONING_FIELDS
                             else 'unsupported_response_content')
        if 'tool_calls' in delta:
            _require(isinstance(delta['tool_calls'], list), 'invalid_tool_calls')
            for fragment in delta['tool_calls']:
                _require(isinstance(fragment, dict) and type(fragment.get('index')) is int
                         and fragment['index'] >= 0, 'invalid_tool_call_index')
                _require(set(fragment) <= {'index', 'id', 'type', 'function'}, 'unsupported_tool_call')
                call = tools.setdefault(fragment['index'], {'id': '', 'type': 'function', 'function': {'name': '', 'arguments': ''}})
                _require(fragment.get('type', 'function') == 'function', 'unsupported_tool_call')
                if 'id' in fragment:
                    _require(isinstance(fragment['id'], str), 'invalid_tool_call')
                    call['id'] += fragment['id']
                function = fragment.get('function', {})
                _require(isinstance(function, dict) and set(function) <= {'name', 'arguments'}, 'invalid_tool_call')
                for field in ('name', 'arguments'):
                    if field in function:
                        _require(isinstance(function[field], str), 'invalid_tool_call')
                        call['function'][field] += function[field]
        if choice.get('finish_reason') is not None:
            _require(finish is None, 'duplicate_response_finish')
            finish = choice['finish_reason']
    if tools:
        _require(sorted(tools) == list(range(len(tools))), 'invalid_tool_call_index')
        message['tool_calls'] = [tools[index] for index in sorted(tools)]
    result['choices'] = [{'index': 0, 'message': message, 'finish_reason': finish}]
    _chat_response(result)
    return result


def _responses_response(response: Any) -> list[dict[str, Any]]:
    _require(isinstance(response, dict) and response.get('status') == 'completed'
             and response.get('error') is None and response.get('incomplete_details') is None,
             'unsuccessful_response_finish')
    output = response.get('output')
    _require(isinstance(output, list) and bool(output), 'empty_assistant_output')
    visible = False
    call_ids = set()
    for item in output:
        _require(isinstance(item, dict), 'unsupported_response_content')
        kind = item.get('type')
        if kind == 'message':
            _require(item.get('role') == 'assistant' and item.get('status', 'completed') == 'completed',
                     'invalid_assistant_message')
            content = item.get('content')
            _require(isinstance(content, list), 'unsupported_response_content')
            for part in content:
                _require(isinstance(part, dict) and part.get('type') == 'output_text'
                         and isinstance(part.get('text'), str), 'unsupported_response_content')
                visible |= bool(part['text'])
        elif kind == 'function_call':
            _require(item.get('status', 'completed') == 'completed', 'invalid_tool_call')
            _tool_calls([{'id': item.get('call_id'), 'type': 'function',
                          'function': {'name': item.get('name'), 'arguments': item.get('arguments')}}])
            _require(item['call_id'] not in call_ids, 'duplicate_tool_call_id')
            call_ids.add(item['call_id'])
            visible = True
        else:
            _require(kind == 'reasoning', 'unsupported_response_content')
    _require(visible, 'empty_assistant_output')
    return output


_RESPONSES_EVENTS = {
    'response.created', 'response.in_progress', 'response.completed',
    'response.output_item.added', 'response.output_item.done',
    'response.content_part.added', 'response.content_part.done',
    'response.output_text.delta', 'response.output_text.done', 'response.output_text.annotation.added',
    'response.function_call_arguments.delta', 'response.function_call_arguments.done',
    'response.reasoning_summary_part.added', 'response.reasoning_summary_part.done',
    'response.reasoning_summary_text.delta', 'response.reasoning_summary_text.done',
    'response.reasoning_text.delta', 'response.reasoning_text.done',
}


def _response(api_format: str, content_type: str, body: bytes, *,
              issues: list[str] | None = None) -> tuple[dict[str, Any], Any, str, str | None]:
    _require(isinstance(api_format, str) and api_format in {'chat_completions', 'responses'},
             'unsupported_api_format')
    stream = 'text/event-stream' in content_type.lower()
    if api_format == 'chat_completions':
        response = _chat_stream(body, issues) if stream else _json(body, 'invalid_response_json')
        assistant, finish = _chat_response(response)
    else:
        if stream:
            frames = _sse(body)
            sentinels = [index for index, (_, value) in enumerate(frames) if value == '[DONE]']
            _require(not sentinels or sentinels == [len(frames) - 1], 'invalid_sse_done_order')
            completed = []
            for event, value in frames:
                if value == '[DONE]':
                    continue
                _require(isinstance(value, dict), 'invalid_responses_event')
                kind = value.get('type') or event
                _require(isinstance(kind, str) and kind.startswith('response.'), 'unsupported_responses_event')
                _require(event in (None, kind), 'inconsistent_responses_event')
                _require(kind not in {'response.failed', 'response.incomplete', 'response.error'},
                         'unsuccessful_response_finish')
                _require(kind in _RESPONSES_EVENTS, 'unsupported_responses_event')
                if kind == 'response.completed':
                    completed.append(value.get('response'))
                else:
                    _require(not completed, 'output_after_finish')
            _require(len(completed) == 1, 'missing_or_duplicate_response_completed')
            response = completed[0]
        else:
            response = _json(body, 'invalid_response_json')
        assistant = _responses_response(response)
        finish = None
    return response, assistant, 'sse' if stream else 'json', finish


def _complete_sse_frames(data: bytes) -> list[tuple[int, str | None, dict[str, Any] | str]]:
    """Read valid complete frames, leaving every incomplete tail byte in raw.

    Parsing each delimited frame independently also keeps earlier reasoning
    when a cancelled stream ends midway through a UTF-8 character or JSON item.
    """
    blocks = data.replace(b'\r\n', b'\n').replace(b'\r', b'\n').split(b'\n\n')
    result = []
    for index, block in enumerate(blocks[:-1]):
        try:
            frames = _sse(block + b'\n\n')
        except ParseError:
            continue
        result.extend((index, event, value) for event, value in frames)
    return result


def _returned_reasoning(api_format: Any, response: Any, assistant: Any,
                        body: bytes | None = None, content_type: str = '') -> dict[str, Any] | None:
    """Expose only reasoning actually returned by the provider, without decoding it.

    Summaries, text, structured fields and encrypted payloads keep their native
    types. SSE events are evidence, not invented final items or training labels.
    SDK model_chunk events are deliberately outside this view.
    """
    fields = {}
    parts = []
    items = []
    events = []
    if api_format == 'chat_completions' and isinstance(assistant, dict):
        fields = {key: value for key, value in assistant.items() if key in _CHAT_REASONING_FIELDS}
        content = assistant.get('content')
        if isinstance(content, list):
            parts = [part for part in content if _is_reasoning_part(part)]
    elif api_format == 'responses':
        output = response.get('output') if isinstance(response, dict) else assistant
        if isinstance(output, list):
            items = [item for item in output if _is_reasoning_part(item)]
    if body is not None and 'text/event-stream' in content_type.lower():
        for index, event, value in _complete_sse_frames(body):
            if not isinstance(value, dict):
                continue
            found = False
            if api_format == 'chat_completions':
                choices = value.get('choices')
                for choice in choices if isinstance(choices, list) else []:
                    delta = choice.get('delta') if isinstance(choice, dict) else None
                    if isinstance(delta, dict):
                        found |= any(key in delta for key in _CHAT_REASONING_FIELDS)
                        content = delta.get('content')
                        found |= isinstance(content, list) and any(_is_reasoning_part(part) for part in content)
            elif api_format == 'responses':
                kind = value.get('type') or event
                item = value.get('item')
                found = ((isinstance(kind, str) and kind.startswith('response.reasoning'))
                         or _is_reasoning_part(item)
                         or _is_reasoning_part(value.get('part')))
            if found:
                events.append({'frame_index': index, 'event': event, 'data': value})
    if not (fields or parts or items or events):
        return None
    return {'protocol': 'osnative.returned_reasoning.v1', 'source': 'provider_response',
            'chat_fields': fields, 'chat_content_parts': parts, 'response_items': items,
            'stream_events': events}



def _raw(data: bytes | None) -> dict[str, str] | None:
    if data is None:
        return None
    try:
        return {'encoding': 'utf-8', 'body': data.decode('utf-8')}
    except UnicodeError:
        return {'encoding': 'base64', 'body': base64.b64encode(data).decode('ascii')}


def _read(path: Path, root: Path, hashes: dict[str, str], issues: list[str],
          label: str) -> bytes | None:
    try:
        if path.is_symlink() or not path.resolve().is_relative_to(root):
            issues.append('unsafe_' + label)
            return None
        data = path.read_bytes()
    except FileNotFoundError:
        issues.append('missing_' + label)
        return None
    except (OSError, RuntimeError):
        issues.append('unreadable_' + label)
        return None
    hashes[path.relative_to(root).as_posix()] = hashlib.sha256(data).hexdigest()
    return data


def _rows(data: bytes | None, issues: list[str], label: str) -> list[dict[str, Any]]:
    if data is None:
        return []
    if data and not data.endswith(b'\n'):
        issues.append('incomplete_' + label)
    rows = []
    for line in data.splitlines():
        if not line.strip():
            continue
        try:
            row = _json(line, 'invalid_' + label)
            _require(isinstance(row, dict), 'invalid_' + label)
        except ParseError as exc:
            issues.append(str(exc))
        else:
            rows.append(row)
    return rows


def _decode(data: bytes | None, issues: list[str], label: str) -> Any:
    if data is None:
        return None
    try:
        return _json(data, 'invalid_' + label + '_json')
    except ParseError as exc:
        issues.append(str(exc))
        return None


def _last(rows: list[dict[str, Any]], event: str) -> dict[str, Any]:
    matches = [row for row in rows if row.get('event') == event]
    return matches[-1] if matches else {}


def _attempt(call_path: Path, attempt_id: str | None, root: Path,
             call_data: bytes | None, call_rows: list[dict[str, Any]],
             call_hashes: dict[str, str], call_issues: list[str]) -> dict[str, Any]:
    issues = list(call_issues)
    hashes = dict(call_hashes)
    folder = call_path / attempt_id if attempt_id is not None else None
    events_data = (_read(folder / 'events.jsonl', root, hashes, issues, 'attempt_log')
                   if folder is not None else None)
    rows = _rows(events_data, issues, 'attempt_log')
    started = _last(call_rows, 'model_call_started')
    finished = _last(call_rows, 'model_call_finished')
    http = next((row for row in call_rows if row.get('event') == 'http_started'
                 and row.get('attempt_id') == attempt_id), {})
    request_started = _last(rows, 'request_started')
    metadata = {**started, **http, **request_started}
    if folder is None:
        issues.append('http_attempt_unavailable')
    for row in rows:
        if row.get('call_id') not in (None, call_path.name):
            issues.append('inconsistent_call_identity')
        if row.get('attempt_id') not in (None, attempt_id):
            issues.append('inconsistent_attempt_identity')
    request_body = (_read(folder / 'request.body', root, hashes, issues, 'request_body')
                    if folder is not None else None)
    response_body = (_read(folder / 'response.body', root, hashes, issues, 'response_body')
                     if folder is not None else None)
    request = _decode(request_body, issues, 'request')
    headers = _last(rows, 'response_headers')
    complete = _last(rows, 'response_complete')
    http_status = headers.get('status')
    if type(http_status) is int and not 200 <= http_status < 300:
        issues.append('http_error')
    if not complete or complete.get('capture_complete') is not True:
        issues.append('response_capture_incomplete')
    if not finished:
        issues.append('logical_call_unfinished')
    elif finished.get('stream_exhausted') is not True:
        issues.append('logical_call_not_exhausted')
    logical_finish = finished.get('finish')
    if isinstance(logical_finish, dict) and logical_finish.get('kind') not in ('stop', 'tool-calls'):
        issues.append('logical_call_unsuccessful')
    if isinstance(request, dict) and (request.get('previous_response_id') or request.get('conversation')):
        issues.append('implicit_request_context')
    for row in rows:
        if not isinstance(row.get('event'), str):
            issues.append('invalid_attempt_log')
        elif row['event'] in {'transport_failed', 'response_error', 'response_cancelled',
                             'request_capture_unavailable'}:
            issues.append(row['event'])
    request_saved = _last(rows, 'request_saved')
    if request_body is not None and request_saved and request_saved.get('bytes') != len(request_body):
        issues.append('request_size_mismatch')
    if response_body is not None and complete and complete.get('bytes') != len(response_body):
        issues.append('response_size_mismatch')
    request_hash = hashlib.sha256(request_body).hexdigest() if request_body is not None else None
    if any(row.get('request_sha256') not in (None, request_hash)
           for row in (http, request_started)):
        issues.append('request_hash_mismatch')
    api_format = metadata.get('api_format', 'unknown')
    if api_format == 'unknown' and isinstance(request, dict):
        if isinstance(request.get('messages'), list):
            api_format = 'chat_completions'
        elif isinstance(request.get('input'), (str, list)):
            api_format = 'responses'
    response = assistant = None
    parse_status = 'unparsed'
    if response_body is not None:
        try:
            response, assistant, wire_format, _ = _response(
                api_format, str(headers.get('content_type') or ''), response_body, issues=issues)
            parse_status = 'parsed'
        except ParseError as exc:
            issues.append(str(exc))
            response = _decode(response_body, [], 'response')
            if isinstance(response, dict):
                parse_status = 'partial'
                if api_format == 'chat_completions':
                    choices = response.get('choices')
                    if isinstance(choices, list) and len(choices) == 1 and isinstance(choices[0], dict):
                        message = choices[0].get('message')
                        if isinstance(message, dict) and message.get('role') == 'assistant':
                            assistant = message
                elif api_format == 'responses' and isinstance(response.get('output'), list):
                    assistant = response['output']
            wire_format = 'unparsed'
    else:
        wire_format = 'unavailable'
    return {
        'protocol': 'osnative.raw_step.v2',
        'source': {
            'call_id': call_path.name, 'attempt_id': attempt_id,
            'session_id': metadata.get('session_id'), 'component': metadata.get('component'),
            'request_model': metadata.get('request_model'), 'provider': metadata.get('provider'),
            'api_format': api_format, 'wire_format': wire_format,
            'started_at': request_started.get('recorded_at', started.get('recorded_at')),
            'finished_at': complete.get('recorded_at', finished.get('recorded_at')),
            'attempt_number': http.get('attempt'),
            'call_path': call_path.relative_to(root).as_posix(),
            'attempt_path': folder.relative_to(root).as_posix() if folder is not None else None,
            'request_sha256': request_hash,
            'response_sha256': hashlib.sha256(response_body).hexdigest() if response_body is not None else None,
            'files': dict(sorted(hashes.items())),
        },
        'request': request, 'response': response, 'assistant': assistant,
        'returned_reasoning': _returned_reasoning(
            api_format, response, assistant, response_body, str(headers.get('content_type') or '')),
        'raw': {'request': _raw(request_body), 'response': _raw(response_body),
                'call_log': _raw(call_data), 'attempt_log': _raw(events_data)},
        'status': {'http_status': http_status, 'capture_complete': complete.get('capture_complete') is True,
                   'is_final_attempt': _last(call_rows, 'http_started').get('attempt_id') == attempt_id,
                   'logical_call_finished': bool(finished), 'logical_finish': finished.get('finish'),
                   'parse_status': parse_status, 'issues': sorted(set(issues))},
        'usage': {'response': response.get('usage') if isinstance(response, dict) else None,
                  'logical_call': finished.get('usage')},
    }


def _write_json(handle: Any, value: Any) -> None:
    handle.write(json.dumps(value, ensure_ascii=True, sort_keys=True, separators=(',', ':')) + '\n')


def _private_file(path: Path) -> Any:
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    return os.fdopen(descriptor, 'w', encoding='utf-8')


def export_training(archive: Path | str, output: Path | str) -> dict[str, Any]:
    """Export all components and attempts with raw material and parse diagnostics.

    No task scoring, retry selection, deduplication or quality filtering is
    performed. Partial and unsupported captures remain portable records.
    """
    archive = Path(archive).resolve()
    output = Path(output).absolute()
    if not archive.is_dir():
        raise ValueError('Archive must be an existing directory')
    if output.exists() or output.is_symlink():
        raise ValueError('Output already exists; select a new directory')
    if output.resolve().is_relative_to(archive):
        raise ValueError('Output must be outside the source archive')
    call_paths = set(path.parent for path in archive.rglob('call.jsonl'))
    for name in ('events.jsonl', 'request.body', 'response.body'):
        call_paths.update(path.parent.parent for path in archive.rglob(name))
    if not call_paths:
        raise ValueError('Archive contains no captured calls or attempts')
    output.mkdir(parents=True, mode=0o700)
    os.chmod(output, 0o700)
    counts = Counter()
    issues_count = Counter()
    source_files: dict[str, str] = {}
    with _private_file(output / 'raw_steps.jsonl') as raw, _private_file(output / 'issues.jsonl') as diagnostics:
        for call_path in sorted(call_paths):
            issues: list[str] = []
            call_hashes: dict[str, str] = {}
            call_data = _read(call_path / 'call.jsonl', archive, call_hashes, issues, 'call_log')
            call_rows = _rows(call_data, issues, 'call_log')
            if not _last(call_rows, 'model_call_started'):
                issues.append('logical_call_start_unavailable')
            if any(row.get('call_id') not in (None, call_path.name) for row in call_rows):
                issues.append('inconsistent_call_identity')
            attempt_ids = set()
            for row in call_rows:
                value = row.get('attempt_id')
                if isinstance(value, str) and value and Path(value).name == value and value not in {'.', '..'}:
                    attempt_ids.add(value)
            try:
                attempt_ids.update(path.name for path in call_path.iterdir() if path.is_dir())
            except OSError:
                issues.append('unreadable_call_directory')
            counts['calls'] += 1
            for attempt_id in sorted(attempt_ids) if attempt_ids else [None]:
                record = _attempt(call_path, attempt_id, archive, call_data, call_rows, call_hashes, issues)
                _write_json(raw, record)
                counts['records'] += 1
                counts[record['status']['parse_status']] += 1
                counts['returned_reasoning_records'] += record['returned_reasoning'] is not None
                source_files.update(record['source']['files'])
                reasons = record['status']['issues']
                issues_count.update(reasons)
                if reasons:
                    _write_json(diagnostics, {'source': record['source'], 'issues': reasons})
    source_index = json.dumps(source_files, sort_keys=True, separators=(',', ':')).encode('utf-8')
    manifest = {
        'protocol': 'osnative.raw_steps_manifest.v2',
        'calls': counts['calls'], 'records': counts['records'],
        'returned_reasoning_records': counts['returned_reasoning_records'],
        'parse_status': {name: counts[name] for name in ('parsed', 'partial', 'unparsed')},
        'issue_counts': dict(sorted(issues_count.items())),
        'filtered_records': 0, 'components': 'all', 'http_attempts': 'all',
        'record_format': 'raw_capture_with_optional_api_normalization',
        'source_files': dict(sorted(source_files.items())),
        'source_index_sha256': hashlib.sha256(source_index).hexdigest(),
        'output_sha256': {name: hashlib.sha256((output / name).read_bytes()).hexdigest()
                          for name in ('raw_steps.jsonl', 'issues.jsonl')},
    }
    with _private_file(output / 'manifest.json') as handle:
        _write_json(handle, manifest)
    return manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', required=True, type=Path, help='Local model archive')
    parser.add_argument('--output', required=True, type=Path, help='New private export directory')
    args = parser.parse_args(argv)
    try:
        manifest = export_training(args.archive, args.output)
    except (ValueError, OSError) as exc:
        parser.exit(2, f'ERROR: {exc}\n')
    print(json.dumps({key: manifest[key] for key in
                      ('calls', 'records', 'parse_status', 'filtered_records')}, ensure_ascii=False))
    return 0
