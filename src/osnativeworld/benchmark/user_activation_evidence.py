"""Convert the shared user emulator's saved receipts; no Agent log parsing."""
from osnativeworld.evaluation.user_activations import PROTOCOL
from osnativeworld.evaluation.user_requests import purpose


def activation_evidence(report, facts):
    ledger = facts.evaluator.get('user_interactions') or {}
    actor = report.get('user_actor') or {}
    records = ledger.get('interactions')
    activations = []
    for index, record in enumerate(records if isinstance(records, list) else []):
        action = record.get('action', {})
        kind = action.get('kind')
        identifier = action.get('action_id')
        activations.append({
            'activation_id': identifier,
            'origin': 'agent_request',
            # The shared service appends this receipt only after invoking the
            # actor. It is independent of its reply or approval disposition.
            'activated': True,
            'kind': 'confirmation' if kind in {'confirmation', 'trusted_confirmation'} else kind,
            'channel': record.get('channel'),
            'purpose': purpose(record),
            'question_count': len(action['questions']) if isinstance(action.get('questions'), list) else None,
            'observed_at_ms': record.get('observed_at_ms'),
            'source_refs': [facts.source('evaluator.user_interactions.interactions') + '.' + str(index)],
        })
    # The old service records completed interactions. A service failure or a
    # counter mismatch may hide an activation started before failure: retain
    # known records, but do not claim a complete total or a zero count.
    identities = {r['activation_id'] for r in activations if isinstance(r['activation_id'], str) and r['activation_id']}
    counter = actor.get('decision_count')
    surfaces = actor.get('decision_surfaces')
    counters_valid = (type(counter) is int and counter >= 0 and isinstance(surfaces, dict)
                      and all(type(n) is int and n >= 0 for n in surfaces.values())
                      and sum(surfaces.values()) == counter)
    return {'protocol': PROTOCOL, 'activations': activations,
            'coverage': {'ledger_complete': isinstance(records, list) and ledger.get('complete') is True,
                         'actor_enabled': actor.get('enabled') is True,
                         'actor_valid': report.get('user_actor_valid') is True and not report.get('user_actor_error'),
                         'counter_reconciled': counters_valid and counter == len(identities)},
            'source_counter': {'decision_count': counter, 'decision_surfaces': surfaces,
                               'source_refs': ['report#/user_actor/decision_count', 'report#/user_actor/decision_surfaces']}}
