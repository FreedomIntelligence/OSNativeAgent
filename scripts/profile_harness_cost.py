#!/usr/bin/env python3
"""Profile main-agent model calls from exported DSH trajectories, without printing user data.

Usage counters come from the provider. Context sizes are UTF-8 bytes, NOT token
estimates; the replay excludes provider-specific hidden formatting and images.
Auxiliary calls and failed HTTP attempts belong in the experiment's statistics.
"""
from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import statistics


def encoded_size(value):
    return len(json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8'))


def projected(row):
    return isinstance(row.get('surfaceOp'), dict) and row['surfaceOp'].get('op') == 'replace'


def content(row):
    data = row['data']
    return data.get('message', data).get('content', [])


def category(row, calls):
    kind = row['event_type']
    if kind == 'tool/result':
        names = [calls.get(block.get('toolCallId'), '') for block in content(row)]
        if names and all(name == 'skill' for name in names):
            return 'skill_bodies'
        if names and all(name.startswith('os_task_') or name == 'os_wait_for_event' for name in names):
            return 'task_receipts'
        return 'other_tool_results'
    if kind == 'assistant/message':
        return 'assistant_history'
    source = row['data'].get('source', {})
    if source.get('plugin') == '@deepseek-ai/dsh-system-prompt':
        return 'runtime_snapshots'
    return 'context_' + source.get('kind', 'unknown')


def profile_session(path):
    rows = {}
    for name in ('model.jsonl', 'tools.jsonl'):
        file = path.parent / name
        if not file.exists():
            continue
        for line in file.read_text().splitlines():
            row = json.loads(line)
            if isinstance(row.get('event_seq'), int) and 'event_type' in row:
                rows[row['event_seq']] = row
    surface, calls, samples = [], {}, []
    header = {}
    for seq, row in sorted(rows.items()):
        kind, data = row['event_type'], row['data']
        if kind == 'request/header':
            header = data['header']
        if kind == 'tool/call':
            calls[data['callId']] = data['name']
        if kind == 'assistant/message' and not projected(row):
            sizes = Counter()
            for visible in surface:
                previous = rows[visible]
                sizes[category(previous, calls)] += encoded_size(content(previous))
            sizes['system'] = encoded_size(header.get('system', ''))
            sizes['tool_schemas'] = encoded_size(header.get('tools', []))
            names = [block['name'] for block in content(row) if block.get('type') == 'tool-call']
            wait_updates = 0
            for block in content(row):
                if block.get('type') != 'tool-call' or block.get('name') != 'os_wait_for_event':
                    continue
                try:
                    arguments = block.get('arguments', {})
                    arguments = json.loads(arguments) if isinstance(arguments, str) else arguments
                    wait_updates += len(arguments.get('updates', []))
                except (ValueError, TypeError, AttributeError):
                    pass
            bookkeeping = bool(names) and all(name.startswith('os_task_') or name.startswith('os_monitor_')
                or name in ('skill', 'os_session_read', 'os_wait_for_event') for name in names)
            samples.append({'session': path.parent.name, 'turn': data.get('turn'), 'step': data.get('step'),
                'model': header.get('config', {}).get('model'), 'usage': data.get('usage', {}),
                'tool_count': len(header.get('tools', [])), 'called_tools': names,
                'bookkeeping_only': bookkeeping, 'wait_checkpoint_tasks': wait_updates, 'surface_bytes': dict(sizes)})
        op = row.get('surfaceOp')
        if op == 'append':
            surface.append(seq)
        elif isinstance(op, dict) and op.get('op') == 'replace':
            # Surface order differs from journal order after a replacement.
            if op['start'] not in surface or op['end'] not in surface:
                raise ValueError(f'Incomplete surface history in {path}: {op}')
            start, end = surface.index(op['start']), surface.index(op['end'])
            surface[start:end + 1] = [seq]
    return samples


def summarize(samples):
    usage, coverage, sizes, tool_calls = Counter(), Counter(), Counter(), Counter()
    for sample in samples:
        for key in ('inputTokens', 'outputTokens', 'cacheReadTokens', 'cacheWriteTokens'):
            value = sample['usage'].get(key)
            if isinstance(value, (int, float)) and value >= 0:
                usage[key] += value
                coverage[key] += 1
        sizes.update(sample['surface_bytes'])
        tool_calls.update(sample['called_tools'])
    def distribution(values):
        return {'min': min(values), 'median': statistics.median(values), 'max': max(values)} if values else None
    total = sum(sizes.values())
    return {'main_model_responses': len(samples), 'sessions': len({s['session'] for s in samples}),
        'models': sorted({s['model'] for s in samples if s['model']}),
        'provider_usage_known_sums': dict(usage), 'provider_usage_reported_calls': dict(coverage),
        'usage_note': 'DSH inputTokens excludes cache buckets. Missing counters are unknown, not zero; this is main-agent response usage only.',
        'bookkeeping_only_responses': sum(s['bookkeeping_only'] for s in samples),
        'wait_only_responses': sum(s['called_tools'] == ['os_wait_for_event'] for s in samples),
        'wait_with_updates_responses': sum(s['wait_checkpoint_tasks'] > 0 for s in samples),
        'wait_checkpoint_tasks': sum(s['wait_checkpoint_tasks'] for s in samples),
        'calls_by_tool': dict(tool_calls.most_common()),
        'request_surface_bytes': distribution([sum(s['surface_bytes'].values()) for s in samples]),
        'tool_count': distribution([s['tool_count'] for s in samples]),
        'cumulative_surface_bytes': dict(sizes.most_common()),
        'surface_byte_shares': {key: round(value / total, 4) for key, value in sizes.most_common()} if total else {}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    # Select exported capture trajectories only, avoiding training/material copies.
    base = args.run / 'capture' if (args.run / 'capture').is_dir() else args.run
    paths = sorted(p for p in base.rglob('model.jsonl') if p.parent.name.startswith('osa_') and p.parent.parent.name == 'runs')
    samples = [sample for path in paths for sample in profile_session(path)]
    result = {'protocol': 'osnative.harness_cost_profile.v1', 'run': str(args.run.resolve()),
        'summary': summarize(samples), 'calls': samples,
        'limits': 'Surface bytes replay visible text/JSON only, not provider tokenization, cache billing, images or hidden adapter formatting. Bookkeeping classification includes necessary calls and is not a waste estimate. Auxiliary and failed HTTP costs require experiment accounting.'}
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(result['summary'], ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
