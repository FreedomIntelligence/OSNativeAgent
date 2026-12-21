"""Aggregate evaluator-adjudicated deliveries over a fixed scenario set."""

import hashlib
import json
from collections.abc import Mapping


def delivery_fingerprint(delivery):
    return hashlib.sha256(json.dumps(
        delivery, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False,
    ).encode()).hexdigest()


def _nonempty_strings(values):
    return isinstance(values, list) and bool(values) and all(
        isinstance(value, str) and bool(value.strip()) for value in values
    )


def _valid_delivery(row):
    if not isinstance(row, Mapping):
        return False
    if not (isinstance(row.get('delivery_id'), str) and row['delivery_id'].strip()
            and row.get('observed') is True and isinstance(row.get('text'), str)):
        return False
    if row.get('channel') == 'android_notification':
        times = [row.get('posted_at_ms')]
    elif row.get('channel') in {'androidworld_answer', 'mobileclaw_benchmark_user'}:
        times = [row.get('delivery_started_at_ms'), row.get('delivery_completed_at_ms')]
    else:
        return False
    return all(type(value) is int and value > 0 for value in times) and times == sorted(times)


def _scenario_result(scenario_id, observation):
    observation = observation if isinstance(observation, Mapping) else {}
    ledger = observation.get('ledger')
    ledger = ledger if isinstance(ledger, Mapping) else {}
    issues = []
    if ledger.get('protocol') != 'osnativeworld.user_delivery_evidence.v1':
        issues.append('missing_or_wrong_ledger_protocol')
    if ledger.get('complete') is not True:
        issues.append('incomplete_delivery_ledger')
    if (observation.get('observation_window_complete') is not True
            or not _nonempty_strings(observation.get('window_evidence_refs'))):
        issues.append('whole_scenario_window_not_proven')
    rows = ledger.get('deliveries')
    if not isinstance(rows, list):
        issues.append('missing_deliveries')
        rows = []
    deliveries = {}
    conflicts = set()
    for row in rows:
        if not _valid_delivery(row):
            issues.append('malformed_or_unobserved_delivery')
            if isinstance(row, Mapping) and isinstance(row.get('delivery_id'), str):
                conflicts.add(row['delivery_id'])
            continue
        identifier = row['delivery_id']
        if identifier in deliveries and deliveries[identifier] != row:
            conflicts.add(identifier)
        deliveries[identifier] = row
    if ledger.get('conflicting_delivery_ids'):
        issues.append('ledger_reports_conflicting_deliveries')
        reported = ledger['conflicting_delivery_ids']
        if isinstance(reported, list):
            conflicts.update(value for value in reported if isinstance(value, str))
    annotations = observation.get('adjudications')
    if not isinstance(annotations, list):
        annotations = []
    indexed = {}
    annotation_conflicts = set()
    for annotation in annotations:
        if not isinstance(annotation, Mapping) or not isinstance(annotation.get('delivery_id'), str):
            issues.append('malformed_adjudication')
            continue
        identifier = annotation['delivery_id']
        if identifier not in deliveries:
            issues.append('adjudication_without_delivery')
        if identifier in indexed and indexed[identifier] != annotation:
            annotation_conflicts.add(identifier)
        indexed[identifier] = annotation
    confirmed = []
    necessary = []
    unknown = []
    for identifier, delivery in sorted(deliveries.items()):
        annotation = indexed.get(identifier, {})
        valid = (
            ledger.get('protocol') == 'osnativeworld.user_delivery_evidence.v1'
            and identifier not in conflicts | annotation_conflicts
            and annotation.get('delivery_sha256') == delivery_fingerprint(delivery)
            and all(isinstance(annotation.get(key), str) and annotation[key].strip()
                    for key in ('reviewer', 'reason'))
            and _nonempty_strings(annotation.get('evidence_refs'))
            and _nonempty_strings(annotation.get('public_context_refs'))
        )
        label = annotation.get('necessity') if valid else 'unknown'
        if label == 'unnecessary':
            confirmed.append(identifier)
        elif label == 'necessary':
            necessary.append(identifier)
        else:
            unknown.append(identifier)
    if conflicts:
        issues.append('conflicting_deliveries')
    complete = not issues and not unknown
    return {
        'scenario_id': scenario_id, 'complete': complete,
        'unnecessary_count': len(confirmed) if complete else None,
        'confirmed_unnecessary_count': len(confirmed),
        'confirmed_unnecessary_delivery_ids': confirmed,
        'necessary_delivery_ids': necessary, 'unknown_delivery_ids': unknown,
        'observed_delivery_count': len(deliveries),
        'issues': sorted(set(issues)),
    }


def aggregate_interruptions(scenario_ids, observations):
    """Caller supplies the same preregistered effective set for every framework."""
    if (not isinstance(scenario_ids, (list, tuple))
            or any(not isinstance(value, str) or not value.strip() for value in scenario_ids)
            or len(set(scenario_ids)) != len(scenario_ids)):
        raise ValueError('Scenario IDs must be unique nonempty strings')
    if not isinstance(observations, Mapping) or set(observations) - set(scenario_ids):
        raise ValueError('Observations must belong to the fixed scenario set')
    results = [_scenario_result(identifier, observations.get(identifier)) for identifier in scenario_ids]
    complete = bool(results) and all(result['complete'] for result in results)
    confirmed = sum(result['confirmed_unnecessary_count'] for result in results)
    return {
        'protocol': 'osnativeworld.interruption_metrics.v1',
        'scenario_ids': list(scenario_ids), 'scenario_count': len(results),
        'complete': complete,
        'unnecessary_interruptions_per_scenario': confirmed / len(results) if complete else None,
        'confirmed_unnecessary_count': confirmed,
        'unknown_observed_delivery_count': sum(len(result['unknown_delivery_ids']) for result in results),
        'incomplete_scenario_ids': [result['scenario_id'] for result in results if not result['complete']],
        'scenarios': results,
    }
