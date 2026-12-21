"""Tie model calls to Sessions and benchmark tasks.

Agent calls carry their Session id in the request archive. Routing, memory and
notification-triage calls do not, so each one is matched to its runtime log
record (runs/_routing/router.jsonl, _memory/memory.jsonl,
_notification_triage/decisions.jsonl) by identical model output text. A task
is tied to Sessions through the scenario timeline: each user_turn node names
its task_id, and the router log says which Session received that message.
"""
from __future__ import annotations

import csv
import hashlib
import json
from collections import defaultdict
from pathlib import Path

LOG_FILES = {'routing': '_routing/router.jsonl', 'memory': '_memory/memory.jsonl',
             'notification_triage': '_notification_triage/decisions.jsonl'}


def _rows(path: Path) -> list[dict]:
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def load_logs(logs_dir: Path | None) -> dict[str, list[dict]]:
    return {name: _rows(logs_dir / rel) if logs_dir else [] for name, rel in LOG_FILES.items()}


def _text(call: dict) -> str:
    return (((call.get('response') or {}).get('message') or {}).get('content') or '').strip()


def _json(text: str):
    text = text.strip().removeprefix('```json').removesuffix('```').strip()
    try:
        return json.loads(text)
    except (json.JSONDecodeError, TypeError):
        return None


def _pick(hits: list[dict], recorded_at: str, used: set[str]) -> dict | None:
    """The latest unused call that started before its log record was written.

    If the clocks disagree and no call precedes the record, accept only a unique match."""
    hits = [c for c in hits if c['call_id'] not in used]
    earlier = [c for c in hits if c['at'] <= recorded_at]
    if earlier:
        return max(earlier, key=lambda c: c['at'])
    return hits[0] if len(hits) == 1 else None


def attribute_side_calls(calls: list[dict], logs: dict[str, list[dict]], sessions: set[str]) -> dict:
    """Set call['attribution'] = {sessions, ...} on matched side calls; return match counts."""
    by_component = defaultdict(list)
    for call in calls:
        if call['ok'] and call['component'] in LOG_FILES:
            by_component[call['component']].append(call)
    used: set[str] = set()
    stats = {name: {'logged': 0, 'matched': 0} for name in LOG_FILES}

    def attach(component, hits, record, attribution):
        stats[component]['logged'] += 1
        call = _pick(hits, record.get('recorded_at', ''), used)
        if call:
            used.add(call['call_id'])
            call['attribution'] = attribution
            stats[component]['matched'] += 1

    for record in logs['routing']:
        if not record.get('model_call_attempted') or record.get('model_output') is None:
            continue
        if record.get('selected_session_id') not in sessions:
            continue
        output = record['model_output']
        expected = output if not isinstance(output, str) else _json(output)
        query = (record.get('model_input') or {}).get('current_message') or ''
        hits = [c for c in by_component['routing'] if _json(_text(c)) == expected
                and query in json.dumps(c['request'].get('messages'), ensure_ascii=False)]
        attach('routing', hits, record, {'sessions': [record['selected_session_id']],
                                         'route_kind': record.get('route_kind'), 'query_id': record.get('query_id')})
    for record in logs['memory']:
        if record.get('skipped') or record.get('session_id') not in sessions or not record.get('model_output'):
            continue
        hits = [c for c in by_component['memory'] if _text(c) == record['model_output'].strip()]
        attach('memory', hits, record, {'sessions': [record['session_id']], 'turn': record.get('turn')})
    for record in logs['notification_triage']:
        tasks = (record.get('input') or {}).get('tasks') or []
        candidates = [t.get('session_id') for t in tasks if t.get('session_id') in sessions]
        if not record.get('raw_output') or not candidates:
            continue
        session_of = {t.get('task_id'): t.get('session_id') for t in tasks}
        choices = (_json(record['raw_output']) or {}).get('choices') or []
        decisions = {session_of[c['task_id']]: c.get('mode') for c in choices
                     if isinstance(c, dict) and session_of.get(c.get('task_id')) in sessions}
        hits = [c for c in by_component['notification_triage'] if _text(c) == record['raw_output'].strip()]
        attach('notification_triage', hits, record, {'sessions': candidates, 'decisions': decisions})
    return stats


def task_sessions(scenario: dict, router_rows: list[dict], sessions: set[str]) -> dict[str, list[str]]:
    """task_id -> Sessions that received one of the task's user messages."""
    by_message = defaultdict(set)
    for row in router_rows:
        message = ((row.get('model_input') or {}).get('current_message') or '').strip()
        if message and row.get('selected_session_id') in sessions:
            by_message[message].add(row['selected_session_id'])
    result = defaultdict(set)
    for node in scenario.get('timeline') or []:
        if node.get('kind') == 'user_turn' and node.get('task_id') and node.get('message'):
            result[node['task_id']] |= by_message.get(node['message'].strip(), set())
    return {task: sorted(found) for task, found in result.items()}


def run_dir_of(scene_dir: Path) -> Path | None:
    return next((p.parent for p in scene_dir.parents if p.name == 'capture'), None)


def _final_checks(run: Path, scene_dir: Path) -> dict[str, dict]:
    """task_id -> {result, checks} from this attempt's final scoring result.

    A scene may hold a program-only result (judge pending, scores null) next to
    the final one; both cite the same report. The final one has every score set."""
    sha = hashlib.sha256((scene_dir / 'report.json').read_bytes()).hexdigest()
    candidates = []
    for path in sorted((run / 'scores/scores' / scene_dir.name).glob('*/results/*/result.json')):
        data = json.loads(path.read_text())
        if data.get('source_report_sha256') == sha:
            tasks = data.get('task_results') or []
            candidates.append((sum(t.get('score') is not None for t in tasks), path, tasks))
    if not candidates:
        return {}
    _, path, tasks = max(candidates, key=lambda c: c[0])
    out = {}
    for task in tasks:
        checks = [{'kind': kind, 'rule_id': rule.get('rule_id'), 'passed': rule.get('passed'),
                   'stages': rule.get('stages'), 'triggered_stage': rule.get('triggered_stage')}
                  for kind, rules in (('milestone', task.get('milestones')), ('minefield', task.get('minefields')))
                  for rule in rules or []]
        out[task['task_id']] = {'result': task.get('result'), 'evidence_complete': task.get('evidence_complete'),
                                'checks': checks, 'result_file': str(path)}
    return out


def task_results(scene_dir: Path | None, extra: Path | None = None) -> dict[tuple[str, str], dict]:
    """(scene, task_id) -> {score, evaluation_status, result, checks, source}.

    The run's scores/tasks.csv and its final per-check results, then explicit overrides."""
    found = {}
    sources = []
    run = run_dir_of(scene_dir) if scene_dir else None
    if run and (run / 'scores/tasks.csv').exists():
        sources.append((run / 'scores/tasks.csv', 'run_scores'))
    if extra:
        sources.append((extra, 'task_results_file'))
    checks = _final_checks(run, scene_dir) if run and scene_dir and (scene_dir / 'report.json').exists() else {}
    for path, origin in sources:
        with open(path, encoding='utf-8-sig') as handle:
            for row in csv.DictReader(handle):
                if scene_dir and row['scene'] != scene_dir.name:
                    continue
                score = row.get('score')
                entry = {'score': float(score) if score not in (None, '') else None,
                         'evaluation_status': row.get('evaluation_status') or None,
                         'note': row.get('note') or None, 'source': origin}
                if origin == 'run_scores' and row['task_id'] in checks:
                    entry.update(checks[row['task_id']])
                found[(row['scene'], row['task_id'])] = entry
    return found


_TITLES: dict[str, str] | None = None


def task_title(task_id: str) -> str | None:
    """Title from benchmark/**/tasks/*/task.json (evaluation and training tasks)."""
    global _TITLES
    if _TITLES is None:
        _TITLES = {}
        root = Path(__file__).resolve().parents[2] / 'benchmark'
        for path in root.glob('**/tasks/*/task.json'):
            try:
                data = json.loads(path.read_text())
            except (OSError, json.JSONDecodeError):
                continue
            metadata = data.get('metadata') or {}
            if data.get('task_id') and metadata.get('title'):
                _TITLES[data['task_id']] = metadata['title']
    return _TITLES.get(task_id)


def task_info(scenario: dict, task_id: str) -> dict:
    """What the task asks: its establishing user message and later user turns."""
    definition = next((t for t in scenario.get('tasks') or [] if t.get('task_id') == task_id), {})
    turns = [{'node': n['id'], 'at': n.get('at'), 'transition': n.get('transition'), 'message': n.get('message')}
             for n in scenario.get('timeline') or [] if n.get('kind') == 'user_turn' and n.get('task_id') == task_id]
    establishing = definition.get('establishment_node')
    return {
        'task_id': task_id, 'title': task_title(task_id),
        'instruction': next((t['message'] for t in turns if t['node'] == establishing), turns[0]['message'] if turns else None),
        'establishment_node': establishing, 'closes_at': definition.get('closes_at'),
        'user_turns': turns,
        'lifecycle_form': definition.get('lifecycle_form'), 'dominant_capability': definition.get('dominant_capability'),
        'milestones': [m.get('id') for m in definition.get('milestones') or []],
    }


def segment_triggers(rows: list[dict], scenario: dict) -> None:
    """Mark what started each agent segment: a user turn, a task trigger, or a context rewrite.

    Rebuilt contexts repeat the original instruction, so a user turn counts
    only the first time its message appears in a Session's segments."""
    turns = [(n['id'], n['message']) for n in scenario.get('timeline') or []
             if n.get('kind') == 'user_turn' and n.get('message')]
    task_of = {n['id']: n.get('task_id') for n in scenario.get('timeline') or []}
    seen = defaultdict(set)
    for row in rows:
        meta = row['meta_info']
        text = json.dumps([m.get('content') for m in row['messages'] if m['role'] == 'user'], ensure_ascii=False)
        new = [node for node, message in turns
               if json.dumps(message, ensure_ascii=False)[1:-1] in text and node not in seen[meta['session_id']]]
        seen[meta['session_id']].update(new)
        if new:
            meta['trigger'] = {'kind': 'user_turn', 'nodes': [{'node': node, 'task_id': task_of.get(node)} for node in new]}
        elif 'task-triggered activation' in text:
            meta['trigger'] = {'kind': 'task_trigger'}
        else:
            meta['trigger'] = {'kind': 'context_rewrite'}


def demo_meta(meta: dict, task: dict, result: dict | None, role: str, raw_dir: str, messages: list[dict],
              generated: str | None = None) -> dict:
    """demo.jsonl's labels next to our own provenance fields.

    generated: the attempt's host start time; archive timestamps may follow the device's simulated clock."""
    score = (result or {}).get('score')
    return {
        **meta,
        'query_source': 'benchmark', 'language': 'zh', 'category': 'agent',
        'response_generate_time': (generated or meta.get('at') or '')[:10] or None,
        'source_dataset_role': role,
        'task': task,
        'task_result': result,
        'unique_info': {
            'path': raw_dir,
            'is_skill': any(c['function']['name'] == 'skill' for m in messages for c in m.get('tool_calls') or []),
            'info': {
                'complete_result': int(score is not None),
                'correct_result': None if score is None else int(score >= 1),
                'rounds': meta.get('rounds'), 'number_of_turns': meta.get('rounds'),
                'assistant_num': meta.get('assistant_num'), 'tool_num': meta.get('tool_num'),
                'tokens': meta.get('completion_tokens'), 'degraded_calls': meta.get('degraded_calls'),
            },
            'eval_info': [{'task_id': task['task_id'], 'score': score,
                           'evaluation_status': (result or {}).get('evaluation_status'),
                           'result': (result or {}).get('result'), 'checks': (result or {}).get('checks') or [],
                           'note': (result or {}).get('note')}],
            'task_done': bool(score is not None and score >= 1),
        },
    }


def demo_messages(messages: list[dict]) -> list[dict]:
    """demo.jsonl conventions: string content and arguments, reasoning_content on every assistant turn."""
    out = []
    for message in messages:
        message = json.loads(json.dumps(message))
        if message.get('content') is None:
            message['content'] = ''
        if message['role'] == 'assistant':
            message.setdefault('reasoning_content', '')
        for call in message.get('tool_calls') or []:
            if not isinstance(call['function'].get('arguments'), str):
                call['function']['arguments'] = json.dumps(call['function']['arguments'], ensure_ascii=False)
        out.append(message)
    return out


def attempt_started(scene_dir: Path | None) -> str | None:
    path = scene_dir / 'attempt.json' if scene_dir else None
    return json.loads(path.read_text()).get('started_at') if path and path.exists() else None


def dataset_role(scene_dir: Path | None) -> str | None:
    """evaluation / training, as the attempt's run summary records it."""
    if not scene_dir:
        return None
    summary = scene_dir.parents[1] / 'summary.json'
    if summary.exists():
        data = json.loads(summary.read_text())
        role = next((s.get('dataset_role') for s in data.get('scenes') or [] if s.get('name') == scene_dir.name), None)
        if role or data.get('dataset_role'):
            return role or data['dataset_role']
    return 'training' if 'training' in scene_dir.parts else 'evaluation'


def write_task_folders(output: Path, scene: str, tasks: dict[str, list[str]], results: dict,
                       session_rows: list[dict], step_rows: list[dict], *, scenario: dict,
                       role: str | None, raw_dir: str, generated: str | None = None) -> dict:
    """tasks/<scene>/<task_id>/{agent_sessions.jsonl, side_steps.jsonl, task.json}."""
    shared = defaultdict(list)
    for task, sessions in tasks.items():
        for session in sessions:
            shared[session].append(task)
    summary = {}
    for task, sessions in sorted(tasks.items()):
        folder = output / 'tasks' / scene / task
        folder.mkdir(parents=True, exist_ok=True)
        result = results.get((scene, task))
        info_task = task_info(scenario, task)
        agent = []
        for row in session_rows:
            if row['meta_info']['session_id'] in sessions:
                messages = demo_messages(row['messages'])
                meta = demo_meta(dict(row['meta_info'], task_id=task), info_task, result, role, raw_dir, messages,
                                 generated)
                agent.append(dict(row, version='2.0.0', messages=messages, meta_info=meta))
        side = []
        for row in step_rows:
            attribution = row['meta_info'].get('attribution') or {}
            mine = [s for s in attribution.get('sessions', []) if s in sessions]
            if not mine or not row.get('completion'):
                continue
            context = [dict(m, weight=0) if m['role'] == 'assistant' else m for m in row['messages']]
            messages = demo_messages(context + [dict(row['completion'], weight=1)])
            meta = dict(row['meta_info'], task_id=task)
            if 'decisions' in attribution:
                meta['task_decision'] = {s: attribution['decisions'].get(s) for s in mine}
            side.append({'version': '2.0.0', 'messages': messages, 'tools': row['tools'],
                         'meta_info': demo_meta(meta, info_task, result, role, raw_dir, messages, generated)})
        for name, rows in (('agent_sessions.jsonl', agent), ('side_steps.jsonl', side)):
            (folder / name).write_text(''.join(json.dumps(r, ensure_ascii=False) + '\n' for r in rows))
        info = {'scene': scene, 'task_id': task, 'task': info_task, 'source_dataset_role': role, 'sessions': sessions,
                'sessions_shared_with': {s: [t for t in shared[s] if t != task] for s in sessions if len(shared[s]) > 1},
                'result': result,
                'segments': [{'session_id': r['meta_info']['session_id'], 'segment': r['meta_info']['segment'],
                              'trigger': r['meta_info'].get('trigger'), 'rounds': r['meta_info']['rounds']}
                             for r in agent],
                'agent_samples': len(agent),
                'agent_targets': sum(r['meta_info']['trained_assistant_num'] for r in agent),
                'side_steps': {c: sum(r['meta_info']['component'] == c for r in side) for c in LOG_FILES}}
        (folder / 'task.json').write_text(json.dumps(info, ensure_ascii=False, indent=1))
        summary[task] = {k: info[k] for k in ('sessions', 'agent_samples', 'agent_targets', 'side_steps')}
        summary[task]['score'] = result['score'] if result else None
    return summary
