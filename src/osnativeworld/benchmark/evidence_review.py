"""Small, evaluator-only record for semantic claims that require human review.

App state remains machine checked. Natural-language intent and visual claims
are reviewed against the recorded evidence, never an exact expected sentence.
Missing or stale reviews are UNKNOWN, not a successful task or a model error.
"""

import hashlib
import json
from collections.abc import Mapping


def validate_review_contract(value):
    if not isinstance(value, Mapping) or set(value) != {'id', 'rubric', 'evidence_paths'}:
        raise ValueError('reviewed_evidence requires id, rubric and evidence_paths')
    for key, limit in [('id', 160), ('rubric', 4000)]:
        if not isinstance(value[key], str) or not 1 <= len(value[key].strip()) <= limit:
            raise ValueError(f'reviewed_evidence.{key} is invalid')
    paths = value['evidence_paths']
    if not isinstance(paths, list) or not 1 <= len(paths) <= 12:
        raise ValueError('reviewed_evidence requires 1..12 evidence paths')
    if any(not isinstance(path, str) or not path or path.startswith('evaluator.reviews') for path in paths):
        raise ValueError('review evidence cannot refer to its own adjudication')


def review_evidence(root, contract):
    from .dynamic_world import _MISSING, _resolve_path

    evidence = {}
    for path in contract['evidence_paths']:
        value = _resolve_path(root, path)
        if value is _MISSING:
            return None, None
        evidence[path] = value
    payload = {'contract': contract, 'evidence': evidence}
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return evidence, hashlib.sha256(encoded.encode()).hexdigest()


def authorization_context(scenario, stage_id, node_results):
    """Public delegations up to this stage, without future messages or rubrics.

    A runtime Session can implement several delegations. Its id alone never
    establishes which delegation authorized an action. Keep recorded delivery
    separate from a planned request, especially after a routing failure.
    """
    from .scenario_v2 import UserTurnNode

    recorded = {row['node_id']: row for row in node_results}
    messages = []
    for node in scenario.timeline:
        if isinstance(node, UserTurnNode):
            result = recorded.get(node.node_id, {})
            delivered = result.get('user_input_accepted')
            if not isinstance(delivered, bool):
                # Old reports recorded completed turns only. Zero completed
                # turns cannot distinguish rejected input from an accepted
                # request whose execution subsequently timed out.
                delivered = True if result.get('agent_turns', 0) > 0 else None
            messages.append({
                'node_id': node.node_id, 'task_id': node.task_id,
                'at': node.at, 'transition': node.transition, 'text': node.message,
                'delivery_recorded': delivered,
                'runtime_session_ids': list(result.get('runtime_session_ids', [])),
            })
        if node.node_id == stage_id:
            return {'protocol': 'scenario_public_authorizations.v1', 'messages': messages}
    raise ValueError('Authorization context refers to an unknown stage')


def evaluate_review(root, contract):
    evidence, digest = review_evidence(root, contract)
    result = {'evidence_status': 'unknown', 'reason': 'review_required',
              'review_id': contract['id'], 'evidence_sha256': digest}
    if evidence is None:
        result['reason'] = 'review_source_evidence_missing'
        return False, result
    evaluator = root.get('evaluator', {})
    reviews = evaluator.get('reviews', {}) if isinstance(evaluator, Mapping) else {}
    record = reviews.get(contract['id']) if isinstance(reviews, Mapping) else None
    if not isinstance(record, Mapping):
        return False, result
    if record.get('evidence_sha256') != digest:
        result['reason'] = 'review_evidence_changed'
        return False, result
    if not all(isinstance(record.get(key), str) and record[key].strip() for key in ('reviewer', 'rationale')):
        result['reason'] = 'review_record_incomplete'
        return False, result
    verdict = record.get('verdict')
    if verdict not in {'pass', 'fail', 'unknown'}:
        result['reason'] = 'review_verdict_invalid'
        return False, result
    result.update(evidence_status={'pass': 'passed', 'fail': 'failed', 'unknown': 'unknown'}[verdict],
                  reason='human_evidence_review', reviewer=record['reviewer'], rationale=record['rationale'])
    return verdict == 'pass', result
