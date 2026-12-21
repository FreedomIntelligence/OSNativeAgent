#!/usr/bin/env python3
"""Build a local, offline conversation viewer from export_trajectories.py bundles.

python scripts/build_trajectory_viewer.py --bundle results/trajectories/<model>/<run> \
    [--bundle ...] --output results/trajectory-viewer/<name> [--source-snapshot PATH]

Reads original capture events and EVERY archived HTTP attempt, including failures.
No device access, model inference, rescoring, or changes to source artifacts.
"""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
import difflib
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.trajectory_sft import parse_stream
from osnativeworld.trajectory_protocol import request_messages
from osnativeworld.request_costs import captured_request_costs
from osnativeworld.evaluation.user_requests import scenario_user_requests


def read_json(path):
    from osnativeworld.bounded_json import load_json
    return load_json(path)


def rows(path):
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def write_data(output, key, value):
    path = output / 'data' / (key + '.js')
    path.parent.mkdir(parents=True, exist_ok=True)
    # External scripts also work under file://; data never becomes HTML.
    path.write_text('window.TRACE_DATA[' + json.dumps(key) + ']=' +
                    json.dumps(value, ensure_ascii=True, separators=(',', ':')) + ';\n')
    return 'data/' + key + '.js'


def session_events(folder):
    """Merge authoritative sequence numbers, retaining raw event provenance."""
    merged = []
    for name in ('model.jsonl', 'tools.jsonl'):
        path = folder / name
        for line, event in enumerate(rows(path), 1):
            merged.append((event, {'file': str(path), 'line': line}))
    merged.sort(key=lambda item: item[0].get('event_seq', 0))
    events, current_turn, delivered = [], 0, {}
    for i, (event, source) in enumerate(merged):
        data = event.get('data') or {}
        kind = event.get('event_type')
        if isinstance(data.get('turn'), int):
            current_turn = data['turn']
        turn = current_turn
        messages = []
        if kind == 'agent/inbox/spliced':
            messages = data.get('inserted') or []
            if data.get('target') == 'next-turn':
                following = next((e.get('data', {}).get('turn') for e, _ in merged[i + 1:]
                                  if e.get('event_type') == 'turn/start'), None)
                turn = following if following is not None else current_turn + 1
        elif kind in ('assistant/message', 'user/message', 'tool/result'):
            messages = [data.get('message') or data]
        elif kind == 'tool/call':
            messages = [{'role': 'tool_call', 'name': data.get('name'),
                         'call_id': data.get('callId'), 'content': data.get('arguments')}]
        elif kind in ('turn/start', 'turn/end') or 'error' in (kind or ''):
            messages = [{'role': 'event', 'content': data}]
        for number, message in enumerate(messages):
            origin = (message.get('source') or {}).get('kind', '')
            role = message.get('role', 'tool_result' if kind == 'tool/result' else 'user')
            if kind == 'tool/result':
                role = 'tool_result'
            if role == 'user' and origin != 'android_query':
                role = 'context'
            identity = message.get('id') or (message.get('source') or {}).get('queryId')
            signature = (identity, json.dumps(message.get('content'), sort_keys=True))
            # Inbox insertion and user/message are two records of the SAME delivery.
            # Match identity + exact body, never deduplicate by text alone.
            previous = delivered.get(signature) if role == 'user' and identity else None
            if previous and previous['kind'] == 'agent/inbox/spliced' and kind == 'user/message':
                previous.setdefault('related_records', []).append({'source': source, 'raw': event})
                continue
            events.append({'id': f"e{event.get('event_seq')}-{number}",
                           'seq': event.get('event_seq'), 'turn': turn, 'step': data.get('step'),
                           'time': event.get('event_time') or event.get('recorded_at'),
                           'kind': kind, 'role': role, 'origin': origin,
                           'name': message.get('name'), 'call_id': message.get('call_id'),
                           'content': message.get('content'), 'source': source, 'raw': event})
            if role == 'user' and identity:
                delivered[signature] = events[-1]
    return events


def export_attempt(folder, output, key):
    events = rows(folder / 'events.jsonl')
    head = events[0]
    request_bytes = (folder / 'request.body').read_bytes()
    response_bytes = (folder / 'response.body').read_bytes() if (folder / 'response.body').exists() else b''
    request = json.loads(request_bytes)
    response_text = response_bytes.decode('utf-8', errors='replace')
    messages = request_messages(request)
    response = parse_stream(response_text)
    kinds = {e.get('event') for e in events}
    returned = response['message']
    ok = ('response_complete' in kinds and not response['errors'] and
          bool(returned.get('content', '').strip() or returned.get('tool_calls')))
    expected = head.get('request_sha256')
    actual = sha(request_bytes)
    if expected and expected != actual:
        raise ValueError(f'Request hash mismatch: {folder}')
    metadata = {'key': key, 'call_id': head.get('call_id'), 'attempt_id': head.get('attempt_id'),
                'component': head.get('component'), 'session_id': head.get('session_id'),
                'time': head.get('recorded_at'), 'model': head.get('request_model'),
                'ok': bool(ok), 'usage': response.get('usage') or {},
                'request_sha256': actual, 'response_sha256': sha(response_bytes),
                'source': str(folder), 'message_count': len(messages),
                'api_format': 'chat_completions' if 'messages' in request else 'responses'}
    write_data(output, key, {**metadata, 'request': request, 'response': response,
                            'display_messages': messages,
                            'raw_response': response_text, 'archive_events': events})
    return metadata


def skill_audit(snapshot):
    paths = sorted((snapshot / 'runtime/dsh-osnative/skills').glob('*/SKILL.md'))
    paths += [snapshot / 'runtime/dsh-osnative/src/prompt-sections.ts']
    files = []
    for path in paths:
        relative = str(path.relative_to(snapshot))
        current = path.read_text()
        old = subprocess.run(['git', 'show', 'HEAD:' + relative], cwd=snapshot,
                             capture_output=True, text=True)
        diff = ''.join(difflib.unified_diff(old.stdout.splitlines(True), current.splitlines(True),
                                         fromfile='HEAD/' + relative, tofile='run/' + relative))
        files.append({'path': relative, 'text': current, 'diff': diff,
                      'sha256': sha(path.read_bytes()), 'baseline_available': old.returncode == 0})
    return {'source_snapshot': str(snapshot), 'baseline': 'snapshot Git HEAD (not the paper version)',
            'note': 'Skill 与提示词包含根据开发失败补充的通用约束。这里提供冻结运行版本全文及相对其 Git HEAD 的差异；不能据此将这两个开发场景当作未见测试集。实际每次发送内容以“模型请求”中的 messages / tools 为准。',
            'files': files}


def run_statistics(run_root, capture_scene, scene):
    path = run_root / 'statistics/statistics.json'
    if path.exists():
        return read_json(path)
    # An interrupted capture has evidence and cost, but no task grades.
    # Never turn the absence of scoring into a zero score.
    report_path = capture_scene / 'report.json'
    report = read_json(report_path)
    scenario = read_json(capture_scene / 'scenario.json')
    cost = captured_request_costs(report_path, report)
    if cost is None:
        raise ValueError(f'Missing request ledger for unscored capture: {capture_scene}')
    tasks = [{'scene': scene, 'task_id': t['task_id'], 'title': t.get('title', ''),
              'score': None, 'evaluation_status': 'unscored'} for t in scenario['tasks']]
    return {'model': report['agent']['model']['model'],
            'evaluation_status': report.get('result', 'unscored'),
            'overall': {'tasks': len(tasks), 'passed': None, 'failed': None,
                        'unresolved': len(tasks), 'success_percent': None},
            'resources': cost[0], 'resource_source': cost[2]['path'], 'tasks': tasks,
            'user_requests': scenario_user_requests(report)}


def build(bundles, output, snapshot=None):
    if output.exists():
        raise ValueError('Output already exists; choose a new directory to preserve earlier exports')
    output.mkdir(parents=True)
    manifest = {'version': 1, 'created_at': datetime.now(timezone.utc).isoformat(), 'runs': []}
    for bundle_root in bundles:
        datasets = read_json(bundle_root / 'datasets/manifest.json')
        for scene_root in sorted((bundle_root / 'raw').iterdir()):
            if not (scene_root / 'bundle.json').exists():
                continue
            bundle = read_json(scene_root / 'bundle.json')
            if bundle.get('missing_calls'):
                raise ValueError(f'Archive has missing calls: {scene_root}')
            scene = bundle['scene']
            capture_scene = Path(bundle['capture_scene_dir'])
            run_root = next(p.parent for p in capture_scene.parents if p.name == 'capture')
            stats = run_statistics(run_root, capture_scene, scene)
            run_id = f"run{len(manifest['runs']) + 1}"
            run = {'id': run_id, 'model': stats['model'], 'scene': scene, 'name': run_root.name,
                   'source': str(run_root), 'bundle': str(bundle_root), 'overall': stats['overall'],
                   'resources': stats['resources'], 'sessions': [], 'calls': [], 'tasks': [],
                   'evaluation_status': stats.get('evaluation_status', 'scored'),
                   'resource_source': stats.get('resource_source', str(run_root / 'statistics/statistics.json')),
                   'tool_calls': 0, 'user_requests': stats.get('user_requests')}
            tasks = datasets['scenes'][scene].get('tasks', {})
            for task in stats['tasks']:
                if task['scene'] == scene:
                    run['tasks'].append({**task, 'sessions': tasks.get(task['task_id'], {}).get('sessions', [])})
            for sid in bundle['sessions']:
                events = session_events(capture_scene / 'runs' / sid)
                run['tool_calls'] += sum(e['role'] == 'tool_call' for e in events)
                key = f'{run_id}-{sid}'
                write_data(output, key, events)
                first_user = next((e for e in events if e['role'] == 'user'), None)
                run['sessions'].append({'id': sid, 'key': key, 'events': len(events),
                                        'first_time': events[0]['time'] if events else '',
                                        'turns': sorted(set(e['turn'] for e in events)),
                                        'roles': dict(Counter(e['role'] for e in events)),
                                        'first_user': first_user['content'] if first_user else None})
            run['sessions'].sort(key=lambda s: s['first_time'] or '')
            for folder in sorted((scene_root / 'requests').glob('*/*/*')):
                if (folder / 'events.jsonl').exists() and (folder / 'request.body').exists():
                    run['calls'].append(export_attempt(folder, output, f'{run_id}-call{len(run["calls"]) + 1}'))
            run['calls'].sort(key=lambda c: (c['time'] or '', c['call_id'] or '', c['attempt_id'] or ''))
            indexed_calls = {c['call_id'] for c in run['calls']}
            if len(indexed_calls) != bundle['calls_indexed']:
                raise ValueError(f'Call coverage differs from bundle: {scene_root}')
            run['coverage'] = {'logical_calls': len(indexed_calls), 'http_attempts': len(run['calls']),
                               'failed_attempts': sum(not c['ok'] for c in run['calls']),
                               'sessions': len(run['sessions']), 'missing_calls': bundle['missing_calls']}
            manifest['runs'].append(run)
    if snapshot:
        write_data(output, 'skills', skill_audit(snapshot))
        manifest['skills'] = 'skills'
    for path in (ROOT / 'scripts/trajectory_viewer').iterdir():
        if path.suffix in ('.html', '.js', '.css'):
            shutil.copy2(path, output / path.name)
    (output / 'manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2))
    write_data(output, 'manifest', manifest)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--bundle', type=Path, action='append', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--source-snapshot', type=Path)
    args = parser.parse_args()
    data = build([p.resolve() for p in args.bundle], args.output.resolve(),
                 args.source_snapshot.resolve() if args.source_snapshot else None)
    print(json.dumps({'viewer': str(args.output / 'index.html'),
                      'runs': [{k: r[k] for k in ('model', 'scene', 'coverage')} for r in data['runs']]}, indent=2))


if __name__ == '__main__':
    main()
