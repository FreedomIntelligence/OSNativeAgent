"""Count logical user-emulator activations from observer-owned records."""
from __future__ import annotations

import copy
from collections import Counter

PROTOCOL = 'osnativeworld.user_activation_evidence.v1'
COVERAGE_FIELDS = ('ledger_complete', 'actor_enabled', 'actor_valid', 'counter_reconciled')


def count_user_activations(bundle):
    if bundle.get('protocol') != PROTOCOL:
        raise ValueError('Unsupported user activation evidence protocol')
    events, gaps, excluded = {}, [], 0
    for row in bundle['activations']:
        if row.get('origin') in {'scenario', 'background'} or row.get('activated') is False:
            excluded += 1
            continue
        identifier = row.get('activation_id')
        refs = row.get('source_refs')
        if (not isinstance(identifier, str) or not identifier.strip()
                or row.get('origin') != 'agent_request' or row.get('activated') is not True
                or not isinstance(refs, list) or not refs
                or not all(isinstance(ref, str) and ref.strip() for ref in refs)):
            gaps.append({'activation_id': identifier, 'reason': 'missing_activation_identity_or_receipt'})
            continue
        if identifier in events:
            previous = events[identifier]
            if ({k: v for k, v in previous.items() if k != 'source_refs'}
                    != {k: v for k, v in row.items() if k != 'source_refs'}):
                raise ValueError('Conflicting user activation identity')
            previous['source_refs'] = sorted(set(previous['source_refs']) | set(refs))
        else:
            events[identifier] = copy.deepcopy(row)
    coverage = copy.deepcopy(bundle.get('coverage', {}))
    gaps.extend({'reason': field} for field in COVERAGE_FIELDS if coverage.get(field) is not True)
    counts = Counter(row.get('kind') if row.get('kind') in {'question', 'confirmation'} else 'other'
                     for row in events.values())
    purposes = [r.get('purpose') for r in events.values()]
    counts_by_purpose = (dict(Counter(purposes)) if all(isinstance(p, str) for p in purposes) else None)
    questions = [r.get('question_count') for r in events.values() if r.get('kind') == 'question']
    question_count = sum(questions) if all(type(n) is int and n > 0 for n in questions) else None
    known_questions = sum(n for n in questions if type(n) is int and n > 0)
    if question_count is None:
        gaps.append({'reason': 'missing_question_item_count'})
    complete = not gaps
    return {'complete': complete, 'count': len(events) if complete else None,
            'known_count': len(events), 'counts_by_kind': dict(counts),
            'counts_by_purpose': counts_by_purpose,
            'question_items': question_count,
            'ask_user_count': question_count if complete else None,
            'ask_user_count_complete': complete,
            'known_ask_user_count': known_questions,
            'ask_user_call_count': counts['question'] if complete else None,
            'known_ask_user_call_count': counts['question'],
            'ask_user_count_unit': 'individual_question',
            'ask_user_count_source': 'observer_user_activation_receipts',
            'question_count_unit': 'individual_question',
            'question_count_source': 'observer_user_activation_receipts',
            'coverage': coverage, 'gaps': gaps,
            'activations': [events[key] for key in sorted(events)], 'excluded_records': excluded,
            'api_requests': 0,
            'scope': 'One observed logical request for a user answer, choice or authorization counts once, '
                     'regardless of necessity, answer, model calls or retries. Passive notifications are excluded. '
                     'ask_user_count counts each individual question within observed question requests; '
                     'ask_user_call_count counts batches. Provider format repairs do not add questions.'}
