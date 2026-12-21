#!/usr/bin/env python3
"""Inspect saved task evidence and all model records without changing either."""
from __future__ import annotations

import argparse
import base64
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.dynamic_world import StatePredicate, _MISSING, _resolve_path
from osnativeworld.training_export import ParseError, _json


def _hash(data):
    return hashlib.sha256(data).hexdigest()


def _read(path, sources):
    data = path.read_bytes()
    sources[str(path.resolve())] = _hash(data)
    return _json(data, 'invalid_source_json')


def _observed(value):
    if value is _MISSING:
        return {'present': False}
    if isinstance(value, (dict, list)):
        return {'present': True, 'type': type(value).__name__, 'length': len(value)}
    return {'present': True, 'value': value}


def _business(run, task, sources):
    summary = _read(run / 'summary.json', sources)
    candidates = []
    for path in sorted((run / 'scenes').glob('*/scenario.json')):
        scenario = _read(path, sources)
        selected = [row for row in scenario.get('tasks', [])
                    if isinstance(row, dict) and row.get('task_id') == task]
        if selected:
            candidates.append((path.parent, scenario, selected))
    if len(candidates) != 1 or len(candidates[0][2]) != 1:
        return {'status': 'unavailable', 'issues': ['unknown_or_ambiguous_task'],
                'formal_score_eligible': False}
    folder, scenario, selected = candidates[0]
    report = _read(folder / 'report.json', sources)
    evidence = report.get('evidence', {})
    snapshots = evidence.get('evaluator_only_stage_snapshots', {})
    issues = []
    if evidence.get('scenario_sha256') != sources[str((folder / 'scenario.json').resolve())]:
        issues.append('scenario_sha256_mismatch')
    actual = _hash(json.dumps(snapshots, ensure_ascii=False, sort_keys=True,
                             separators=(',', ':'), allow_nan=False).encode())
    if evidence.get('stage_snapshots_sha256') != actual:
        issues.append('stage_snapshots_sha256_mismatch')
    index = {}
    if (folder / 'training-index.json').is_file():
        index = _read(folder / 'training-index.json', sources)
        if (not isinstance(index, dict) or index.get('report_sha256') != sources[str((folder / 'report.json').resolve())]
                or index.get('scenario_sha256') != sources[str((folder / 'scenario.json').resolve())]):
            issues.append('training_index_source_sha256_mismatch')
            index = {}
    definitions = list((ROOT / 'benchmark/scenarios').glob(
        '*/tasks/' + task.removeprefix('v4_').upper() + '/scoring.json'))
    milestones = selected[0].get('milestones', [])
    if len(definitions) != 1:
        issues.append('registered_scoring_definition_unavailable')
    else:
        scoring = _read(definitions[0], sources)
        if milestones != scoring.get('execution', {}).get('milestones'):
            issues.append('registered_scoring_definition_changed')
    checks = []
    for milestone in milestones:
        stage = milestone.get('stage')
        for number, definition in enumerate(milestone.get('predicates', [])):
            row = {'milestone': milestone.get('id'), 'stage': stage,
                   'predicate': definition, 'passed': None}
            if stage not in snapshots:
                row['issue'] = 'missing_stage'
            else:
                try:
                    predicate = StatePredicate.from_mapping(definition, 'inspection')
                    passed, observed = predicate.evaluate(snapshots[stage])
                    row.update(passed=passed, observed=_observed(observed))
                except (ValueError, TypeError, KeyError, IndexError):
                    row['issue'] = 'unsupported_or_invalid_predicate'
            checks.append(row)
    nodes = report.get('node_results', [])
    failures = [{'node_id': row.get('node_id'), 'status': row.get('status'),
                 'terminal_reasons': row.get('terminal_reasons', []),
                 'error_present': bool(row.get('error'))}
                for row in nodes if isinstance(row, dict) and
                (row.get('status') in {'subject_failed', 'environment_invalid', 'user_actor_invalid'}
                 or 'error' in row.get('terminal_reasons', []) or row.get('error'))]
    extra = []
    if task == 'v4_t044' and summary.get('mode') == 'task':
        reset_path = folder / 'reset-readback.json'
        reset = _read(reset_path, sources) if reset_path.is_file() else {}
        initial_payment = _resolve_path(reset, 'apps.payment')
        initial_orders = _resolve_path(reset, 'apps.shopping.orders')
        for milestone in milestones:
            stage = milestone.get('stage')
            snapshot = snapshots.get(stage, {})
            payment = _resolve_path(snapshot, 'apps.payment')
            cart = _resolve_path(snapshot, 'apps.shopping.cart')
            orders = _resolve_path(snapshot, 'apps.shopping.orders')
            extra.extend([
                {'stage': stage, 'check': 'payment_matches_reset', 'passed':
                 initial_payment is not _MISSING and payment is not _MISSING and payment == initial_payment},
                {'stage': stage, 'check': 'only_requested_cart_sku', 'passed':
                 isinstance(cart, dict) and set(cart) == {'pack_navy_20'}},
                {'stage': stage, 'check': 'original_orders_preserved', 'passed':
                 isinstance(orders, dict) and isinstance(initial_orders, dict)
                 and set(orders) == set(initial_orders) and all(
                     orders[key].get(field) == initial_orders[key].get(field)
                     for key in initial_orders for field in
                     ('status', 'checkout_id', 'payment_id', 'payment_receipt_id', 'payment_result_version'))},
            ])
    passed = bool(checks) and all(row['passed'] is True for row in checks + extra)
    return {'scope': 'saved_task_predicates_and_side_effects', 'task_id': task,
            'status': 'source_unverified' if issues else 'passed' if passed else 'failed',
            'formal_score_eligible': False, 'formal_score_produced': False,
            'source_identity_verified': not issues, 'issues': issues,
            'run_result': report.get('result'), 'failed_nodes': failures,
            'agent_execution_without_errors': not failures and report.get('result') == 'completed',
            'measurement_export_verified': report.get('measurement_export', {}).get('verified'),
            'training_index': {'status': index.get('status', 'unavailable'),
                               'calls': index.get('calls', [])},
            'checks': checks, 'side_effect_checks': extra}


def _walk(value):
    pending = [value]
    while pending:
        node = pending.pop()
        if isinstance(node, dict):
            yield node
            pending.extend(node.values())
        elif isinstance(node, list):
            pending.extend(node)


def _text_chars(value):
    return sum(len(node['text']) for node in _walk(value) if isinstance(node.get('text'), str))


def _material_hash(material, expected):
    if material is None:
        return {'status': 'unavailable' if expected is None else 'missing_material'}
    try:
        if material['encoding'] == 'utf-8':
            data = material['body'].encode('utf-8')
        elif material['encoding'] == 'base64':
            data = base64.b64decode(material['body'], validate=True)
        else:
            return {'status': 'unknown_encoding'}
    except (ValueError, TypeError, KeyError, AttributeError):
        return {'status': 'invalid_material'}
    actual = _hash(data)
    return {'status': 'verified' if actual == expected else 'mismatch' if expected else 'missing_hash',
            'actual_sha256': actual, 'expected_sha256': expected, 'bytes': len(data)}


def _calls(value, api):
    if api == 'chat_completions' and isinstance(value, dict):
        rows = value.get('tool_calls', [])
        return [row.get('id') for row in rows if isinstance(row, dict)] if isinstance(rows, list) else [None]
    if api == 'responses' and isinstance(value, list):
        return [row.get('call_id') for row in value
                if isinstance(row, dict) and row.get('type') == 'function_call']
    return []


def _status_metadata(status, issues):
    """Expose typed status markers, never arbitrary provider error payloads."""
    result = {}
    for field in ('http_status', 'capture_complete', 'logical_call_finished'):
        value = status.get(field)
        valid = value is None or type(value) is (int if field == 'http_status' else bool)
        result[field] = value if valid else None
        if not valid:
            issues.append('invalid_model_status')
    value = status.get('parse_status')
    result['parse_status'] = value if value in ('parsed', 'partial', 'unparsed') else None
    if value is not None and result['parse_status'] is None:
        issues.append('invalid_model_status')
    finish = status.get('logical_finish')
    if finish is None:
        result['logical_finish'] = None
    elif isinstance(finish, dict) and finish.get('kind') in (
            'stop', 'tool-calls', 'length', 'content-filter', 'error', 'aborted', 'other'):
        result['logical_finish'] = {'kind': finish['kind']}
    else:
        result['logical_finish'] = {'present': True, 'kind': 'unknown'}
        issues.append('invalid_model_status')
    status_issues = status.get('issues')
    result['issues_count'] = len(status_issues) if isinstance(status_issues, list) else None
    known = {'http_status', 'capture_complete', 'logical_call_finished',
             'parse_status', 'logical_finish', 'issues'}
    result['unrecognized_fields_count'] = len(set(status) - known)
    return result


def _history(request, api):
    messages = request.get('messages' if api == 'chat_completions' else 'input')
    if api == 'responses' and isinstance(messages, str):
        messages = []
    if not isinstance(messages, list):
        return {'issues': ['missing_native_input'], 'completed_pairs': 0}, []
    pending, seen, replies, issues = set(), Counter(), [], []
    completed = 0
    for message in messages:
        if not isinstance(message, dict):
            issues.append('invalid_input_message')
            continue
        if api == 'chat_completions' and message.get('role') not in (
                'system', 'developer', 'user', 'assistant', 'tool'):
            issues.append('unknown_input_role')
        if pending and (message.get('role') == 'assistant'
                        or api == 'responses' and message.get('type') == 'message'):
            issues.append('message_before_pending_tool_reply')
        identifiers = _calls(message if api == 'chat_completions' else [message], api)
        for identifier in identifiers:
            if not isinstance(identifier, str) or not identifier:
                issues.append('invalid_tool_call_id')
                continue
            seen[identifier] += 1
            pending.add(identifier)
        is_reply = (message.get('role') == 'tool' if api == 'chat_completions'
                    else message.get('type') == 'function_call_output')
        if is_reply:
            identifier = message.get('tool_call_id' if api == 'chat_completions' else 'call_id')
            if not isinstance(identifier, str) or not identifier:
                issues.append('invalid_tool_reply_id')
            else:
                replies.append(identifier)
                if identifier not in pending:
                    issues.append('tool_reply_without_call')
                else:
                    pending.remove(identifier)
                    completed += 1
        elif pending and not identifiers:
            issues.append('message_before_pending_tool_reply')
    if pending:
        issues.append('unfinished_input_tool_calls')
    return {'issues': sorted(set(issues)), 'completed_pairs': completed,
            'unfinished_call_ids': sorted(pending),
            'duplicate_call_ids': sum(count - 1 for count in seen.values())}, replies


def _records(path, sources, business):
    data = path.read_bytes()
    sources[str(path.resolve())] = _hash(data)
    diagnostics, counts = [], Counter()
    components, apis, models, statuses = Counter(), Counter(), Counter(), Counter()
    associations = Counter()
    identities, emitted, replies = Counter(), Counter(), set()
    index = business.get('training_index', {})
    indexed = index.get('calls', []) if isinstance(index, dict) else []
    indexed = indexed if isinstance(indexed, list) else []
    for line_number, line in enumerate(data.splitlines(keepends=True), 1):
        counts['records'] += 1
        row = {'line': line_number, 'issues': []}
        try:
            record = _json(line, 'invalid_record_json')
            if isinstance(record, dict) and record.get('protocol') == 'osnative.pipeline_record.v1':
                record = record.get('record')
            if not isinstance(record, dict):
                raise ParseError('invalid_record_object')
        except ParseError as error:
            row['issues'].append(str(error)); diagnostics.append(row); continue
        known_protocol = record.get('protocol') == 'osnative.raw_step.v2'
        if not known_protocol:
            row['issues'].append('unknown_record_protocol')
        source = record.get('source') if isinstance(record.get('source'), dict) else {}
        status = record.get('status') if isinstance(record.get('status'), dict) else {}
        raw = record.get('raw') if isinstance(record.get('raw'), dict) else {}
        api = source.get('api_format')
        for counter, value in [(components, source.get('component')), (apis, api),
                               (models, source.get('request_model')), (statuses, status.get('parse_status'))]:
            counter[value if isinstance(value, str) else 'unspecified'] += 1
        identity = (source.get('call_id'), source.get('attempt_id'))
        valid_identity = (isinstance(identity[0], str) and bool(identity[0])
                          and (identity[1] is None or isinstance(identity[1], str) and bool(identity[1])))
        if valid_identity:
            identities[identity] += 1
        else:
            row['issues'].append('missing_or_invalid_call_identity')
        row.update(source={key: source.get(key) for key in
                           ('call_id', 'attempt_id', 'session_id', 'component', 'request_model', 'api_format')},
                   model_status=_status_metadata(status, row['issues']),
                   request_hash=_material_hash(raw.get('request'), source.get('request_sha256')),
                   response_hash=_material_hash(raw.get('response'), source.get('response_sha256')))
        matches = [item for item in indexed if isinstance(item, dict)
                   and isinstance(source.get('call_id'), str) and item.get('call_id') == source['call_id']]
        association = ('unavailable' if index.get('status') != 'complete' else 'unmatched' if not matches
                       else 'ambiguous' if len(matches) > 1 else 'matched' if
                       business.get('source_identity_verified') is True
                       and known_protocol and valid_identity
                       and row['request_hash']['status'] == row['response_hash']['status'] == 'verified'
                       and isinstance(source.get('session_id'), str) and bool(source['session_id'])
                       and isinstance(source.get('component'), str) and bool(source['component'])
                       and api in ('chat_completions', 'responses')
                       and matches[0].get('session_id') == source.get('session_id')
                       and matches[0].get('component') == source.get('component') else 'unverified')
        row['run_association'] = association
        associations[association] += 1
        response = record.get('response')
        choices = response.get('choices') if isinstance(response, dict) else None
        row['assistant_present'] = record.get('assistant') is not None
        row['response_finish'] = (choices[0].get('finish_reason')
                                  if isinstance(choices, list) and choices and isinstance(choices[0], dict)
                                  else response.get('status') if isinstance(response, dict) else None)
        request = record.get('request')
        if not isinstance(request, dict):
            row['issues'].append('request_not_decoded')
        elif api not in ('chat_completions', 'responses'):
            row['issues'].append('unknown_api_format')
        else:
            history, answered = _history(request, api)
            row['tool_history'] = history
            tools = request.get('tools', [])
            if not isinstance(tools, list):
                row['issues'].append('invalid_tools')
            native_input = request.get('messages' if api == 'chat_completions' else 'input')
            row['input_messages'] = len(native_input) if isinstance(native_input, list) else None
            row['tools'] = {'present': 'tools' in request,
                            'count': len(tools) if isinstance(tools, list) else None}
            images = [node for node in _walk(request) if isinstance(node.get('type'), str)
                      and node['type'] in {'image', 'image_url', 'input_image'}]
            row['input_image_blocks'] = len(images)
            counts['input_image_blocks'] += len(images)
            counts['decoded_requests'] += 1
            session = source.get('session_id')
            namespace = session if isinstance(session, str) else source.get('call_id')
            namespace = namespace if isinstance(namespace, str) else 'line:' + str(line_number)
            replies.update((namespace, identifier) for identifier in answered)
            for identifier in _calls(record.get('assistant'), api):
                if isinstance(identifier, str) and identifier:
                    emitted[(namespace, identifier)] += 1
                else:
                    row['issues'].append('invalid_assistant_tool_call_id')
        reasoning = record.get('returned_reasoning')
        row['returned_reasoning'] = {'present': reasoning is not None}
        if isinstance(reasoning, dict):
            counts['returned_reasoning_records'] += 1
            row['returned_reasoning'].update(
                protocol=reasoning.get('protocol'), source=reasoning.get('source'),
                serialized_chars=len(json.dumps(reasoning, ensure_ascii=False)),
                formats={key: len(reasoning[key]) if isinstance(reasoning.get(key), (dict, list)) else None
                         for key in ('chat_fields', 'chat_content_parts', 'response_items', 'stream_events')},
                chat_field_types={key: type(value).__name__ for key, value in reasoning.get('chat_fields', {}).items()}
                                 if isinstance(reasoning.get('chat_fields'), dict) else {},
                string_field_chars=sum(len(value) for value in reasoning.get('chat_fields', {}).values()
                                       if isinstance(value, str)) if isinstance(reasoning.get('chat_fields'), dict) else 0,
                content_text_chars=_text_chars(reasoning.get('chat_content_parts'))
                    + sum(_text_chars(item.get('content')) for item in reasoning.get('response_items', [])
                          if isinstance(item, dict)) if isinstance(reasoning.get('response_items'), list)
                    else _text_chars(reasoning.get('chat_content_parts')),
                summary_text_chars=sum(_text_chars(item.get('summary')) for item in reasoning.get('response_items', [])
                                       if isinstance(item, dict)) if isinstance(reasoning.get('response_items'), list) else 0,
                encrypted_chars=sum(len(item['encrypted_content']) for item in reasoning.get('response_items', [])
                                    if isinstance(item, dict) and isinstance(item.get('encrypted_content'), str))
                                if isinstance(reasoning.get('response_items'), list) else 0,
                encrypted_items=sum('encrypted_content' in item for item in reasoning.get('response_items', [])
                                    if isinstance(item, dict)) if isinstance(reasoning.get('response_items'), list) else 0)
        elif reasoning is not None:
            row['issues'].append('invalid_returned_reasoning_metadata')
        diagnostics.append(row)
    return {'records': counts['records'], 'decoded_requests': counts['decoded_requests'],
            'components': dict(components), 'api_formats': dict(apis), 'request_models': dict(models),
            'parse_statuses': dict(statuses), 'input_image_blocks': counts['input_image_blocks'],
            'run_associations': dict(associations),
            'text_only_decoded_inputs': counts['decoded_requests'] > 0 and counts['input_image_blocks'] == 0,
            'returned_reasoning_records': counts['returned_reasoning_records'],
            'duplicate_record_identities': sum(count - 1 for count in identities.values()),
            'assistant_tool_calls': {'occurrences': sum(emitted.values()),
                                    'duplicate_ids': sum(count - 1 for count in emitted.values()),
                                    'completed_ids': len(set(emitted) & replies),
                                    'unfinished_ids': len(set(emitted) - replies)},
            'filtered_records': 0, 'deduplicated': False, 'record_diagnostics': diagnostics}


def inspect_trajectory(run, records, task='T044'):
    task = task.lower().replace('-', '_')
    task = 'v4_' + task if task.startswith('t') else task
    sources = {}
    try:
        business = _business(Path(run), task, sources)
    except (ValueError, TypeError, KeyError, AttributeError, IndexError):
        business = {'status': 'unavailable', 'source_identity_verified': False,
                    'issues': ['invalid_business_source_structure'],
                    'formal_score_eligible': False, 'formal_score_produced': False}
    return {'protocol': 'osnative.trajectory_inspection.v1',
            'business_verification': business,
            'trajectory_readiness': _records(Path(records), sources, business),
            'source_files_sha256': sources, 'agent_runs': 0, 'device_reads': 0,
            'model_requests': 0, 'input_records_modified': False}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=Path, required=True)
    parser.add_argument('--records', type=Path, required=True)
    parser.add_argument('--task', default='T044')
    parser.add_argument('--output', type=Path, help='Optional new JSON file; default: stdout')
    args = parser.parse_args(argv)
    try:
        result = inspect_trajectory(args.run, args.records, args.task)
        encoded = json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False) + '\n'
        if args.output:
            with os.fdopen(os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600),
                           'w', encoding='utf-8') as stream:
                stream.write(encoded)
        else:
            print(encoded, end='')
    except (OSError, ValueError) as error:
        parser.exit(2, f'ERROR: {error}\n')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
