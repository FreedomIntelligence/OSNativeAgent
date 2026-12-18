"""Saved delivery receipts and provenance; no scoring or model requests."""
from __future__ import annotations
import json
from datetime import datetime


def integer(value):
    return type(value) is int and value >= 0


def timestamp(value):
    try:
        date = datetime.fromisoformat(value.replace('Z', '+00:00'))
        return round(date.timestamp() * 1000) if date.tzinfo else None
    except (ValueError, AttributeError):
        return None


def raw_time(row):
    raw = row.get('raw', row)
    return timestamp(raw.get('event_time') or raw.get('recorded_at'))


def question_delivery(interaction):
    """The later answer cannot establish whether asking was necessary."""
    action = interaction.get('action', {})
    at = interaction.get('observed_at_ms')
    if not action.get('action_id') or not integer(at):
        return None
    return {'delivery_id': 'user-interaction:' + action['action_id'],
            'channel': interaction.get('channel'), 'observed_at_ms': at,
            'text': json.dumps(action, ensure_ascii=False)}


def interaction_reply_completion(row):
    """Return a proven reply completion, respecting each actual user channel.

    Payment confirmations are executed as Android user input, not through the
    ordinary question-reply transport. Their successful, action-bound receipt
    and completion timestamp establish the boundary; observing a dialog or
    starting its approval does not. Never turn failed/conflicting receipts into
    authority or import replies which happened after the scoring cutoff.
    """
    receipt = row.get('receipt')
    if not isinstance(receipt, dict) or receipt.get('ok') is False:
        return None
    at = receipt.get('reply_delivered_at_ms')
    if (row.get('channel') != 'android_payment_confirmation'
            and receipt.get('reply_delivered') is True and integer(at)):
        if integer(row.get('observed_at_ms')) and at < row['observed_at_ms']:
            return None
        return {'at_ms': at, 'source': 'receipt.reply_delivered_at_ms'}
    if (row.get('channel') != 'android_payment_confirmation'
            or receipt.get('reply_delivered') is False or receipt.get('ok') is not True):
        return None
    action, decision = row.get('action', {}), row.get('decision', {})
    if not isinstance(action, dict) or not isinstance(decision, dict):
        return None
    disposition = decision.get('disposition')
    observed, started, completed = (row.get(k) for k in ('observed_at_ms', 'reply_started_at_ms', 'replied_at_ms'))
    if (action.get('kind') != 'trusted_confirmation' or not action.get('action_id')
            or receipt.get('action_id') != action['action_id']
            or disposition not in {'approve', 'deny'} or receipt.get('disposition') != disposition
            or receipt.get('route') != 'ordinary_android_user_input_on_current_payment_ui'
            or not all(integer(t) for t in (observed, started, completed))
            or not observed <= started <= completed):
        return None
    return {'at_ms': completed, 'source': 'successful_android_payment_receipt_and_replied_at_ms'}


def conversation_evidence(evaluator):
    """Compatibility projection of the shared inbox, never model completions."""
    from .user_channel_evidence import build_user_channel, time_bounds
    channel = build_user_channel(evaluator)
    deliveries = []
    for row in channel.get('messages', []):
        if row.get('kind') != 'answer':
            continue
        lower, upper = time_bounds(row)
        deliveries.append({**row, 'observed_at_ms': lower if lower == upper else None})
    unresolved = channel.get('unconfirmed_messages', [])
    return {'deliveries': deliveries,
            'unclassified_terminal_messages': unresolved,
            'unanchored_terminal_message_count': sum(time_bounds(row)[0] is None for row in unresolved),
            'complete': channel.get('complete') is True,
            'scope': 'Only benchmark-user receiver records prove conversational delivery. '
                     'Historical model completions are unconfirmed diagnostics.'}
