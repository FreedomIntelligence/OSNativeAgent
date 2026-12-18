#!/usr/bin/env python3
"""Create an offline HTML viewer for saved Session traces and model records."""
from __future__ import annotations

import argparse
import base64
from collections import Counter, deque
from datetime import datetime, timezone
import hashlib
from html import escape
import json
import math
import os
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.sft_export import _run_annotations

RUNTIME_RUNS = ROOT / 'runtime/.state/runs'
PRIVATE_KEY = re.compile(
    r'profile|credential|secret|api[_-]?key|authorization|password|otp|'
    r'(?:access|refresh|auth|benchmark|agent[_-]?client)[_-]?token|'
    r'phone_number|email_address|identity_number|data_base64', re.I)
SAFE_ARGUMENTS = {
    'tool_name', 'app_id', 'package_name', 'package', 'resource_id', 'node_id',
    'hierarchy_sha256', 'expected_version', 'quantity', 'sku', 'product_id',
    'action', 'mode', 'enabled', 'limit', 'offset', 'direction', 'x', 'y',
    'capability_id', 'node_handle', 'function_name',
}
ENVELOPE_STATUSES = {'success', 'error', 'failed', 'failure', 'denied', 'cancelled',
                     'pending', 'timeout', 'blocked', 'not_found', 'invalid', 'stale_observation'}


def _object(value):
    return value if isinstance(value, dict) else {}


def _decoded(value):
    if isinstance(value, str) and value.lstrip().startswith(('{', '[')):
        try:
            return json.loads(value)
        except (ValueError, RecursionError):
            pass
    return value


class Privacy:
    """Hide structured protected fields and their values from display text."""
    def __init__(self):
        self.values = set()

    def collect(self, value):
        pending = [(value, False, 0)]
        while pending:
            item, private, depth = pending.pop()
            if depth > 24:
                continue
            if isinstance(item, str):
                if private and item:
                    self.values.add(item)
                parsed = _decoded(item)
                if not isinstance(parsed, str):
                    pending.append((parsed, private, depth + 1))
            elif isinstance(item, dict):
                pending.extend((child, private or bool(PRIVATE_KEY.search(str(key))), depth + 1)
                               for key, child in item.items())
            elif isinstance(item, list):
                pending.extend((child, private, depth + 1) for child in item)
            elif private and isinstance(item, (int, float)) and not isinstance(item, bool):
                self.values.add(str(item))

    def text(self, value, limit=2000):
        if not isinstance(value, (str, int, float, bool)):
            return '—'
        text = str(value)
        for secret in sorted(self.values, key=len, reverse=True):
            text = text.replace(secret, '[redacted]')
        text = re.sub(r'(?i)\bBearer\s+[^\s<>"\']+', 'Bearer [redacted]', text)
        text = re.sub(r'\bsk-[A-Za-z0-9_-]{8,}', '[redacted]', text)
        text = re.sub(r'\b\d{17}[0-9Xx]\b', '[redacted]', text)
        return text[:limit] + ('…' if len(text) > limit else '')

    def arguments(self, value, depth=0):
        value = _decoded(value)
        if not isinstance(value, dict):
            return '参数格式不可用'
        if depth > 6:
            return '<object>'
        result = {}
        for key, child in value.items():
            name = str(key)
            if PRIVATE_KEY.search(name):
                result['[protected field]'] = '[redacted]'
            elif name in ('args', 'arguments', 'parameters') and isinstance(_decoded(child), dict):
                result[name] = _decoded(self.arguments(child, depth + 1))
            elif isinstance(child, (int, float)) and not isinstance(child, bool) and self.text(child) != str(child):
                result[name] = '[redacted]'
            elif name in SAFE_ARGUMENTS and isinstance(child, (str, int, float, bool)):
                result[name] = (self.text(child, 120) if isinstance(child, str)
                                and re.fullmatch(r'[A-Za-z0-9_./:#-]{1,120}', child)
                                else f'<text: {len(child)} chars>' if isinstance(child, str)
                                else '<invalid number>' if isinstance(child, float) and not math.isfinite(child)
                                else child)
            else:
                result[self.text(name, 60)] = ('<object>' if isinstance(child, dict) else
                                              f'<list: {len(child)}>' if isinstance(child, list) else
                                              f'<text: {len(child)} chars>' if isinstance(child, str) else
                                              child if child is None or isinstance(child, (int, bool)) else
                                              child if isinstance(child, float) and math.isfinite(child) else
                                              '<value>')
        return json.dumps(result, ensure_ascii=False, allow_nan=False)


def _ordinary(value, privacy):
    if isinstance(value, str):
        text = value
    elif isinstance(value, list):
        text = '\n'.join(part['text'] for part in value if isinstance(part, dict)
                         and part.get('type') in ('text', 'output_text')
                         and isinstance(part.get('text'), str))
    else:
        return ''
    text = re.sub(r'<(?:think|thinking|reasoning|analysis)>.*?(?:</(?:think|thinking|reasoning|analysis)>|$)',
                  '', text, flags=re.I | re.S)
    return privacy.text(text).strip()


def _envelope(value, is_error=None):
    pending = deque([(value, 0)])
    while pending:
        item, depth = pending.popleft()
        if depth > 24:
            continue
        parsed = _decoded(item)
        if isinstance(parsed, list):
            pending.extend((child, depth + 1) for child in parsed)
        elif isinstance(parsed, dict):
            status = parsed.get('status')
            code = _object(parsed.get('error')).get('code')
            codes = [code] if isinstance(code, str) and re.fullmatch(r'[A-Z][A-Z0-9_]{0,79}', code) else []
            if isinstance(status, str):
                return {'status': status if status in ENVELOPE_STATUSES else 'unknown', 'error_codes': codes}
            if codes:
                return {'status': 'error', 'error_codes': codes}
            pending.extend((child, depth + 1) for key, child in parsed.items()
                           if key in ('text', 'content', 'result', 'output', 'message'))
    return {'status': 'transport_error' if is_error is True else 'unknown', 'error_codes': []}


def _parts(message):
    content = _decoded(_object(message).get('content'))
    if isinstance(content, dict):
        content = [content]
    if isinstance(content, list):
        return [part for part in content if isinstance(part, dict) and part.get('type') == 'tool-result']
    return []


def _safe_envelope(value, privacy, is_error=None):
    result = _envelope(value, is_error)
    result['error_codes'] = [privacy.text(code, 80) for code in result['error_codes']]
    return result


def _hash_verified(material, expected):
    if not isinstance(expected, str) or not isinstance(material, dict):
        return False
    try:
        data = (material['body'].encode('utf-8') if material.get('encoding') == 'utf-8' else
                base64.b64decode(material['body'], validate=True) if material.get('encoding') == 'base64' else None)
        return data is not None and hashlib.sha256(data).hexdigest() == expected
    except (ValueError, TypeError, KeyError, AttributeError):
        return False


def _association(record, owners):
    source = _object(record.get('source'))
    call = source.get('call_id')
    matches = owners.get(call, []) if isinstance(call, str) else []
    if not matches:
        return 'unmatched'
    if len(matches) != 1:
        return 'ambiguous'
    owner = matches[0]
    raw = _object(record.get('raw'))
    indexed, scene = _object(owner.get('indexed_call')), _object(owner.get('scene'))
    verified = (record.get('protocol') == 'osnative.raw_step.v2'
                and isinstance(source.get('api_format'), str)
                and source['api_format'] in ('chat_completions', 'responses')
                and isinstance(source.get('session_id'), str) and bool(source['session_id'])
                and isinstance(source.get('component'), str) and bool(source['component'])
                and indexed.get('session_id') == source['session_id']
                and indexed.get('component') == source['component']
                and scene.get('source_identity_verified') is True and scene.get('index_status') == 'complete'
                and _hash_verified(raw.get('request'), source.get('request_sha256'))
                and _hash_verified(raw.get('response'), source.get('response_sha256')))
    return 'matched' if verified else 'unverified'


def _reasoning(value):
    chars = 0
    pending = [value]
    while pending:
        item = pending.pop()
        if isinstance(item, str):
            chars += len(item)
        elif isinstance(item, dict):
            pending.extend(child for key, child in item.items()
                           if key in ('reasoning_content', 'reasoning', 'thinking', 'text',
                                      'chat_fields', 'chat_content_parts', 'response_items',
                                      'summary', 'content', 'stream_events', 'data', 'delta'))
        elif isinstance(item, list):
            pending.extend(item)
    return {'present': value is not None, 'chars': chars}


def _history(request):
    messages = request.get('messages', request.get('input'))
    if not isinstance(messages, list):
        return [], 0
    replies = []
    for message in messages:
        if not isinstance(message, dict):
            continue
        if message.get('role') == 'tool':
            replies.append({'call_id': message.get('tool_call_id'),
                            **_envelope(message.get('content'))})
        elif message.get('type') == 'function_call_output':
            replies.append({'call_id': message.get('call_id'),
                            **_envelope(message.get('output'))})
    return replies, len(messages)


def _safe_path(reference, report, run, notes, trajectory_roots=()):
    if not isinstance(reference, str) or not reference:
        return None
    path = Path(reference)
    roots = (run, RUNTIME_RUNS.resolve(), *trajectory_roots)
    candidates = [path] if path.is_absolute() else [report.parent / path, run / path, ROOT / path]
    approved = set()
    for candidate in candidates:
        try:
            resolved = candidate.resolve(strict=True)
            if any(resolved.is_relative_to(root) for root in roots):
                if candidate.is_symlink() or any(parent.is_symlink() for parent in candidate.parents):
                    continue
                if resolved.is_dir() or resolved.is_file() and resolved.name in ('tools.jsonl', 'model.jsonl'):
                    approved.add(resolved)
        except (OSError, ValueError, RuntimeError):
            continue
    if len(approved) != 1:
        notes.append('一个轨迹引用不存在、位于许可目录之外或有歧义，未读取。')
        return None
    return approved.pop()


def _traces(run, privacy, notes, trajectory_roots=()):
    sources = set()
    for report in sorted((run / 'scenes').glob('*/report.json')):
        if report.is_symlink() or not report.resolve().is_relative_to(run):
            notes.append('跳过许可目录之外的报告。'); continue
        try:
            value = json.loads(report.read_text(encoding='utf-8'))
        except (OSError, ValueError, RecursionError):
            notes.append('一个运行报告无法解析。'); continue
        evidence = _object(_object(value).get('evidence'))
        references = list(_object(evidence.get('trajectories')).values())
        references.append(evidence.get('trajectory'))
        for reference in references:
            path = _safe_path(reference, report, run, notes, trajectory_roots)
            if path is not None:
                for candidate in ([path] if path.is_file() else [path / 'tools.jsonl', path / 'model.jsonl']):
                    if candidate.is_file() and not candidate.is_symlink():
                        sources.add(candidate)
    events = []
    for path in sorted(sources):
        with path.open(encoding='utf-8', errors='replace') as handle:
            for number, line in enumerate(handle, 1):
                try:
                    event = json.loads(line)
                    if not isinstance(event, dict):
                        raise ValueError()
                except (ValueError, RecursionError):
                    notes.append('一个 Session 事件无法解析，原始输入未修改。'); continue
                privacy.collect(event)
                events.append((event, str(path), number))
    return events, len(sources)


def _request_time(source):
    value = source.get('started_at')
    if not isinstance(value, str):
        return float('inf')
    try:
        parsed = datetime.fromisoformat(value.replace('Z', '+00:00'))
        if parsed.tzinfo is None:
            return float('inf')
        return parsed.astimezone(timezone.utc).timestamp()
    except (ValueError, OverflowError, OSError):
        return float('inf')


def _model_calls(record):
    assistant = record.get('assistant')
    response = _object(record.get('response'))
    if assistant is None:
        if isinstance(response.get('choices'), list) and response['choices']:
            assistant = _object(response['choices'][0]).get('message')
        elif isinstance(response.get('output'), list):
            assistant = response['output']
    calls = []
    for message in assistant if isinstance(assistant, list) else [assistant]:
        if not isinstance(message, dict):
            continue
        if message.get('type') == 'function_call' and isinstance(message.get('call_id'), str):
            calls.append({'call_id': message['call_id'], 'call': message})
        for call in message.get('tool_calls', []) if isinstance(message.get('tool_calls'), list) else []:
            if isinstance(call, dict) and isinstance(call.get('id'), str):
                calls.append({'call_id': call['id'], 'call': call})
    return calls


def _model_replies(request):
    messages = request.get('messages', request.get('input'))
    if not isinstance(messages, list):
        return []
    replies = []
    for message in messages:
        if not isinstance(message, dict):
            continue
        if message.get('role') == 'tool' and isinstance(message.get('tool_call_id'), str):
            replies.append({'call_id': message['tool_call_id'], 'message': message,
                            **_envelope(message.get('content'))})
        elif message.get('type') == 'function_call_output' and isinstance(message.get('call_id'), str):
            replies.append({'call_id': message['call_id'], 'message': message,
                            **_envelope(message.get('output'))})
    return replies


def _detailed_attempts(inputs, owners):
    attempts = []
    for line, value in inputs:
        record = _object(value)
        source = _object(record.get('source'))
        raw = _object(record.get('raw'))
        attempts.append({'line': line, 'source': source, 'status': record.get('status'),
                         'association': _association(record, owners), 'parseable': value is not None,
                         'request': record.get('request'), 'assistant': record.get('assistant'),
                         'returned_reasoning': record.get('returned_reasoning'),
                         'response': record.get('response'),
                         'raw_request': raw.get('request'), 'raw_response': raw.get('response'),
                         'tool_calls': _model_calls(record), 'tool_results': [], 'next_attempt': None,
                         'previous_attempt': None,
                         'timestamp_known': math.isfinite(_request_time(source))})
    attempts.sort(key=lambda item: (_request_time(item['source']), item['line']))
    scopes = {}
    groups = {}
    for attempt in attempts:
        source = attempt['source']
        component, session = source.get('component'), source.get('session_id')
        component = component if isinstance(component, str) and component else 'unknown'
        groups.setdefault(component, []).append(attempt)
        if isinstance(session, str) and session and attempt['timestamp_known']:
            scopes.setdefault((component, session), []).append(attempt)
    for scope in scopes.values():
        origins = Counter(call['call_id'] for attempt in scope for call in attempt['tool_calls'])
        for index, attempt in enumerate(scope):
            earlier = [previous for previous in scope[:index]
                       if _request_time(previous['source']) < _request_time(attempt['source'])]
            if earlier:
                attempt['previous_attempt'] = {key: earlier[-1][key] for key in ('line', 'source', 'request')}
            later = [following for following in scope[index + 1:]
                     if _request_time(following['source']) > _request_time(attempt['source'])]
            if later:
                following = later[0]
                attempt['next_attempt'] = {key: following[key] for key in ('line', 'source', 'request')}
            for call in attempt['tool_calls']:
                link = {**call, 'matches': [], 'status': 'not_observed_in_later_request'}
                for following in later:
                    matches = [reply for reply in _model_replies(_object(following['request']))
                               if reply['call_id'] == call['call_id']]
                    if matches:
                        link['matches'] = [{**reply, 'line': following['line'], 'source': following['source']}
                                           for reply in matches]
                        link['status'] = ('ambiguous_call_id' if origins[call['call_id']] > 1 else
                                          'multiple_replies' if len(matches) > 1 else 'observed_in_later_request')
                        break
                attempt['tool_results'].append(link)
    return [{'component': component, 'attempts': group}
            for component, group in sorted(groups.items(), key=lambda item: (
                item[0] != 'agent', _request_time(item[1][0]['source']), item[0]))]


def build_view(run, records, *, model_io=False, trajectory_roots=()):
    run = Path(run).resolve(strict=True)
    records = Path(records)
    if not run.is_dir() or not records.is_file() or records.is_symlink():
        raise ValueError('Run must be a directory and records must be a regular file')
    approved_roots = []
    for root in trajectory_roots:
        root = Path(root).absolute()
        if not root.is_dir() or root.is_symlink() or any(parent.is_symlink() for parent in root.parents):
            raise ValueError('Trajectory roots must be existing directories without symlinks')
        approved_roots.append(root.resolve(strict=True))
    privacy, notes = Privacy(), []
    owners, run_metadata, _ = _run_annotations(run)
    inputs = []
    with records.open('rb') as handle:
        for number, line in enumerate(handle, 1):
            try:
                value = json.loads(line)
                if isinstance(value, dict) and value.get('protocol') == 'osnative.pipeline_record.v1':
                    value = value.get('record')
                if not isinstance(value, dict):
                    raise ValueError()
            except (ValueError, UnicodeError, RecursionError):
                value = None
            privacy.collect(value)
            inputs.append((number, value))
    events, source_count = _traces(run, privacy, notes, tuple(approved_roots))
    calls, history, answers = [], [], []
    for number, value in inputs:
        record = _object(value)
        source, status, request = (_object(record.get(key)) for key in ('source', 'status', 'request'))
        replies, message_count = _history(request)
        for reply in replies:
            history.append({'record_line': number, 'session': privacy.text(source.get('session_id')),
                            'call': privacy.text(reply['call_id']), 'status': reply['status'],
                            'error_codes': [privacy.text(code, 80) for code in reply['error_codes']]})
        calls.append({'line': number, 'call': privacy.text(source.get('call_id')),
                      'attempt': privacy.text(source.get('attempt_id')), 'session': privacy.text(source.get('session_id')),
                      'component': privacy.text(source.get('component')), 'api': privacy.text(source.get('api_format')),
                      'time': privacy.text(source.get('started_at')), 'http': status.get('http_status') if type(status.get('http_status')) is int else None,
                      'parse': status.get('parse_status') if status.get('parse_status') in ('parsed', 'partial', 'unparsed') else 'unavailable',
                      'capture_complete': status.get('capture_complete') is True,
                      'association': _association(record, owners), 'messages': message_count,
                      'tools': len(request['tools']) if isinstance(request.get('tools'), list) else 0,
                      'reasoning': _reasoning(record.get('returned_reasoning')), 'valid': value is not None})
        if source.get('component') == 'agent':
            assistant = record.get('assistant')
            parts = assistant if isinstance(assistant, list) else [assistant]
            for part in parts:
                if isinstance(part, dict) and part.get('role') == 'assistant':
                    text = _ordinary(part.get('content'), privacy)
                    if text:
                        answers.append({'record_line': number, 'session': privacy.text(source.get('session_id')),
                                        'text': text})
    sessions, tool_names = {}, {}
    for event, path, number in sorted(events, key=lambda item: (
            str(item[0].get('session_id', Path(item[1]).parent.name)),
            item[0]['event_seq'] if type(item[0].get('event_seq')) is int else float('inf'),
            item[1], item[2])):
        session = privacy.text(event.get('session_id', Path(path).parent.name))
        data = _object(event.get('data'))
        typ = event.get('event_type')
        if typ not in ('tool/call', 'tool/result', 'assistant/message', 'turn/start', 'turn/end'):
            continue
        base = {'seq': event.get('event_seq') if type(event.get('event_seq')) is int else None,
                'time': privacy.text(event.get('event_time', event.get('recorded_at'))),
                'type': typ, 'turn': data.get('turn') if type(data.get('turn')) is int else None,
                'step': data.get('step') if type(data.get('step')) is int else None,
                'call': '', 'tool': '', 'detail': '', 'status': '', 'error_codes': []}
        target = sessions.setdefault(session, [])
        if typ == 'tool/call':
            call = privacy.text(data.get('callId', data.get('tool_call_id')))
            tool = privacy.text(data.get('name'))
            tool_names.setdefault((session, call), set()).add(tool)
            target.append({**base, 'call': call, 'tool': tool,
                           'detail': privacy.arguments(data.get('arguments'))})
        elif typ == 'tool/result':
            message = _object(data.get('message'))
            parts = _parts(message)
            if not parts:
                call = privacy.text(data.get('callId') or message.get('tool_call_id')
                                    or _object(message.get('source')).get('callId'))
                target.append({**base, 'call': call, 'tool': ', '.join(sorted(tool_names.get((session, call), set()))),
                               **_safe_envelope(data.get('result', message.get('content')), privacy, data.get('isError'))})
            for part in parts:
                call = privacy.text(part.get('toolCallId', part.get('tool_call_id')))
                target.append({**base, 'call': call, 'tool': ', '.join(sorted(tool_names.get((session, call), set()))),
                               **_safe_envelope(part.get('content'), privacy, part.get('isError'))})
        elif typ == 'assistant/message':
            message = _object(data.get('message'))
            target.append({**base, 'detail': _ordinary(message.get('content'), privacy) or '（无普通文本）'})
        else:
            target.append({**base, 'status': privacy.text(_object(data.get('reason')).get('kind')) if typ == 'turn/end' else ''})
    return {'run': privacy.text(run.name), 'calls': calls, 'sessions': sessions, 'history': history,
            'answers': answers, 'notes': list(dict.fromkeys(notes)), 'trace_files': source_count,
            'run_metadata_status': run_metadata.get('status', 'unavailable'),
            'model_io': _detailed_attempts(inputs, owners) if model_io else None}


def _cell(value):
    return escape('—' if value is None or value == '' else str(value), quote=True)


def _table(headers, rows):
    return '<div class="table-scroll"><table><thead><tr>' + ''.join(
        '<th>' + _cell(header) + '</th>' for header in headers) + '</tr></thead><tbody>' + ''.join(
        '<tr>' + ''.join('<td>' + _cell(value) + '</td>' for value in row) + '</tr>' for row in rows
    ) + '</tbody></table></div>'


def _full_json(value):
    return '<pre>' + escape(json.dumps(value, ensure_ascii=False, indent=2), quote=True) + '</pre>'


def _prose(value):
    return '<div class="read-text">' + escape(value, quote=True) + '</div>'


def _read_body(value):
    """Render a reading copy; keep the complete native value in source details."""
    if isinstance(value, str):
        decoded = _decoded(value)
        if isinstance(decoded, (dict, list)):
            return '<p class="hint">JSON 正文的解码阅读副本；原始字符串见来源。</p>' + _full_json(decoded)
        return _prose(value) if value else '<p class="hint">正文为空字符串。</p>'
    if isinstance(value, list):
        parts = []
        for part in value:
            if isinstance(part, dict) and part.get('type') in ('text', 'input_text', 'output_text'):
                parts.append(_read_body(part.get('text')))
            else:
                parts.append('<details><summary>原生内容块：' + _cell(_object(part).get('type'))
                             + '</summary>' + _full_json(part) + '</details>')
        return ''.join(parts) if parts else '<p class="hint">内容数组为空。</p>'
    if value is None:
        return '<p class="hint">未返回普通正文。</p>'
    return _full_json(value)


def _messages(request):
    value = request.get('messages', request.get('input'))
    return value if isinstance(value, list) else None


def _message_card(message, number, *, added=False):
    value = _object(message)
    role = value.get('role')
    role_name = {'system': 'system 规则', 'developer': 'developer 规则',
                 'user': 'user 角色上下文', 'assistant': '历史 assistant 输出',
                 'tool': '环境反馈 · tool'}.get(role, '原生输入项')
    if value.get('type') == 'function_call_output':
        role_name = '环境反馈 · function_call_output'
    body = value.get('output') if value.get('type') == 'function_call_output' else value.get('content')
    if not value or ('content' not in value and 'output' not in value):
        body = message
    long = len(json.dumps(body, ensure_ascii=False)) > 350
    opened = added and (role == 'tool' or value.get('type') == 'function_call_output'
                        or (role == 'user' and not long))
    label = f'消息 {number} · {role_name}'
    call = value.get('tool_call_id', value.get('call_id'))
    if call is not None:
        label += ' · call_id=' + str(call)
    result = '<details class="message-card' + (' environment' if role_name.startswith('环境反馈') else '')
    result += '"' + (' open' if opened else '') + '><summary>' + _cell(label) + '</summary>'
    if role_name.startswith('环境反馈'):
        facts = _feedback_facts(body)
        result += '<p class="feedback-facts">内层状态：' + _cell(_envelope(body)['status'])
        result += (' · ' + _cell(' · '.join(facts)) if facts else '') + '</p>'
        result += '<details><summary>完整环境反馈正文</summary><div class="message-body">'
        result += _read_body(body) + '</div></details>'
    else:
        result += '<div class="message-body">' + _read_body(body) + '</div>'
    if 'reasoning_content' in value:
        result += '<details><summary>历史消息中实际保留的 reasoning_content</summary>'
        result += (_prose(value['reasoning_content']) if isinstance(value['reasoning_content'], str)
                   else _full_json(value['reasoning_content'])) + '</details>'
    if value.get('tool_calls'):
        result += '<p class="hint">历史消息中的工具调用</p>' + _full_json(value['tool_calls'])
    return result + '</details>'


def _input_card(attempt):
    request = _object(attempt['request'])
    messages = _messages(request)
    previous = attempt['previous_attempt']
    earlier = _messages(_object(previous['request'])) if previous else None
    parts = ['<section class="reading-card input-card"><h4>① 模型输入</h4>']
    if 'instructions' in request:
        parts.append('<details><summary>Responses 原生 instructions</summary>'
                     + _read_body(request['instructions']) + '</details>')
    if messages is not None:
        kept = 0
        if earlier is not None:
            for old, current in zip(earlier, messages):
                if old != current:
                    break
                kept += 1
        if previous is None:
            parts.append('<p><strong>初始上下文 · ' + str(len(messages)) + ' 条输入消息</strong></p>'
                         '<p class="hint">role 表示 API 消息角色；user 角色也可承载状态、目录或规则，不等于每条都是人类发言。</p>')
        elif earlier is not None and kept == len(earlier):
            parts.append('<p><strong>' + str(len(messages)) + ' 条输入消息 = 保留历史 ' + str(kept)
                         + ' 条 + 新增 ' + str(len(messages) - kept) + ' 条</strong></p>')
        else:
            parts.append('<p><strong>' + str(len(messages)) + ' 条输入消息</strong> · 与上一请求的共同前缀 '
                         + str(kept) + ' 条；其余上下文有变化，不视为简单追加。</p>')
        if kept:
            parts.append('<details class="retained-history"><summary>保留历史：' + str(kept) + ' 条消息</summary>'
                         + ''.join(_message_card(message, index + 1) for index, message in enumerate(messages[:kept]))
                         + '</details>')
        parts.extend(_message_card(message, index + 1, added=True)
                     for index, message in enumerate(messages) if index >= kept)
    elif 'input' in request:
        parts.append('<p>Responses 原生 input</p>' + _read_body(request['input']))
    else:
        parts.append('<p class="hint">没有可解析的 messages / input；未解析材料仍保留在来源中。</p>')
    tools = request.get('tools', [])
    count = len(tools) if isinstance(tools, list) else '未知数量'
    parts.append('<details class="tool-declarations"><summary>工具声明 · ' + str(count) + ' 项 · 输入中的 tools</summary>'
                 + _full_json(tools) + '</details></section>')
    return ''.join(parts)


def _thought_card(attempt):
    assistant = attempt['assistant']
    returned = _object(attempt['returned_reasoning'])
    parts = ['<section class="reading-card thought-card"><h4>② 本轮思维 · 服务实际返回</h4>']
    message = _object(assistant)
    fields = message if any(key in message for key in ('reasoning_content', 'reasoning', 'thinking', 'reasoning_details')) else _object(returned.get('chat_fields'))
    if 'reasoning_content' in fields:
        value = fields['reasoning_content']
        origin = 'assistant.reasoning_content' if 'reasoning_content' in message else 'returned_reasoning.chat_fields.reasoning_content'
        parts.append('<p class="hint">' + origin + ' 原文；不拼接重复的流事件。</p>')
        parts.append(_prose(value) if isinstance(value, str) else _full_json(value))
        if value is None or value == '':
            parts.append('<p class="hint">该字段存在，但没有可读思维文本。</p>')
    elif any(key in fields for key in ('reasoning', 'thinking', 'reasoning_details')):
        for key in ('reasoning', 'thinking', 'reasoning_details'):
            if key in fields:
                parts.append('<p class="hint">服务返回的 ' + key + ' 原值</p>'
                             + (_prose(fields[key]) if isinstance(fields[key], str) else _full_json(fields[key])))
    else:
        native = assistant if isinstance(assistant, list) else []
        items = [item for item in native if isinstance(item, dict) and item.get('type') == 'reasoning']
        if not items:
            items = returned.get('response_items') if isinstance(returned.get('response_items'), list) else []
        blocks = message.get('content') if isinstance(message.get('content'), list) else []
        blocks = [block for block in blocks if isinstance(block, dict)
                  and block.get('type') in ('reasoning', 'reasoning_text', 'reasoning_content', 'thinking')]
        if not items and not blocks:
            parts.append('<p class="hint">没有可读的服务返回思维字段。流事件或日志不用于补写思维。</p>')
        for block in blocks:
            parts.append('<p class="hint">服务返回的原生思维内容块</p>'
                         + _read_body(block.get('text', block.get('thinking', block))))
        for item in items:
            if not isinstance(item, dict):
                parts.append(_full_json(item)); continue
            if item.get('content'):
                parts.append('<p class="hint">Responses reasoning.content 原值</p>' + _read_body(item['content']))
            if 'summary' in item:
                parts.append('<p class="hint">服务提供的思维摘要（summary）；不等同于完整思维原文。</p>')
                parts.append(''.join(_read_body(_object(part).get('text', part)) for part in item['summary'])
                             if isinstance(item['summary'], list) else _full_json(item['summary']))
            if 'encrypted_content' in item:
                parts.append('<p class="hint">encrypted_content 为不透明加密材料；此处无法读取，不作为可读思维。</p>')
            if not any(key in item for key in ('content', 'summary', 'encrypted_content')):
                parts.append('<p class="hint">原生 reasoning item 没有可读文本。</p>')
    return ''.join(parts) + '</section>'


def _call_name(call):
    return _object(call.get('function')).get('name', call.get('name'))


def _output_card(attempt):
    parts = ['<section class="reading-card output-card"><h4>③ 本轮输出 · 正文与工具动作</h4>']
    assistant = attempt['assistant']
    messages = assistant if isinstance(assistant, list) else [assistant]
    ordinary = False
    for message in messages:
        if not isinstance(message, dict):
            continue
        if 'content' in message and message.get('type') != 'reasoning':
            body = message['content']
            if isinstance(body, list):
                body = [part for part in body if not isinstance(part, dict)
                        or part.get('type') not in ('reasoning', 'reasoning_text', 'reasoning_content', 'thinking')]
            if body is not None and body != '' and body != []:
                ordinary = True
                parts.append('<p class="hint">普通正文 · content</p>' + _read_body(body))
        if message.get('refusal') is not None:
            parts.append('<p class="hint">服务返回的 refusal</p>' + _read_body(message['refusal']))
    if not ordinary:
        parts.append('<p class="hint">本轮没有普通正文。</p>')
    for number, entry in enumerate(attempt['tool_calls'], 1):
        call = entry['call']
        arguments = _object(call.get('function')).get('arguments', call.get('arguments'))
        decoded = _decoded(arguments)
        parts.append('<div class="tool-action"><h5>动作 ' + str(number) + ' · ' + _cell(_call_name(call))
                     + '</h5><p class="hint">call_id=' + _cell(entry['call_id']) + '</p>')
        if isinstance(arguments, str) and not isinstance(decoded, str):
            parts.append('<p class="hint">参数（JSON 解码副本；原始参数字符串未改变）</p>' + _full_json(decoded))
        else:
            parts.append('<p class="hint">参数原值（未解码为 JSON 对象）</p>' + _read_body(arguments))
        parts.append('</div>')
    if not attempt['tool_calls']:
        parts.append('<p class="hint">没有可解析的原生工具调用。</p>')
    if assistant is None:
        parts.append('<p class="hint">未保存可解析的 assistant 输出；HTTP 失败或未完成记录仍在本页。</p>')
    return ''.join(parts) + '</section>'


def _feedback_facts(value):
    pending, facts = deque([value]), []
    keys = {'status', 'count', 'item_count', 'total_minor', 'currency', 'quantity', 'sku', 'operation_status'}
    while pending and len(facts) < 8:
        item = _decoded(pending.popleft())
        if isinstance(item, dict):
            for key, child in item.items():
                if key in keys and (isinstance(child, (str, int, float, bool)) or
                                    isinstance(child, list) and all(isinstance(v, (str, int, float, bool)) for v in child)):
                    facts.append(key + '=' + json.dumps(child, ensure_ascii=False))
                elif key in ('items', 'products') and isinstance(child, list):
                    facts.append(key + ' 条目数=' + str(len(child)))
                if key in ('data', 'result', 'content', 'text', 'output', 'message'):
                    pending.append(child)
        elif isinstance(item, list):
            pending.extend(item)
    return facts[:8]


def _feedback_card(attempt):
    parts = ['<section class="reading-card feedback-card"><h4>④ 工具执行结果 · 环境反馈</h4>'
             '<p class="hint">来自随后请求中的 tool / function_call_output 消息，由环境返回；不是本轮助手生成的 completion。</p>']
    for link in attempt['tool_results']:
        parts.append('<div class="tool-feedback"><h5>' + _cell(_call_name(link['call'])) + '</h5>')
        if link['status'] in ('ambiguous_call_id', 'multiple_replies'):
            parts.append('<p class="hint">关联存在歧义：' + _cell(link['status']) + '；全部候选回复保留。</p>')
        if not link['matches']:
            parts.append('<p>未在可确定时序的后续请求中观察到对应回复；不推断成功或失败。</p>')
        for reply in link['matches']:
            message = reply['message']
            body = message.get('output') if message.get('type') == 'function_call_output' else message.get('content')
            parts.append('<p><strong>内层状态：' + _cell(reply['status']) + '</strong> · 来源：<a href="#model-io-record-'
                         + str(reply['line']) + '">原记录行 ' + str(reply['line']) + '</a> · call_id='
                         + _cell(reply['call_id']) + '</p>')
            facts = _feedback_facts(body)
            if facts:
                parts.append('<p class="feedback-facts">' + _cell(' · '.join(facts)) + '</p>')
            parts.append('<details><summary>完整环境反馈正文（数组与原值保留）</summary>' + _read_body(body) + '</details>')
        parts.append('</div>')
    if not attempt['tool_calls']:
        parts.append('<p>本轮没有工具调用需要关联。</p>')
    elif not attempt['tool_results']:
        parts.append('<p>时间或 Session 信息不足，未建立工具回复关联。</p>')
    return ''.join(parts) + '</section>'


def _sft_card(attempt):
    request, assistant = _object(attempt['request']), attempt['assistant']
    if attempt['source'].get('api_format') == 'responses':
        fields = {key: request[key] for key in ('instructions', 'input', 'tools') if key in request}
        fields['output'] = assistant
        description = 'Responses 原生字段：instructions / input / tools → output；不转换为 Chat prompt/completion。'
    else:
        fields = {'prompt': request.get('messages'),
                  'completion': [assistant] if isinstance(assistant, dict) else None, 'tools': request.get('tools', [])}
        description = 'prompt ← 完整 request.messages；completion ← [assistant]（保留 reasoning_content / content / tool_calls）；tools ← request.tools。'
    return '<details class="sft-fields"><summary>本轮 SFT 字段映射</summary><p>' + description \
        + '</p><p class="hint">这是已保存字段的对应展示，不生成或改写训练样本。环境反馈只进入后续输入，不加入本轮 completion。</p>' \
        + _full_json(fields) + '</details>'


def _render_model_io(groups):
    content = ['<h2 id="model-io">逐轮阅读：输入 → 思维 → 动作 → 环境反馈</h2>',
               '<p>主 Agent 与辅助组件分开展示。每个 HTTP attempt 单独保留，包括失败和重试；按 source.started_at 排序，原记录行只表示来源位置。'
               '时间相同或缺失不推断先后。完整原文、数组类型与服务返回的思维均保留。</p>',
               '<div class="notice sft-note"><strong>这些记录怎样用于 SFT？</strong>'
               '<p><strong>输入</strong> → 本轮收到的完整上下文与工具声明。</p>'
               '<p><strong>监督输出来源</strong> → 本轮服务返回的思维、正文与工具调用。</p>'
               '<p><strong>环境反馈</strong> → 工具执行结果，只进入后续轮的输入。</p>'
               '<p class="hint">逐轮训练时只监督本轮 completion；历史思维与回答属于 prompt 上下文。实际监督范围需在训练器中设置。</p>'
               '<details><summary>已保存字段与训练适配要求</summary><p>records.jsonl 顶层是归档封装；'
               'native_example 已具备结构化 prompt / completion / tools。训练前需映射 native_example，'
               '使用目标模型模板编码思维与工具，并检查 tokenizer 和 loss mask。'
               'Responses 保留原生 input / output。</p></details></div>']
    for group in groups:
        component = group['component']
        auxiliary = component != 'agent'
        heading = '主 Agent' if not auxiliary else '辅助组件：' + _cell(component)
        if auxiliary:
            content.append('<details class="auxiliary"><summary>' + heading + ' · ' + str(len(group['attempts']))
                           + ' 条记录（独立于主 Agent）</summary>')
        else:
            content.append('<h3>' + heading + ' · ' + str(len(group['attempts'])) + ' 轮请求</h3>')
        content.append('<nav class="turn-nav">' + ''.join('<a href="#model-io-record-' + str(attempt['line'])
                       + '">第 ' + str(number) + ' 轮</a>' for number, attempt in enumerate(group['attempts'], 1)) + '</nav>')
        for number, attempt in enumerate(group['attempts'], 1):
            source = attempt['source']
            names = '、'.join(str(_call_name(entry['call'])) for entry in attempt['tool_calls']) or '无工具动作'
            content.append('<details class="model-io" id="model-io-record-' + str(attempt['line']) + '" open><summary>第 '
                           + str(number) + ' 轮 · ' + _cell(names) + ' · HTTP '
                           + _cell(_object(attempt['status']).get('http_status')) + '</summary>')
            content.append('<details class="attempt-meta"><summary>来源信息 · 原记录行 ' + str(attempt['line'])
                           + '</summary><p>' + _cell(source.get('started_at'))
                           + ' · call=' + _cell(source.get('call_id')) + ' · attempt=' + _cell(source.get('attempt_id'))
                           + '<br>Session：' + _cell(source.get('session_id')) + ' · 关联：' + _cell(attempt['association'])
                           + (' · 时间未确定' if not attempt['timestamp_known'] else '') + '</p></details>')
            if not attempt['parseable']:
                content.append('<p>这一原记录行无法解析，仍保留占位；原始输入未修改。</p>')
            content.append(_input_card(attempt) + '<div class="reading-grid">' + _thought_card(attempt)
                           + _output_card(attempt) + '</div>' + _feedback_card(attempt))
            content.append('<section class="reading-card next-card"><h4>⑤ 下一轮输入连接</h4>')
            following = attempt['next_attempt']
            if following is None:
                content.append('<p>未观察到可确定时序的后继请求。</p>')
            else:
                current_messages, next_messages = _messages(_object(attempt['request'])), _messages(_object(following['request']))
                content.append('<p>进入 <a href="#model-io-record-' + str(following['line']) + '">下一次同组件、同 Session 请求'
                               + '（原记录行 ' + str(following['line']) + '）</a>。</p>')
                if current_messages is not None and next_messages is not None and next_messages[:len(current_messages)] == current_messages:
                    content.append('<p>保留本轮输入 ' + str(len(current_messages)) + ' 条，再追加 '
                                   + str(len(next_messages) - len(current_messages)) + ' 条实际消息。新增消息在下一轮输入卡片中展开。</p>')
                content.append('<details><summary>下一轮完整原始请求</summary>' + _full_json(following['request']) + '</details>')
            content.append('</section>' + _sft_card(attempt))
            content.append('<details class="original-source"><summary>完整原始来源：request / assistant / returned_reasoning / response / status / source</summary>'
                           + _full_json({key: attempt[key] for key in ('request', 'assistant', 'returned_reasoning', 'response', 'status', 'source')})
                           + '<details><summary>原始 HTTP 材料（UTF-8 / base64，未解析材料也保留）</summary>'
                           + _full_json({'request': attempt['raw_request'], 'response': attempt['raw_response']}) + '</details></details></details>')
        if auxiliary:
            content.append('</details>')
    return ''.join(content)


def render_html(view):
    calls = view['calls']
    model_io = view.get('model_io')
    counts = Counter(row['component'] for row in calls)
    content = ['<h1>模型轨迹查看器</h1>', '<p>运行：' + _cell(view['run']) + '</p>',
               '<p class="notice">本地查看已保存的动作、调用与结果；原始记录和训练导出分别保留。</p>',
               ('<details><summary>完整记录模式</summary><p>此页按你的选择展示本地归档中的完整模型请求、服务返回的 reasoning 和响应。'
                '其中可能包含请求历史里的个人信息；内容仅写入本地离线文件，不上传。下方普通摘要仍遵循原隐私边界。此页面不表示正式评分。</p></details>'
                if model_io is not None else
                '<details><summary>查看范围与隐私</summary><p>全部模型记录仍在列表中，包括失败、重试、辅助调用和未关联记录。'
                '页面不展示 prompt、推理全文、用户 Profile 或认证材料；参数中的自由文本仅显示长度，普通助手文本最多展示 2000 字符。'
                '此页面用于复盘，不是训练文件或正式评分。</p></details>'),
               '<p>' + _cell(len(calls)) + ' 条记录 · ' + _cell(len(view['sessions'])) + ' 个证据 Session · '
               + _cell(view['trace_files']) + ' 个轨迹文件</p>',
               '<p>组件：' + _cell(', '.join(f'{key}: {count}' for key, count in sorted(counts.items()))) + '</p>',
               '<nav>' + ('<a href="#model-io">完整模型 I/O</a> · ' if model_io is not None else '')
               + '<a href="#sessions">Session 时间线</a> · <a href="#answers">普通助手文本</a> · '
               '<a href="#records">全部模型记录</a> · <a href="#replies">请求历史中的工具回复</a></nav>']
    if model_io is not None:
        content.append(_render_model_io(model_io))
    content.append('<h2 id="sessions">Session 时间线</h2><p>按 event_seq 排序，保留同一步的全部调用与结果。状态来自内层工具 envelope；外层 isError=false 不代表业务成功。未知状态显示 unknown。</p>')
    for session, timeline in view['sessions'].items():
        content.append('<details open><summary>' + _cell(session) + ' · ' + _cell(len(timeline)) + ' 个事件</summary>')
        content.append(_table(['seq', '时间', '事件', 'turn / step', '调用 ID', '工具', '状态', 'error.code', '安全摘要 / 普通文本'],
                              [[row['seq'], row['time'], row['type'], f"{row['turn']} / {row['step']}",
                                row['call'], row['tool'], row['status'], ', '.join(row['error_codes']), row['detail']]
                               for row in timeline]))
        content.append('</details>')
    if not view['sessions']:
        content.append('<p>没有可读取的 Session 轨迹证据。仍可查看全部模型记录与请求历史中的工具回复。</p>')
    content.append('<h2 id="answers">普通助手文本</h2><p>仅取 Agent assistant.content 中的普通文本；推理材料不用于补写答案。以下文本不代表任务已经通过验证。</p>')
    content.append(_table(['记录行', 'Session', '普通文本'], [[row['record_line'], row['session'], row['text']] for row in view['answers']]))
    content.append('<h2 id="records">全部模型记录</h2><p>关联信息从指定运行的 exact index 与来源校验重新读取，评分不筛选记录。推理字符数是保存材料的文本统计，可能包含重复流事件，不是完整隐藏思考的长度。</p>')
    content.append(_table(['行', 'call', 'attempt', 'Session', '组件', 'API', '开始时间', 'HTTP', '解析', 'capture complete', '关联', '消息数', '工具数', '推理存在 / 文本字符'],
                          [[row['line'], row['call'], row['attempt'], row['session'], row['component'], row['api'],
                            row['time'], row['http'], row['parse'], row['capture_complete'], row['association'],
                            row['messages'], row['tools'], f"{row['reasoning']['present']} / {row['reasoning']['chars']}"] for row in calls]))
    content.append('<h2 id="replies">请求历史中的工具回复</h2><p>来自已保存请求的 tool / function_call_output。重复出现在不同请求中的回复逐项保留；这里的顺序不替代 Session event_seq。</p>')
    content.append(_table(['记录行', 'Session', '调用 ID', '内层状态', 'error.code'],
                          [[row['record_line'], row['session'], row['call'], row['status'], ', '.join(row['error_codes'])] for row in view['history']]))
    if view['notes']:
        content.append('<h2>读取诊断</h2><ul>' + ''.join('<li>' + _cell(note) + '</li>' for note in view['notes']) + '</ul>')
    return '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">' \
        '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; base-uri \'none\'; form-action \'none\'">' \
        '<title>模型轨迹查看器</title><style>body{font:15px system-ui,sans-serif;max-width:1500px;margin:28px auto;padding:0 20px;color:#233044;background:#f7f9fc}' \
        'h1,h2{color:#172338}h2{margin-top:36px}p{line-height:1.7}.notice{background:#eaf0fc;padding:16px;border-radius:8px}' \
        'nav{margin:24px 0}a{color:#2453a8}summary{cursor:pointer;font-weight:600;padding:14px}details{background:white;border:1px solid #dde4ef;border-radius:8px;margin:14px 0}' \
        '.model-io{padding:0 16px 16px}.model-io pre{white-space:pre-wrap;overflow-wrap:anywhere;padding:14px;background:#f1f4f9;border-radius:6px;max-width:100%;overflow:auto}' \
        '.reading-grid{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:16px}.reading-card{border:1px solid #dce4ee;border-radius:10px;padding:16px;margin:16px 0;min-width:0}.reading-grid .reading-card{margin:0}.reading-card h4{margin:0 0 12px;font-size:17px}.reading-card h5{margin:12px 0 8px;font-size:16px}.input-card{background:#f6f9ff}.thought-card{background:#f6f0fc;border-color:#dfd1ed}.output-card{background:#eef5ff;border-color:#c9ddf9}.feedback-card{background:#eff9f3;border-color:#c9e5d4}.next-card{background:#f6f7fa}.read-text{white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.8}.message-body{max-height:240px;overflow:auto;margin:12px}.hint,.attempt-meta{font-size:13px;color:#5b687c}.attempt-meta summary{font-weight:400;padding:9px 14px}.attempt-meta p{margin:12px;overflow-wrap:anywhere}.message-card>p,.message-card>details{margin:12px}.environment{border-color:#b8ddc6}.tool-action,.tool-feedback{border-top:1px solid #dce4ee;padding-top:8px;margin-top:14px}.feedback-facts{font-family:ui-monospace,monospace;overflow-wrap:anywhere}.turn-nav{display:flex;gap:10px;flex-wrap:wrap}.turn-nav a{background:#edf2fa;border-radius:6px;padding:8px 12px}.sft-note p{margin:8px 0}.sft-note details{background:transparent}.auxiliary{padding:0 12px 12px}@media(max-width:760px){body{padding:0 10px;margin:16px auto}.reading-grid{grid-template-columns:minmax(0,1fr);gap:12px}.model-io{padding:0 10px 10px}.reading-card{padding:12px}.attempt-meta{overflow-wrap:anywhere}summary{overflow-wrap:anywhere}}' \
        '.table-scroll{overflow:auto}table{border-collapse:collapse;width:100%;background:white;font-size:13px}th,td{text-align:left;vertical-align:top;padding:10px;border-bottom:1px solid #e4e9f1;white-space:pre-wrap;overflow-wrap:anywhere;min-width:55px;max-width:430px}th{background:#edf1f7;position:sticky;top:0}tr:nth-child(even){background:#fbfcfe}</style></head><body>' \
        + ''.join(content) + '</body></html>\n'


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True, type=Path, help='Saved benchmark result directory')
    parser.add_argument('--records', required=True, type=Path, help='Raw or pipeline model records JSONL')
    parser.add_argument('--output', required=True, type=Path, help='New private HTML file')
    parser.add_argument('--model-io', action='store_true',
                        help='Show complete local model requests, provider reasoning, responses and following tool messages')
    parser.add_argument('--trajectory-root', type=Path, action='append', default=[],
                        help='Explicitly allow a worker Session runs directory referenced by the saved report; repeat for multiple workers')
    args = parser.parse_args(argv)
    try:
        if args.output.exists() or args.output.is_symlink():
            raise ValueError('Output already exists; select a new HTML file')
        view = build_view(args.run, args.records, model_io=args.model_io, trajectory_roots=args.trajectory_root)
        with os.fdopen(os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w', encoding='utf-8') as handle:
            handle.write(render_html(view))
        print(f"Saved {args.output}: {len(view['calls'])} records, {len(view['sessions'])} Sessions")
    except (OSError, ValueError, TypeError, RecursionError, RuntimeError) as error:
        parser.exit(2, f'ERROR: {type(error).__name__}: cannot create trajectory viewer\n')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
