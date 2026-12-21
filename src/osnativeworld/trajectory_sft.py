"""Build training datasets from a trajectory bundle (see trajectory_bundle).

Every sample is built from the requests the runtime actually sent, so a
sample's context is exactly what the model saw. Nothing is shortened: images,
tool results and history placeholders written by the runtime stay as sent.

datasets/
  agent_sessions.jsonl               multi-turn; a new sample wherever the history
                                     was rewritten or the tool list changed
  agent_sessions_merged_tools.jsonl  same, but a tool-list change does not split;
                                     each sample carries its latest tool list
  agent_steps.jsonl                  one sample per agent request
  <component>_steps.jsonl            routing, memory, notification_triage, compaction, ...
  preview/<file>.json                the first (sessions: longest) sample of each file, indented
  manifest.json

A multi-turn sample's assistant turns produced inside it carry weight 1; turns
carried over as context carry weight 0. Failed attempts (gateway errors, empty
or cut responses) never become targets; they are counted as degraded calls.
"""
from __future__ import annotations

import json
from collections import Counter, defaultdict
from pathlib import Path
from .trajectory_protocol import parse_responses_stream, request_messages


def parse_stream(text: str) -> dict:
    """An OpenAI-compatible SSE stream, tolerant of gateway placeholder chunks."""
    responses = parse_responses_stream(text)
    if responses is not None:
        return responses
    content, reasoning, calls, usage, finish, errors = '', '', {}, None, None, []
    # HTTP 400/500 bodies may be JSON rather than SSE; keep the actual reason.
    try:
        failure = json.loads(text)
        if isinstance(failure, dict) and failure.get('error'):
            errors.append(failure['error'])
    except json.JSONDecodeError:
        pass
    for line in text.splitlines():
        if not line.startswith('data: ') or line.strip() == 'data: [DONE]':
            continue
        try:
            chunk = json.loads(line[6:])
        except json.JSONDecodeError:
            continue
        if chunk.get('error'):
            errors.append(chunk['error'])
        usage = chunk.get('usage') or usage
        for choice in chunk.get('choices') or []:
            delta = choice.get('delta') or {}
            content += delta.get('content') or ''
            reasoning += delta.get('reasoning_content') or delta.get('reasoning') or ''
            finish = choice.get('finish_reason') or finish
            for tc in delta.get('tool_calls') or []:
                entry = calls.setdefault(tc.get('index', 0),
                                         {'id': '', 'type': 'function', 'function': {'name': '', 'arguments': ''}})
                entry['id'] = tc.get('id') or entry['id']
                fn = tc.get('function') or {}
                name = fn.get('name') or ''
                # Some gateways repeat the whole name in every chunk instead of streaming it once.
                if name != entry['function']['name']:
                    entry['function']['name'] += name
                entry['function']['arguments'] += fn.get('arguments') or ''
    message: dict = {'role': 'assistant', 'content': content}
    if reasoning:
        message['reasoning_content'] = reasoning
    if calls:
        message['tool_calls'] = [calls[i] for i in sorted(calls)]
    return {'message': message, 'usage': usage or {}, 'finish': finish, 'errors': errors}


def load_calls(requests: Path, index: dict[str, dict] | None = None) -> list[dict]:
    """One record per logical call: its successful attempt, plus the failed ones."""
    attempts = defaultdict(list)
    for events_path in requests.glob('*/*/*/events.jsonl'):
        folder = events_path.parent
        events = [json.loads(line) for line in events_path.read_text().splitlines() if line.strip()]
        if not events or not (folder / 'request.body').exists():
            continue
        head = events[0]
        kinds = {event.get('event') for event in events}
        body = folder / 'response.body'
        response = parse_stream(body.read_text(errors='replace')) if body.exists() else None
        message = response['message'] if response else {}
        ok = ('response_complete' in kinds and response is not None and not response['errors']
              and bool(message.get('content', '').strip() or message.get('tool_calls')))
        failure = None
        if not ok:
            failure = (response['errors'][0] if response and response['errors']
                       else 'empty_response' if 'response_complete' in kinds
                       else sorted(kinds - {'request_started', 'request_saved', 'response_headers'}))
        known = (index or {}).get(head['call_id'], {})
        native_request = json.loads((folder / 'request.body').read_text())
        request = native_request if 'messages' in native_request else {
            **native_request, 'messages': request_messages(native_request),
            'reasoning_effort': (native_request.get('reasoning') or {}).get('effort')}
        attempts[head['call_id']].append({
            'call_id': head['call_id'], 'attempt_id': head.get('attempt_id'), 'at': head.get('recorded_at', ''),
            'component': head.get('component') or known.get('component'),
            'session_id': head.get('session_id') or known.get('session_id'),
            'model': head.get('request_model'), 'request_sha256': head.get('request_sha256'),
            'request': request, 'native_request': native_request,
            'api_format': 'chat_completions' if 'messages' in native_request else 'responses',
            'response': response, 'ok': ok, 'failure': failure,
        })
    calls = []
    for rows in attempts.values():
        rows.sort(key=lambda row: row['at'])
        good = [row for row in rows if row['ok']]
        chosen = dict(good[-1] if good else rows[-1])
        chosen['at'] = rows[0]['at']
        chosen['failed_attempts'] = [{'attempt_id': row['attempt_id'], 'failure': row['failure']}
                                     for row in rows if not row['ok']]
        calls.append(chosen)
    calls.sort(key=lambda call: call['at'])
    return calls


def _context(messages: list[dict]) -> list[dict]:
    return [dict(m, weight=0) if m['role'] == 'assistant' else dict(m) for m in messages]


def _same_calls(a: dict, b: dict) -> bool:
    def args(text):
        try:
            return json.loads(text)
        except (TypeError, json.JSONDecodeError):
            return text
    key = lambda m: [(c['function']['name'], args(c['function']['arguments'])) for c in m.get('tool_calls') or []]
    return key(a) == key(b)


def segments(session_calls: list[dict], *, merge_tool_changes: bool = False) -> list[dict]:
    """Split one Session's successful calls where the sent context stops being a prefix."""
    result, cur = [], None
    for call in session_calls:
        messages, tools = call['request']['messages'], call['request'].get('tools', [])
        previous = cur['last_request'] if cur else None
        tools_ok = cur is not None and (tools == cur['tools'] or merge_tool_changes)
        native_responses = call.get('api_format') == 'responses'
        # A Responses assistant output can replay as multiple native items
        # (opaque reasoning + several calls). The chat merger replaces one
        # assistant message; applying it here would relabel/drop tool targets.
        # Keep each native exchange as its own segment until native multi-turn
        # training assembly is supported. The viewer still shows real Sessions.
        if tools_ok and not native_responses and messages[:len(previous)] == previous:
            if tools != cur['tools']:
                cur['tools'], cur['tool_changes'] = tools, cur['tool_changes'] + 1
            extra = messages[len(previous):]
            if extra and extra[0]['role'] == 'assistant':
                # The harness's replay of the previous turn is what later steps saw.
                cur['replay_mismatches'] += not _same_calls(extra[0], cur['messages'][-1])
                cur['messages'][-1] = dict(extra[0], weight=1)
                extra = extra[1:]
            cur['messages'] += _context(extra)
        else:
            reason = ('responses_native_request' if native_responses else
                      'session_start' if cur is None else
                      'tools_changed' if tools != cur['tools'] else 'history_rewritten')
            if cur:
                result.append(cur)
            cur = {'messages': _context(messages), 'tools': tools, 'reason': reason, 'calls': [],
                   'replay_mismatches': 0, 'tool_changes': 0}
        cur['messages'].append(dict(call['response']['message'], weight=1))
        cur['last_request'] = messages
        cur['calls'].append(call)
    if cur:
        result.append(cur)
    return result


def _usage(call: dict) -> dict:
    usage = (call.get('response') or {}).get('usage') or {}
    return {'prompt_tokens': usage.get('prompt_tokens', usage.get('input_tokens')),
            'cached_tokens': (usage.get('prompt_tokens_details') or usage.get('input_tokens_details') or {}).get('cached_tokens'),
            'completion_tokens': usage.get('completion_tokens', usage.get('output_tokens'))}


def _scene_outcome(capture_scene_dir: Path | None) -> dict:
    report = capture_scene_dir / 'report.json' if capture_scene_dir else None
    if not report or not report.exists():
        return {}
    from osnativeworld.bounded_json import load_json
    data = load_json(report)
    return {'result': data.get('result'), 'subject_aborted': data.get('subject_aborted'),
            'unexecuted_nodes': len(data.get('unexecuted_nodes') or []),
            'failed_node': next((n.get('node_id') for n in data.get('node_results', []) if n.get('error')), None)}


def _session_sample(scene: str, session_id: str, number: int, seg: dict, outcome: dict) -> dict:
    usages = [_usage(call) for call in seg['calls']]
    assistants = [m for m in seg['messages'] if m['role'] == 'assistant']
    return {
        'version': 'osnative-session-1',
        'messages': seg['messages'],
        'tools': seg['tools'],
        'meta_info': {
            'scene': scene, 'session_id': session_id, 'segment': number, 'segment_reason': seg['reason'],
            'api_format': seg['calls'][0].get('api_format', 'chat_completions'),
            'teacher': seg['calls'][0]['model'],
            'reasoning_effort': seg['calls'][0]['request'].get('reasoning_effort'),
            'rounds': len(seg['calls']), 'assistant_num': len(assistants),
            'trained_assistant_num': sum(m.get('weight') == 1 for m in assistants),
            'tool_num': sum(m['role'] == 'tool' for m in seg['messages']),
            'tool_changes': seg['tool_changes'],
            **{key: sum(u[key] or 0 for u in usages) for key in ('prompt_tokens', 'cached_tokens', 'completion_tokens')},
            'degraded_calls': sum(len(call['failed_attempts']) for call in seg['calls']),
            'replay_mismatches': seg['replay_mismatches'],
            'call_ids': [call['call_id'] for call in seg['calls']],
            'request_sha256': [call['request_sha256'] for call in seg['calls']],
            'scene_outcome': outcome,
        },
    }


def _step_sample(scene: str, call: dict, outcome: dict) -> dict:
    return {
        'version': 'osnative-step-1',
        'messages': call['request']['messages'],
        'tools': call['request'].get('tools', []),
        'completion': call['response']['message'] if call['ok'] else None,
        **({'native_request': call['native_request'],
            'native_response': (call.get('response') or {}).get('provider_response'),
            'projection_note': 'messages is a readable projection; native_request and archived bodies preserve Responses items.'}
           if call.get('api_format') == 'responses' else {}),
        'meta_info': {
            'scene': scene, 'component': call['component'], 'session_id': call['session_id'],
            'api_format': call.get('api_format', 'chat_completions'),
            'teacher': call['model'], 'reasoning_effort': call['request'].get('reasoning_effort'),
            'call_id': call['call_id'], 'request_sha256': call['request_sha256'], **_usage(call),
            'ok': call['ok'], 'failed_attempts': call['failed_attempts'], 'scene_outcome': outcome,
            **({'attribution': call['attribution']} if call.get('attribution') else {}),
        },
    }


def build_datasets(bundle_root: Path, output: Path, *, task_results: Path | None = None) -> dict:
    """bundle_root holds raw/<scene>/; output receives the dataset files.

    task_results: optional CSV (scene,task_id,score,evaluation_status[,note]) that
    overrides the run's scores/tasks.csv, e.g. for training runs nobody scored."""
    from .trajectory_tasks import (attribute_side_calls, attempt_started, dataset_role, load_logs, segment_triggers,
                                   task_results as load_results, task_sessions, write_task_folders)
    output.mkdir(parents=True, exist_ok=True)
    files: dict[str, list[dict]] = defaultdict(list)
    stats: dict = {'protocol': 'osnative.trajectory_datasets.v1', 'scenes': {}}
    for scene_root in sorted((bundle_root / 'raw').iterdir()):
        if not (scene_root / 'requests').is_dir():
            continue
        scene = scene_root.name
        bundle = json.loads((scene_root / 'bundle.json').read_text()) if (scene_root / 'bundle.json').exists() else {}
        capture_scene = Path(bundle['capture_scene_dir']) if bundle.get('capture_scene_dir') else None
        outcome = _scene_outcome(capture_scene)
        calls = load_calls(scene_root / 'requests')
        sessions = set(bundle.get('sessions') or [])
        logs_dir = (scene_root / 'logs' if (scene_root / 'logs').is_dir()
                    else capture_scene / 'runs' if capture_scene else None)
        logs = load_logs(logs_dir)
        attribution = attribute_side_calls(calls, logs, sessions)
        scenario = (json.loads((capture_scene / 'scenario.json').read_text())
                    if capture_scene and (capture_scene / 'scenario.json').exists() else {})
        tasks = task_sessions(scenario, logs['routing'], sessions)
        tasks_of = defaultdict(list)
        for task, task_session_ids in tasks.items():
            for session_id in task_session_ids:
                tasks_of[session_id].append(task)
        results = load_results(capture_scene, task_results) if tasks else {}
        score_of = lambda task: (results.get((scene, task)) or {}).get('score')
        scene_steps = []
        for call in calls:
            sample = _step_sample(scene, call, outcome)
            linked = (call.get('attribution') or {}).get('sessions') or [call['session_id']]
            sample['meta_info']['at'] = call['at']
            sample['meta_info']['task_ids'] = sorted({t for s in linked for t in tasks_of.get(s, [])})
            sample['meta_info']['task_scores'] = {t: score_of(t) for t in sample['meta_info']['task_ids']}
            files[f"{call['component'] or 'unknown'}_steps"].append(sample)
            scene_steps.append(sample)
        by_session = defaultdict(list)
        for call in calls:
            if call['component'] == 'agent' and call['ok']:
                by_session[call['session_id']].append(call)
        scene_stats = {'calls': len(calls), 'components': dict(Counter(c['component'] for c in calls)),
                       'failed_calls': sum(not c['ok'] for c in calls),
                       'failed_attempts': sum(len(c['failed_attempts']) for c in calls),
                       'sessions': len(by_session), 'side_call_attribution': attribution}
        merged_rows = []
        for name, merge in (('agent_sessions', False), ('agent_sessions_merged_tools', True)):
            reasons = Counter()
            for session_id, session_calls in by_session.items():
                for number, seg in enumerate(segments(session_calls, merge_tool_changes=merge)):
                    sample = _session_sample(scene, session_id, number, seg, outcome)
                    meta = sample['meta_info']
                    meta['started_at'], meta['at'] = seg['calls'][0]['at'], seg['calls'][-1]['at']
                    meta['task_ids'] = sorted(tasks_of.get(session_id, []))
                    meta['task_scores'] = {t: score_of(t) for t in meta['task_ids']}
                    files[name].append(sample)
                    if merge:
                        merged_rows.append(sample)
                    reasons[seg['reason']] += 1
            segment_triggers([r for r in files[name] if r['meta_info']['scene'] == scene], scenario)
            scene_stats[name] = {'samples': sum(reasons.values()), 'split_reasons': dict(reasons)}
        if tasks:
            scene_stats['tasks'] = write_task_folders(output, scene, tasks, results, merged_rows, scene_steps,
                                                      scenario=scenario, role=dataset_role(capture_scene),
                                                      raw_dir=str(scene_root), generated=attempt_started(capture_scene))
        stats['scenes'][scene] = scene_stats
    (output / 'preview').mkdir(exist_ok=True)
    stats['files'] = {}
    for name, rows in sorted(files.items()):
        with open(output / f'{name}.jsonl', 'w', encoding='utf-8') as handle:
            for row in rows:
                handle.write(json.dumps(row, ensure_ascii=False) + '\n')
        stats['files'][f'{name}.jsonl'] = len(rows)
        if not rows:
            # A first-request provider rejection has no successful Session
            # sample. Keep its failed step and empty Session files exportable.
            (output / 'preview' / f'{name}.json').unlink(missing_ok=True)
            continue
        sample = (max(rows, key=lambda r: r['meta_info']['rounds']) if name.startswith('agent_sessions')
                  else next((r for r in rows if r.get('completion')), rows[0]))
        (output / 'preview' / f'{name}.json').write_text(json.dumps(sample, ensure_ascii=False, indent=1))
    (output / 'manifest.json').write_text(json.dumps(stats, ensure_ascii=False, indent=1))
    return stats
