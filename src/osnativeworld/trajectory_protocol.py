"""Read-only projections of archived Responses API requests and SSE output.

Native request/response bodies remain the source of truth. These projections
make function calls and results readable in the existing conversation viewer;
opaque reasoning items are retained, never decoded or invented.
"""
from __future__ import annotations

import json


def request_messages(request: dict) -> list[dict]:
    if isinstance(request.get('messages'), list):
        return request['messages']
    if 'input' not in request:
        raise ValueError('Unsupported request format: expected messages or Responses input')
    messages = []
    if request.get('instructions'):
        messages.append({'role': 'system', 'content': request['instructions']})
    if request.get('previous_response_id'):
        messages.append({'role': 'context', 'content': {
            'previous_response_id': request['previous_response_id'],
            'note': 'Server-side context reference; its content is not reconstructed here.'}})
    items = request['input']
    if isinstance(items, str):
        items = [{'role': 'user', 'content': items}]
    for item in items:
        if 'role' in item:
            messages.append(dict(item))
        elif item.get('type') == 'function_call':
            messages.append({'role': 'assistant', 'content': '', 'tool_calls': [{
                'id': item['call_id'], 'type': 'function',
                'function': {'name': item['name'], 'arguments': item['arguments']}}],
                'provider_item': item})
        elif item.get('type') == 'function_call_output':
            messages.append({'role': 'tool', 'tool_call_id': item['call_id'],
                             'content': item['output'], 'provider_item': item})
        else:
            messages.append({'role': 'assistant' if item.get('type') == 'reasoning' else 'context',
                             'content': [item], 'provider_item': item})
    return messages


def parse_responses_stream(text: str) -> dict | None:
    events = []
    for line in text.splitlines():
        if line.startswith('data:'):
            try:
                event = json.loads(line[5:].strip())
            except json.JSONDecodeError:
                continue
            if isinstance(event, dict):
                events.append(event)
    if not any(str(e.get('type', '')).startswith('response.') for e in events):
        return None
    terminal = next((e for e in reversed(events) if e.get('type') in {
        'response.completed', 'response.incomplete', 'response.failed'}), None)
    response = terminal.get('response', {}) if terminal else {}
    errors = [e.get('error') or e for e in events if e.get('type') == 'error' or e.get('error')]
    if not terminal:
        errors.append({'code': 'incomplete_stream', 'message': 'Responses stream has no terminal event'})
    elif terminal['type'] != 'response.completed' or response.get('status') != 'completed':
        errors.append(response.get('error') or response.get('incomplete_details') or
                      {'code': terminal['type'], 'message': 'Response did not complete'})
    # The final object is authoritative; do not concatenate duplicate deltas
    # and output_item.done snapshots onto the same text or function arguments.
    output = response.get('output')
    if output is None:
        output = [e['item'] for e in events if e.get('type') == 'response.output_item.done' and e.get('item')]
    content, summaries, calls = [], [], []
    for item in output:
        if item.get('type') == 'message':
            for part in item.get('content', []):
                if part.get('type') == 'output_text':
                    content.append(part.get('text', ''))
                elif part.get('type') == 'refusal':
                    content.append(part.get('refusal', ''))
        elif item.get('type') == 'function_call':
            calls.append({'id': item['call_id'], 'type': 'function',
                          'function': {'name': item['name'], 'arguments': item['arguments']}})
        elif item.get('type') == 'reasoning':
            summaries.extend(p.get('text', '') for p in item.get('summary', []) if p.get('type') == 'summary_text')
    if not output:
        content = [e.get('delta', '') for e in events if e.get('type') == 'response.output_text.delta']
    message = {'role': 'assistant', 'content': ''.join(content)}
    if summaries:
        message['reasoning_content'] = '\n'.join(summaries)
    if calls:
        message['tool_calls'] = calls
    return {'message': message, 'usage': response.get('usage') or {},
            'finish': ('error' if errors else 'tool_calls' if calls else 'stop'),
            'errors': errors, 'api_format': 'responses', 'provider_response': response}
