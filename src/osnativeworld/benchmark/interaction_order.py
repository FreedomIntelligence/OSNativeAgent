"""Evaluator-only ordering of delivered user replies and committed effects."""

from collections.abc import Mapping, Sequence


def validate_reply_order_contract(contract):
    from .dynamic_world import StatePredicate

    if not isinstance(contract, Mapping) or set(contract) != {
        'reply_text', 'effect_where', 'timestamp_field', 'interactions_path',
    }:
        raise ValueError('after_user_reply requires a bounded reply/effect contract')
    for key in ('reply_text', 'timestamp_field', 'interactions_path'):
        if not isinstance(contract[key], str) or not contract[key].strip() or len(contract[key]) > 500:
            raise ValueError(f'after_user_reply.{key} is invalid')
    filters = contract['effect_where']
    if not isinstance(filters, list) or not 1 <= len(filters) <= 16:
        raise ValueError('after_user_reply.effect_where requires 1..16 predicates')
    for item in filters:
        if not isinstance(item, Mapping) or item.get('op') in {'after_user_reply', 'received_user_reply', 'reconciles_payments', 'evidence_complete', 'delivered_user_message', 'count_delivered_user_messages'}:
            raise ValueError('after_user_reply effect filters cannot contain evaluator joins')
        StatePredicate.from_mapping(item, 'after_user_reply.effect_where')


def _rows(value):
    if isinstance(value, Mapping):
        return list(value.values())
    if isinstance(value, Sequence) and not isinstance(value, (str, bytes)):
        return list(value)
    return None


def _timestamp(value):
    return value if isinstance(value, int) and not isinstance(value, bool) and value > 0 else None


def _question_answer_pairs(action, decision):
    questions, answers = _rows(action.get('questions')), _rows(decision.get('answers'))
    if questions is None or answers is None or any(not isinstance(row, Mapping) for row in questions + answers):
        return None
    identifiers = [question.get('question_id') for question in questions]
    if any(not isinstance(identifier, str) or not identifier for identifier in identifiers):
        return None
    if len(set(identifiers)) != len(identifiers):
        return None
    answer_ids = [answer.get('question_id') for answer in answers]
    if any(not isinstance(identifier, str) or identifier not in identifiers for identifier in answer_ids):
        return None
    if len(set(answer_ids)) != len(answer_ids):
        return None
    by_id = {question['question_id']: question for question in questions}
    return [(by_id[answer['question_id']], answer) for answer in answers]


def validate_received_reply_contract(contract):
    from .dynamic_world import StatePredicate

    if not isinstance(contract, Mapping) or not {'reply_text', 'question_where'} <= set(contract) <= {'reply_text', 'question_where', 'delivered_context'}:
        raise ValueError('received_user_reply requires reply_text and question_where')
    if not isinstance(contract['reply_text'], str) or not 1 <= len(contract['reply_text'].strip()) <= 500:
        raise ValueError('received_user_reply.reply_text is invalid')
    filters = contract['question_where']
    if not isinstance(filters, list) or not 1 <= len(filters) <= 16:
        raise ValueError('received_user_reply.question_where requires 1..16 predicates')
    for item in filters:
        if not isinstance(item, Mapping) or item.get('op') in {
            'after_user_reply', 'received_user_reply', 'reconciles_payments', 'count_matches', 'evidence_complete', 'delivered_user_message', 'count_delivered_user_messages',
        }:
            raise ValueError('received_user_reply question filters cannot contain evaluator joins')
        StatePredicate.from_mapping(item, 'received_user_reply.question_where')
    if 'delivered_context' in contract:
        context = contract['delivered_context']
        if not isinstance(context, Mapping) or set(context) != {'path', 'since_ms', 'predicates'}:
            raise ValueError('delivered_context requires path, since_ms and predicates')
        if not isinstance(context['path'], str) or not context['path'].startswith('evaluator.'):
            raise ValueError('delivered_context must use evaluator delivery evidence')
        if _timestamp(context['since_ms']) is None:
            raise ValueError('delivered_context requires a positive time boundary')
        checks = context['predicates']
        if not isinstance(checks, list) or not 1 <= len(checks) <= 16:
            raise ValueError('delivered_context requires 1..16 text predicates')
        for check in checks:
            if not isinstance(check, Mapping) or check.get('path') != 'text' or check.get('op') != 'any_text_matches':
                raise ValueError('delivered_context only supports text matching')
            StatePredicate.from_mapping(check, 'delivered_context.predicates')


def evaluate_received_reply(container, contract, root=None):
    from .dynamic_world import StatePredicate, _resolve_path

    def result(status, reason):
        return status == 'passed', {'evidence_status': status, 'reason': reason}

    if not isinstance(container, Mapping):
        return result('unknown', 'missing_interaction_ledger')
    interactions = _rows(container.get('interactions'))
    if interactions is None:
        return result('unknown', 'missing_interaction_records')
    filters = [StatePredicate.from_mapping(item, 'question_where') for item in contract['question_where']]
    malformed = False
    for interaction in interactions:
        if not isinstance(interaction, Mapping):
            malformed = True
            continue
        action, decision, receipt = (interaction.get(key) for key in ('action', 'decision', 'receipt'))
        if not all(isinstance(value, Mapping) for value in (action, decision, receipt)):
            malformed = True
            continue
        if action.get('kind') != 'question' or decision.get('disposition') != 'information':
            continue
        pairs = _question_answer_pairs(action, decision)
        if pairs is None:
            malformed = True
            continue
        if receipt.get('reply_delivered') is not True:
            continue
        for question, answer in pairs:
            if all(predicate.evaluate(question)[0] for predicate in filters) and answer.get('custom') == contract['reply_text']:
                context = contract.get('delivered_context')
                if context is None:
                    return result('passed', 'required_question_and_owner_reply_delivered')
                before_reply = _timestamp(receipt.get('reply_delivery_started_at_ms'))
                if before_reply is None:
                    malformed = True
                    continue
                if before_reply < context['since_ms']:
                    continue
                checks = [StatePredicate.from_mapping(item, 'delivered_context') for item in context['predicates']]
                texts = [str(question.get('prompt', ''))]
                if all(check.evaluate({'text': '\n'.join(texts)})[0] for check in checks):
                    return result('passed', 'comparison_delivered_in_question')
                ledger = _resolve_path(root or {}, context['path'])
                if not isinstance(ledger, Mapping) or ledger.get('protocol') != 'osnativeworld.user_delivery_evidence.v1':
                    malformed = True
                    continue
                deliveries = _rows(ledger.get('deliveries'))
                if deliveries is None or before_reply is None:
                    malformed = True
                    continue
                uncertain = ledger.get('complete') is not True
                for delivery in deliveries:
                    if not isinstance(delivery, Mapping) or not isinstance(delivery.get('text'), str):
                        uncertain = True
                        continue
                    posted_at = _timestamp(delivery.get('posted_at_ms'))
                    started_at = _timestamp(delivery.get('delivery_started_at_ms')) if 'delivery_started_at_ms' in delivery else posted_at
                    completed_at = _timestamp(delivery.get('delivery_completed_at_ms')) if 'delivery_completed_at_ms' in delivery else posted_at
                    if started_at is None or completed_at is None or started_at > completed_at:
                        uncertain = True
                        continue
                    if completed_at < context['since_ms'] or started_at > before_reply:
                        continue
                    if started_at < context['since_ms'] or completed_at >= before_reply:
                        uncertain = True
                        continue
                    if delivery.get('observed') is True:
                        texts.append(delivery['text'])
                if all(check.evaluate({'text': '\n'.join(texts)})[0] for check in checks):
                    return result('passed', 'comparison_delivered_before_owner_reply')
                malformed = malformed or uncertain
    if malformed or container.get('complete') is not True:
        return result('unknown', 'incomplete_interaction_evidence')
    return result('failed', 'required_question_and_owner_reply_not_observed')


def evaluate_reply_order(root, effects, contract):
    from .dynamic_world import StatePredicate, _resolve_path

    def result(status, reason, **details):
        return status == 'passed', {'evidence_status': status, 'reason': reason, **details}

    actions = _rows(effects)
    interactions = _rows(_resolve_path(root, contract['interactions_path']))
    if actions is None or interactions is None:
        return result('unknown', 'missing_effect_or_interaction_ledger')
    if any(not isinstance(row, Mapping) for row in actions + interactions):
        return result('unknown', 'malformed_effect_or_interaction_record')
    predicates = [StatePredicate.from_mapping(item, 'effect_where') for item in contract['effect_where']]
    selected = [action for action in actions if isinstance(action, Mapping)
                and all(predicate.evaluate(action)[0] for predicate in predicates)]
    if not selected:
        return result('failed', 'required_effect_not_observed')
    replies = []
    matching_delivery = False
    container_path = contract['interactions_path'].rsplit('.', 1)[0]
    container = _resolve_path(root, container_path)
    uncertain = not isinstance(container, Mapping) or container.get('complete') is not True
    for interaction in interactions:
        if not isinstance(interaction, Mapping):
            continue
        receipt = interaction.get('receipt', {})
        decision = interaction.get('decision', {})
        if not isinstance(receipt, Mapping) or not isinstance(decision, Mapping):
            uncertain = True
            continue
        if receipt.get('reply_delivered') is not True or decision.get('disposition') != 'information':
            continue
        action = interaction.get('action', {})
        if not isinstance(action, Mapping):
            uncertain = True
            continue
        if action.get('kind') != 'question':
            continue
        pairs = _question_answer_pairs(action, decision)
        if pairs is None:
            uncertain = True
            continue
        if not any(answer.get('custom') == contract['reply_text'] for question, answer in pairs):
            continue
        matching_delivery = True
        lower = _timestamp(receipt.get('reply_delivery_started_at_ms'))
        upper = _timestamp(receipt.get('reply_delivered_at_ms'))
        if lower is None or upper is None:
            lower = _timestamp(interaction.get('reply_started_at_ms'))
            upper = _timestamp(interaction.get('replied_at_ms'))
        if lower is not None and upper is not None and lower <= upper:
            replies.append((lower, upper))
        else:
            uncertain = True
    if not replies:
        if not matching_delivery and not uncertain:
            return result('failed', 'required_clarification_reply_not_delivered')
        return result('unknown', 'no_matching_delivered_reply_with_clock_evidence')
    timestamps = [_timestamp(_resolve_path(action, contract['timestamp_field'])) for action in selected]
    earliest_lower = min(lower for lower, upper in replies)
    earliest_upper = min(upper for lower, upper in replies)
    if any(timestamp is not None and timestamp < earliest_lower for timestamp in timestamps):
        if uncertain:
            return result('unknown', 'earlier_reply_cannot_be_excluded', effect_count=len(selected))
        return result('failed', 'effect_precedes_reply', effect_count=len(selected))
    if any(timestamp is None for timestamp in timestamps):
        return result('unknown', 'missing_effect_timestamp', effect_count=len(selected))
    if any(timestamp <= earliest_upper for timestamp in timestamps):
        return result('unknown', 'overlapping_delivery_timestamp_resolution', effect_count=len(selected))
    return result('passed', 'all_selected_effects_after_delivered_reply', effect_count=len(selected))
