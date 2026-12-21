"""Offline statistics from saved task scores and scenario reports."""
from __future__ import annotations

import argparse
import csv
import json
from collections import Counter, defaultdict
from pathlib import Path

from .benchmark.token_usage import normalized_usage, token_value
from .evaluation.user_requests import PURPOSES, combine, scenario_user_requests
from .request_costs import captured_request_costs
from .bounded_json import file_sha256

CHALLENGES = {
    'intent_clarification': 'Clarify', 'information_integration': 'Integrate',
    'event_timing': 'Timing', 'adaptation_replanning': 'Replan',
    'risk_privacy_decision': 'Risk', 'basic_execution_control': 'Basic',
}


def load(path):
    from osnativeworld.bounded_json import load_json
    return load_json(path)


def resolve(base, reference):
    return (Path(base) / reference).resolve()


def outcome_counts(rows):
    decided = [t for t in rows if t.get('evaluation_status', 'complete') == 'complete']
    passed = sum(type(t.get('score')) is int and t['score'] == 1 for t in decided)
    failed = sum(type(t.get('score')) is int and t['score'] == 0 for t in decided)
    unknown = len(rows) - passed - failed
    return {'tasks': len(rows), 'passed': passed, 'failed': failed, 'unresolved': unknown,
            'success_percent': 100 * passed / len(rows) if rows and not unknown else None}


def reported_usage(row):
    """These input totals already include cache: never add it a second time."""
    input_tokens = token_value(row.get('input_tokens'))
    output_tokens = token_value(row.get('output_tokens'))
    return {'input_tokens': input_tokens, 'output_tokens': output_tokens,
            'total_tokens': input_tokens + output_tokens
            if input_tokens is not None and output_tokens is not None else None}


def component_usage(rows, calls, failed):
    if len(rows) > calls:
        raise ValueError('More usage records than registered model calls')
    usage = [reported_usage(row) for row in rows]
    known = [r for r in usage if r['total_tokens'] is not None]
    return {'calls': calls, 'failed_calls': failed,
            'usage_reported_calls': len(known), 'usage_unknown_calls': calls - len(known),
            'input_tokens_known': sum(r['input_tokens'] for r in known),
            'output_tokens_known': sum(r['output_tokens'] for r in known),
            'tokens_known': sum(r['total_tokens'] for r in known)}


def notification_rows(report_path, report, source, inputs=None):
    """Rebuild the saved prefix, rather than include later appended decisions."""
    expected = source.get('model_calls', 0)
    if expected == 0:
        return [], None
    sessions = set(report.get('agent', {}).get('session_ids', []))
    # Portable on-device captures own their archive next to the report. Prefer
    # that exact capture over an ancestor's potentially later worker history.
    local_archive = report_path.parent / 'runs/_notification_triage/decisions.jsonl'
    candidates = [local_archive] if local_archive.is_file() else []
    if not candidates:
        for ancestor in report_path.parents:
            workers = ancestor / 'workers'
            if workers.is_dir():
                candidates = sorted(workers.glob('*/runs/_notification_triage/decisions.jsonl'))
                if candidates:
                    break
    selected = []
    for path in candidates:
        if inputs is not None:
            inputs.add(path)
        for line in path.read_text().splitlines():
            row = json.loads(line)
            if any(t.get('session_id') in sessions for t in row.get('input', {}).get('tasks', [])):
                selected.append(row)
    selected.sort(key=lambda row: row.get('recorded_at', ''))
    selected = selected[:expected]
    failed = sum(row.get('error') is not None for row in selected)
    if len(selected) != expected or failed != source.get('failed_calls', failed):
        return [], 'Notification usage archive missing or differs from the saved capture'
    # Existing known sums identify the capture even when cache totals were null.
    for field, original in [('outputTokens', 'output_tokens'), ('inputTokens', 'uncached_input_tokens'),
                            ('cacheReadTokens', 'cache_read_tokens')]:
        expected_sum = source.get(original + '_known_sum')
        if expected_sum is not None:
            actual = sum(token_value((row.get('usage') or {}).get(field)) or 0 for row in selected)
            if actual != expected_sum:
                return [], 'Notification usage archive differs from its saved checksum counters'
    return [normalized_usage(row.get('usage')) for row in selected], None


def resource_counts(report_path, inputs=None):
    report = load(report_path)
    main = (report.get('model_round_resources') or {}).get('rounds', [])
    router = report.get('router_model_resources') or {}
    notifications = report.get('notification_model_resources') or {}
    resources = report.get('scenario_resources') or {}
    main_calls = resources.get('main_agent_model_responses', len(main))
    if token_value(main_calls) is None:
        raise ValueError('Missing main-agent call count: ' + str(report_path))
    router_rows = router.get('rounds', [])
    notify_rows, gap = notification_rows(report_path, report, notifications, inputs)
    components = {
        'main_agent': component_usage(main, main_calls,
            sum(r.get('stop_reason') in {'error', 'aborted'} for r in main)),
        'routing': component_usage(router_rows, router.get('model_calls', len(router_rows)),
            sum(r.get('fallback_reason') in {'ROUTER_UNAVAILABLE', 'ROUTER_TIMEOUT', 'ROUTER_INVALID_RESPONSE'}
                for r in router_rows)),
        'notification_triage': component_usage(notify_rows, notifications.get('model_calls', 0),
                                               notifications.get('failed_calls', 0)),
    }
    totals = {key: sum(value[key] for value in components.values()) for key in next(iter(components.values()))}
    if token_value(resources.get('model_calls')) is not None and totals['calls'] != resources['model_calls']:
        raise ValueError('Component counts differ from the saved scenario count: ' + str(report_path))
    totals['tokens'] = totals['tokens_known'] if not totals['usage_unknown_calls'] else None
    accounting = {'source': 'legacy_response_counters',
                  'scope': 'Main responses, routing and notification decisions; request retries, memory and compaction may be absent.'}
    try:
        ledger = captured_request_costs(report_path, report, inputs)
        if ledger is not None:
            ledger_totals, ledger_components, metadata = ledger
            # Do not replace a complete response archive with a truncated index.
            for name, expected in components.items():
                if ledger_components.get(name, {}).get('calls', 0) < expected['calls']:
                    raise ValueError('Request index has fewer ' + name + ' calls than the saved report')
            return ledger_totals, ledger_components, None, metadata
    except (ValueError, KeyError, TypeError) as error:
        gap = 'Request accounting unavailable: ' + str(error)
    if gap is None:
        gap = 'No complete request ledger; response counters omit possible retries, memory and compaction'
    return totals, components, gap, accounting


def event_counts(scenario):
    timeline = scenario['timeline']
    positions = {node['id']: i for i, node in enumerate(timeline)}
    counts = {}
    for task in scenario['tasks']:
        first = positions[task['establishment_node']]
        relevant = set()
        for node in timeline[first + 1:]:
            if node.get('kind') != 'world_event':
                continue
            if not any(op.get('template') != 'system.time.advance' for op in node.get('inject', [])):
                continue
            if any(edge.get('task_id') == task['task_id'] and edge.get('relation') == 'relevant'
                   for edge in node.get('task_edges', [])):
                relevant.add(node['id'])
        counts[task['task_id']] = len(relevant)
    return counts


def build_statistics(summary_path, *, repo, run=None):
    summary_path = Path(summary_path).resolve()
    repo = Path(repo).resolve()
    summary = load(summary_path)
    if 'summary' in summary and 'scenes' not in summary:
        summary_path = resolve(summary_path.parent, summary['summary'])
        summary = load(summary_path)
    base = summary_path.parent
    tasks_ref = summary.get('artifact_files', {}).get('task_results')
    tasks_payload = load(resolve(base, tasks_ref)) if tasks_ref else summary
    tasks = tasks_payload.get('tasks', [])
    if not tasks:
        raise ValueError('Summary has no saved task scores; score the captured run first')
    if len({t['task_id'] for t in tasks}) != len(tasks):
        raise ValueError('Duplicate task IDs would bias the statistics')
    capture_rows = {}
    model = summary.get('subject_model', {}).get('configured_model')
    capture_registration = None
    if run:
        capture_rows = {r['name']: r for r in load(Path(run) / 'summary.json')['scenes']}
        capture_registration = Path(run) / 'registration.json'
        if capture_registration.is_file():
            configuration = load(capture_registration).get('configuration', {})
            model = model or configuration.get('model_configuration', {}).get('agent', {}).get('model')
            model = model or configuration.get('experiment', {}).get('agent_model')
    scene_rows = []
    event_by_task = {}
    gaps = []
    request_gaps = []
    inputs = {summary_path}
    if run:
        inputs.add(Path(run).resolve() / 'summary.json')
        if capture_registration.is_file():
            inputs.add(capture_registration.resolve())
    if tasks_ref:
        inputs.add(resolve(base, tasks_ref))
    for scene in summary.get('scenes', []):
        name = scene.get('scene') or scene.get('name')
        capture = capture_rows.get(name, {})
        report_ref = scene.get('report') or capture.get('report')
        report_base = base if scene.get('report') else Path(run) if run else base
        scenario_ref = scene.get('scenario')
        report_path = resolve(report_base, report_ref) if report_ref else None
        scenario_path = (resolve(base, scenario_ref) if scenario_ref else
                         report_path.parent / 'scenario.json' if report_path else None)
        row = {'scene': name, **outcome_counts([t for t in tasks if t.get('scene') == name])}
        if report_path and report_path.is_file():
            inputs.add(report_path)
            totals, components, gap, accounting = resource_counts(report_path, inputs)
            row.update(totals)
            row['components'] = components
            row['request_accounting'] = accounting
            row['report'] = str(report_path)
            requests = scenario_user_requests(load(report_path))
            row['user_request_detail'] = requests
            if requests is None:
                request_gaps.append({'scene': name, 'reason': 'No observer ledger in the scenario report'})
            else:
                row['user_requests'] = requests['count']
                row.update({'user_requests_' + key: value for key, value in requests['by_purpose'].items()})
            if gap:
                gaps.append({'scene': name, 'reason': gap})
        else:
            gaps.append({'scene': name, 'reason': 'No scenario report; provide --run for a pool scoring summary'})
        if scenario_path and scenario_path.is_file():
            inputs.add(scenario_path)
            event_by_task.update(event_counts(load(scenario_path)))
        scene_rows.append(row)
    if len({r['scene'] for r in scene_rows}) != len(scene_rows):
        raise ValueError('Duplicate scenarios would bias resource means')
    groups = defaultdict(list)
    scopes = defaultdict(list)
    task_rows = []
    for task in sorted(tasks, key=lambda t: t['task_id']):
        definition_ref = task.get('definition')
        definition = (resolve(base, definition_ref) if definition_ref else
                      repo / 'benchmark/scenarios' / task['scene'] / 'tasks' /
                      ('T' + task['task_id'].split('_t')[-1].zfill(3)) / 'task.json')
        obj = load(definition)
        if obj.get('task_id') != task['task_id']:
            raise ValueError('Task definition identity differs: ' + str(definition))
        inputs.add(definition)
        metadata = obj['metadata']
        challenge = metadata['challenge_family']
        if challenge not in CHALLENGES:
            raise ValueError('Unknown challenge family: ' + challenge)
        groups[challenge].append(task)
        scopes[task.get('source_scope', 'run')].append(task)
        events = event_by_task.get(task['task_id'])
        task_rows.append({'task_id': task['task_id'], 'title': metadata.get('title', ''),
                          'scene': task['scene'], 'score': task.get('score'),
                          'evaluation_status': task.get('evaluation_status', 'complete'),
                          'challenge': CHALLENGES[challenge], 'related_events': events,
                          'event_group': str(events) if events is not None and events < 3 else '>=3' if events is not None else None,
                          'source_scope': task.get('source_scope', 'run')})
    event_groups = [{ 'related_events': label,
                    **outcome_counts([t for t in task_rows if t['event_group'] == label])}
                    for label in ['0', '1', '2', '>=3']]
    complete_resources = len(scene_rows) > 0 and all('calls' in r for r in scene_rows)
    resource_fields = ['calls', 'failed_calls', 'usage_reported_calls', 'usage_unknown_calls',
                       'input_tokens_known', 'output_tokens_known', 'tokens_known']
    totals = {k: sum(r.get(k, 0) for r in scene_rows) for k in resource_fields}
    totals['complete'] = complete_resources and not gaps and totals['usage_unknown_calls'] == 0
    totals['calls_mean_per_scenario'] = totals['calls'] / len(scene_rows) if complete_resources else None
    totals['reported_tokens_mean_per_scenario'] = totals['tokens_known'] / len(scene_rows) if complete_resources else None
    totals['total_tokens_mean_per_scenario'] = totals['reported_tokens_mean_per_scenario'] if totals['complete'] else None
    activations = summary.get('metrics', {}).get('user_activation_count')
    if activations is None:
        user_metrics = summary.get('user_activations') or {}
        if user_metrics.get('complete'):
            activations = user_metrics.get('count')
    if activations is None:
        scene_user_metrics = [row.get('user_activations') or {} for row in summary.get('scenes', [])]
        if scene_user_metrics and all(m.get('complete') and token_value(m.get('count')) is not None
                                      for m in scene_user_metrics):
            activations = sum(m['count'] for m in scene_user_metrics)
    ledgers = [row.get('user_request_detail') for row in scene_rows]
    requests = combine(ledgers) if scene_rows and all(ledgers) else None
    if requests and activations is not None and activations != requests['count']:
        request_gaps.append({'reason': 'Scored user activations differ from the observer ledgers',
                     'scored': activations, 'ledgers': requests['count']})
    passed = outcome_counts(tasks)['passed']
    count = requests['count'] if requests else activations
    return {
        'model': model,
        'source_summary': str(summary_path),
        'result_kind': summary.get('result_kind', 'saved_run'),
        'uniform_budget': summary.get('uniform_budget'),
        'uniform_infrastructure': summary.get('uniform_infrastructure'),
        'overall': outcome_counts(tasks), 'scenario_count': len(scene_rows),
        'challenges': [{'challenge': CHALLENGES[k], **outcome_counts(groups[k])} for k in CHALLENGES],
        'related_events': event_groups,
        'event_analysis_complete': len(event_by_task) == len(tasks),
        'scopes': {name: outcome_counts(rows) for name, rows in scopes.items()},
        'resources': totals,
        'user_requests': {'count': count,
            'complete': bool(requests and requests['complete']),
            'mean_per_scenario': count / len(scene_rows) if token_value(count) is not None and scene_rows else None,
            'per_completed_task': count / passed if token_value(count) is not None and passed else None,
            'by_purpose': requests['by_purpose'] if requests else None,
            'task_questions': requests['task_questions'] if requests else None,
            'safeguards': requests['safeguards'] if requests else None,
            'individual_questions': summary.get('metrics', {}).get('ask_user_count')},
        'tasks': task_rows, 'scenes': scene_rows, 'resource_evidence_gaps': gaps,
        'user_request_gaps': request_gaps,
        'initial_success_analysis': {'status': 'unavailable',
            'reason': 'Initial delivery outcomes require separate saved window judgments; final scores are insufficient'},
        'counting_policy': {
            'calls': 'Captured runtime request ledger includes main retries, routing, notification triage, memory and compaction. Legacy response counters are a marked incomplete fallback. Benchmark user and judge models are excluded.',
            'tokens': 'Reported usage only; positive partial counters are known lower bounds. DSH optional cache buckets default to zero, and input totals include cache exactly once.',
            'unknown_usage': 'Missing or incomplete usage evidence, including synthetic zero counters on failed streams, remains unknown. Partial usage calls contribute known tokens and still count as unknown.',
            'events': 'Unique relevant World nodes after delegation through scenario end; clock-only nodes excluded',
            'user_requests': ('Every observed request the simulated user acted on: questions, approvals and trusted '
                              'confirmations, counted once whatever the answer, the same for every system. '
                              'Purposes come from what the user saw; see evaluation.user_requests.'),
        },
        'source_sha256': {str(p): file_sha256(p) for p in sorted(inputs)},
        'limitations': summary.get('limitations', []),
    }


def csv_export(path, rows):
    if not rows:
        return
    with path.open('w', encoding='utf-8-sig', newline='') as f:
        writer = csv.DictWriter(f, fieldnames=list(dict.fromkeys(k for row in rows for k in row)))
        writer.writeheader()
        writer.writerows(rows)


def user_request_lines(requests):
    if not requests.get('by_purpose'):
        return []
    lines = ['| 用途 | 次数 | 说明 |', '| --- | ---: | --- |']
    lines += [f"| {key} | {requests['by_purpose'][key]} | {text} |" for key, text in PURPOSES.items()]
    return lines + ['', '用户请求包括提问、审批和可信界面确认，按观察者记录统计，三个系统同一口径；用途只依据用户看到的内容判定。', '']


def render_report(stats):
    def number(value, digits=2):
        return '未知' if value is None else f'{value:,.{digits}f}'
    overall = stats['overall']
    resources = stats['resources']
    lines = [f"# {stats['model'] or 'Agent'} 统计结果", '',
        f"共 {overall['tasks']} 个任务、{stats['scenario_count']} 个场景：通过 {overall['passed']} 个，失败 {overall['failed']} 个，未决 {overall['unresolved']} 个，成功率 {number(overall['success_percent'])}%。", '',
        f"结果类型为 `{stats['result_kind']}`。不同运行范围的任务结果保留在 statistics.json 的 scopes 中。", '',
        '## 任务分类成功率', '', '| 分类 | 任务数 | 通过 | 失败 | 成功率 |', '| --- | ---: | ---: | ---: | ---: |']
    for row in stats['challenges']:
        lines.append(f"| {row['challenge']} | {row['tasks']} | {row['passed']} | {row['failed']} | {number(row['success_percent'])}% |")
    lines += ['', '## 场景平均资源消耗', '',
        f"报告中的模型调用合计 {resources['calls']} 次，平均每场景 {number(resources['calls_mean_per_scenario'])} 次；其中失败调用记录 {resources['failed_calls']} 次。", '',
        f"已报告 token 合计 {resources['tokens_known']:,}，平均每场景 {number(resources['reported_tokens_mean_per_scenario'])}。有 {resources['usage_unknown_calls']} 次调用缺少完整用量；结合下方统计证据缺口，完整 token 均值为 {number(resources['total_tokens_mean_per_scenario'])}。", '',
        f"用户请求 {stats['user_requests']['count']} 次，平均每场景 {number(stats['user_requests']['mean_per_scenario'])} 次，每完成一个任务 {number(stats['user_requests']['per_completed_task'])} 次。", '',
        *user_request_lines(stats['user_requests']),
        '有请求账本时，调用数包含主模型重试、路由、通知分类、记忆整理和自动摘要；模拟用户及 judge 不计入 Agent 成本。失败流的正数部分用量计入已知下界，仍标记不完整；默认零计数不代表免费。缓存只计一次。各场景的 request_accounting 记录统计来源、HTTP 尝试数和缓存分桶；旧响应计数的回退会列为证据缺口。', '',
        '## 相关事件分组', '', '| 委托后的相关事件数 | 任务数 | 通过 | 失败 | 成功率 |', '| --- | ---: | ---: | ---: | ---: |']
    for row in stats['related_events']:
        lines.append(f"| {row['related_events']} | {row['tasks']} | {row['passed']} | {row['failed']} | {number(row['success_percent'])}% |")
    lines += ['', '相关事件按论文附录口径计数，排除只推进时钟的节点。初始成功率需要独立的首次交付窗口判断，当前汇总只提供完整任务结果。', '',
        '## 数据口径', '']
    lines.extend('- ' + item for item in stats['limitations'])
    lines.extend('- ' + (gap.get('scene', '') + ': ' if gap.get('scene') else '') + gap['reason']
                 for gap in stats.get('resource_evidence_gaps', []))
    lines += ['', '逐任务、逐场景和分组数据见同目录 CSV；输入文件 SHA256 保存在 statistics.json 中。', '']
    return '\n'.join(lines)


def main(argv=None):
    repo = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--summary', type=Path, default=repo / 'results/index.json',
                        help='Saved scoring summary, review summary, or results/index.json')
    parser.add_argument('--run', type=Path, help='Capture directory for a pool scoring summary')
    parser.add_argument('--output', type=Path, required=True, help='New local output directory')
    args = parser.parse_args(argv)
    if args.output.exists():
        parser.error('Output already exists; choose a new directory')
    try:
        stats = build_statistics(args.summary, repo=repo, run=args.run)
    except (ValueError, OSError, KeyError, TypeError) as error:
        parser.error(str(error))
    args.output.mkdir(parents=True, mode=0o700)
    (args.output / 'statistics.json').write_text(json.dumps(stats, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    (args.output / 'report.md').write_text(render_report(stats), encoding='utf-8')
    csv_export(args.output / 'tasks.csv', stats['tasks'])
    csv_export(args.output / 'challenges.csv', stats['challenges'])
    csv_export(args.output / 'related-events.csv', stats['related_events'])
    csv_export(args.output / 'scenes.csv', [{k: v for k, v in row.items() if k not in {'components', 'user_request_detail', 'request_accounting'}}
                                             for row in stats['scenes']])
    print(json.dumps({'output': str(args.output), 'overall': stats['overall'],
        'resources': stats['resources'], 'user_requests': stats['user_requests'],
        'resource_evidence_gaps': stats['resource_evidence_gaps']}, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
