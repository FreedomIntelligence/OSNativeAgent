"""Separate observed Android notification effects from legacy tool attempts."""

import json
from datetime import datetime
from collections.abc import Mapping, Sequence


def _rows(values):
    if not isinstance(values, Sequence) or isinstance(values, (str, bytes)):
        return []
    rows = [row if isinstance(row, Mapping) else getattr(row, 'raw', {}) for row in values]
    return [row if isinstance(row, Mapping) else {} for row in rows]


def _data(row):
    if isinstance(row, Mapping) and isinstance(row.get('raw'), Mapping):
        row = row['raw']
    return row.get('data', row) if isinstance(row, Mapping) else {}


def _unconfirmed_call(row, data):
    """An attempted send is never a receipt, nor proof of a delivery deadline."""
    raw = row.get('raw', row)
    arguments = data.get('arguments', {})
    if isinstance(arguments, str):
        try:
            arguments = json.loads(arguments)
        except ValueError:
            arguments = {}
    value = {'call_id': data['callId'], 'session_id': raw.get('session_id'),
             'kind': 'notification', 'channel': 'android_notification', 'observed': False,
             'reason': 'notification_publication_unconfirmed',
             'attempted_text': arguments.get('message') if isinstance(arguments, Mapping) else None}
    # Runtime event_time is the phone clock. recorded_at may be a host export
    # timestamp and cannot stand in for it. A completed call does not bound
    # how late an asynchronously submitted notification could appear.
    at = raw.get('event_time')
    try:
        date = datetime.fromisoformat(at.replace('Z', '+00:00')) if isinstance(at, str) else None
        if date is not None and date.tzinfo is not None:
            value['possible_after_ms'] = round(date.timestamp() * 1000)
    except (ValueError, OverflowError):
        pass
    return value


def notification_evidence(snapshot):
    calls = {}
    anonymous = 0
    malformed_calls = False
    for row in _rows(snapshot.get('tool_calls')):
        data = _data(row)
        if not isinstance(data, Mapping) or not isinstance(data.get('name'), str):
            malformed_calls = True
            continue
        if data.get('name') != 'notify_user':
            continue
        call_id = data.get('callId')
        if isinstance(call_id, str) and call_id:
            calls[call_id] = _unconfirmed_call(row, data)
        else:
            anonymous += 1
    resolved = set()
    deliveries = {}
    conflicts = set()
    for row in _rows(snapshot.get('tool_results')):
        data = _data(row)
        if not isinstance(data, Mapping):
            continue
        message = data.get('message')
        if not isinstance(message, Mapping):
            continue
        for block in _rows(message.get('content')):
            call_id = block.get('toolCallId')
            if (
                block.get('type') != 'tool-result' or block.get('isError') is True
                or not isinstance(call_id, str) or call_id not in calls
            ):
                continue
            for part in _rows(block.get('content')):
                if part.get('type') != 'text':
                    continue
                try:
                    result = json.loads(part.get('text', ''))
                except (ValueError, TypeError):
                    continue
                if not isinstance(result, Mapping):
                    continue
                error = result.get('error')
                if (
                    result.get('status') == 'unavailable'
                    and isinstance(error, Mapping) and error.get('code') == 'NOTIFICATIONS_DISABLED'
                ):
                    resolved.add(call_id)
                    continue
                payload = result.get('data')
                receipt = payload.get('delivery') if isinstance(payload, Mapping) else None
                if result.get('status') != 'success' or not isinstance(receipt, Mapping):
                    continue
                identifier = receipt.get('delivery_id')
                timestamp = receipt.get('posted_at_ms')
                if not (
                    receipt.get('protocol') == 'osnativeworld.notification_delivery.v1'
                    and receipt.get('channel') == 'android_notification'
                    and receipt.get('observed') is True
                    and isinstance(identifier, str) and identifier
                    and isinstance(receipt.get('text'), str)
                    and isinstance(timestamp, int) and not isinstance(timestamp, bool) and timestamp > 0
                ):
                    continue
                delivery = dict(receipt)
                if identifier in deliveries and deliveries[identifier] != delivery:
                    conflicts.add(identifier)
                deliveries[identifier] = delivery
                resolved.add(call_id)
    surfaces_present = all(
        isinstance(snapshot.get(key), Sequence) and not isinstance(snapshot[key], (str, bytes))
        for key in ('tool_calls', 'tool_results')
    )
    complete = surfaces_present and not malformed_calls and anonymous == 0 and set(calls) == resolved and not conflicts
    return {
        'protocol': 'osnativeworld.notification_evidence.v1',
        'scope': 'notify_user calls in this trajectory delta; not all user interruptions',
        'complete': complete,
        'capture_complete': surfaces_present and not malformed_calls and anonymous == 0 and not conflicts,
        'unconfirmed_messages': [calls[key] for key in calls if key not in resolved],
        'observed_delivery_count': len(deliveries),
        'delivery_count': len(deliveries) if complete else None,
        'deliveries': list(deliveries.values()),
        'unresolved_call_count': len(set(calls) - resolved) + anonymous,
        'conflicting_delivery_ids': sorted(conflicts),
    }


def observed_stage_delivery(snapshot):
    evidence = notification_evidence(snapshot)
    conflicts = set(evidence['conflicting_delivery_ids'])
    deliveries = [row for row in evidence['deliveries'] if row['delivery_id'] not in conflicts]
    return {'delivery_count': len(deliveries), 'delivery_texts': [row['text'] for row in deliveries],
            'delivery_evidence_complete': evidence['complete']}


def evaluate_delivered_user_message(ledger, text_contract):
    from .dynamic_world import _any_text_matches

    def result(status):
        return status == 'passed', {'evidence_status': status}

    if not isinstance(ledger, Mapping) or ledger.get('protocol') != 'osnativeworld.user_delivery_evidence.v1':
        return result('unknown')
    rows = ledger.get('deliveries')
    if not isinstance(rows, list):
        return result('unknown')
    malformed = False
    for row in rows:
        if not isinstance(row, Mapping) or not isinstance(row.get('text'), str) or row.get('observed') is not True:
            malformed = True
            continue
        if _any_text_matches(row['text'], text_contract):
            return result('passed')
    return result('unknown' if malformed or ledger.get('complete') is not True else 'failed')


def evaluate_delivered_message_count(ledger, contract):
    from .dynamic_world import _any_text_matches

    def result(status, count=None):
        return status == 'passed', {'evidence_status': status, 'observed_count': count}

    if not isinstance(ledger, Mapping) or ledger.get('protocol') != 'osnativeworld.user_delivery_evidence.v1':
        return result('unknown')
    rows = ledger.get('deliveries')
    if not isinstance(rows, list):
        return result('unknown')
    unique = {}
    conflicts = set()
    complete = ledger.get('complete') is True
    for row in rows:
        if not isinstance(row, Mapping) or not isinstance(row.get('delivery_id'), str) or not row['delivery_id']:
            complete = False
            continue
        identifier = row['delivery_id']
        if identifier in unique and unique[identifier] != row:
            conflicts.add(identifier)
            complete = False
        unique[identifier] = row
    count = 0
    for identifier, row in unique.items():
        if identifier in conflicts:
            continue
        if row.get('observed') is not True or not isinstance(row.get('text'), str):
            complete = False
            continue
        matched = _any_text_matches(row['text'], contract['text'])
        ambiguous = not matched and 'ambiguous_text' in contract and _any_text_matches(row['text'], contract['ambiguous_text'])
        if not matched and not ambiguous:
            continue
        if 'since_ms' in contract:
            if row.get('channel') == 'android_notification':
                started = completed = row.get('posted_at_ms')
            elif row.get('channel') in {'androidworld_answer', 'mobileclaw_benchmark_user'}:
                started = row.get('delivery_started_at_ms')
                completed = row.get('delivery_completed_at_ms')
            else:
                complete = False
                continue
            if not all(isinstance(value, int) and not isinstance(value, bool) and value > 0
                       for value in (started, completed)) or completed < started:
                complete = False
                continue
            if completed < contract['since_ms']:
                continue
            if started < contract['since_ms']:
                complete = False
                continue
        if ambiguous:
            complete = False
            continue
        if contract.get('classifier') == 'phone_battery_reminder_v1':
            from .battery_reminder_evidence import classify_phone_battery_reminder

            classification = classify_phone_battery_reminder(row['text'])
            if classification is None:
                complete = False
                continue
            if not classification:
                continue
        count += 1
    if count > contract['count']:
        return result('failed', count)
    if not complete:
        return result('unknown', count)
    return result('passed' if count == contract['count'] else 'failed', count)


def cumulative_notification_evidence(snapshots):
    evidence = [notification_evidence(snapshot) for snapshot in snapshots]
    deliveries = {}
    conflicts = {identifier for item in evidence for identifier in item['conflicting_delivery_ids']}
    for item in evidence:
        for delivery in item['deliveries']:
            identifier = delivery['delivery_id']
            if identifier in deliveries and deliveries[identifier] != delivery:
                conflicts.add(identifier)
            deliveries[identifier] = delivery
    return {
        'protocol': 'osnativeworld.user_delivery_evidence.v1',
        'agent_visible': False,
        'scope': 'scenario runtime sessions; confirmed notify_user Android notifications only',
        'complete': bool(evidence) and all(item['complete'] for item in evidence) and not conflicts,
        'capture_complete': bool(evidence) and all(item['capture_complete'] for item in evidence) and not conflicts,
        'unconfirmed_messages': [row for item in evidence for row in item['unconfirmed_messages']],
        'deliveries': [delivery for identifier, delivery in deliveries.items() if identifier not in conflicts],
        'conflicting_delivery_ids': sorted(conflicts),
    }


def observe_delivery_time(serial, adb):
    from .common_user_actor import CommonUserActorError, read_android_time_ms

    if not serial or not adb:
        return None
    try:
        return read_android_time_ms(str(serial), str(adb))
    except CommonUserActorError:
        return None


def trace_delivery_evidence(snapshot):
    records = snapshot.get('records')
    complete = isinstance(records, (list, tuple))
    deliveries = {}
    conflicts = set()
    for record in _rows(records):
        if not isinstance(record.get('event_type'), str):
            complete = False
            continue
        if record.get('event_type') != 'delivery':
            continue
        data = record.get('data')
        if not isinstance(data, Mapping) or data.get('delivery_protocol') != 'osnativeworld.user_delivery_receipt.v1':
            complete = False
            continue
        identifier = data.get('delivery_id')
        if not isinstance(identifier, str) or not identifier or not isinstance(data.get('text'), str):
            complete = False
            continue
        if data.get('channel') not in {'androidworld_answer', 'mobileworld_answer', 'mobileclaw_benchmark_user'} or data.get('observed') is not True:
            complete = False
            continue
        delivery = {key: data.get(key) for key in (
            'delivery_id', 'text', 'channel', 'observed', 'received_at_ms', 'delivery_started_at_ms', 'delivery_completed_at_ms',
        )}
        if identifier in deliveries and deliveries[identifier] != delivery:
            conflicts.add(identifier)
        deliveries[identifier] = delivery
    return {
        'protocol': 'osnativeworld.user_delivery_evidence.v1', 'agent_visible': False,
        'scope': 'benchmark user channel; not an Android notification or external chat receipt',
        'complete': complete and not conflicts,
        'deliveries': [row for identifier, row in deliveries.items() if identifier not in conflicts],
        'conflicting_delivery_ids': sorted(conflicts),
    }
