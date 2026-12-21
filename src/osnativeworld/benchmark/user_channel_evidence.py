"""Canonical benchmark-owned public answers and Android delivery evidence.

The outcome verifier consumes this protocol, never an Agent's tools or Session
layout. Historical ingestion is isolated in legacy_user_channel_evidence. An observation
on either side of a receiver event provides a time *interval*, not a fabricated
delivery timestamp. No model, device or current fixture is read by this module.
"""
from __future__ import annotations

import copy
import uuid
from datetime import datetime, timezone
from collections.abc import Mapping


PROTOCOL = 'osnativeworld.user_channel.v1'
NATIVE_RECEIVER_PROTOCOL = 'osnativeworld.native_client_receiver.v1'
NATIVE_RECEIVER_V2_PROTOCOL = 'osnativeworld.native_client_receiver.v2'
NATIVE_DELIVERY_RECEIVER_PROTOCOL = 'osnativeworld.native_delivery_receiver.v1'
ENVIRONMENT_CAPTURE_PROTOCOL = 'osnativeworld.environment_evidence.v1'
GUI_CHANNELS = {'androidworld_answer', 'mobileworld_answer', 'mobileclaw_benchmark_user'}
DERIVED_ADAPTERS = {'archived_gui_user_receiver', 'archived_platform_and_query_receipts',
                    'native_client_api_and_platform_receipts', 'native_public_receivers'}


def receive_answer(text, *, channel, clock, record):
    """Receive an answer at the shared benchmark-user boundary.

    Recording the received text does not activate the LLM user and does not
    create a phone notification. The observer's phone clock is sampled here.
    """
    if channel not in GUI_CHANNELS or not isinstance(text, str) or not text.strip():
        raise ValueError('A benchmark answer requires a known channel and nonempty text')
    at = clock()
    if type(at) is not int:
        at = None
    completed = clock()
    if type(completed) is not int:
        completed = None
    receipt = {'delivery_protocol': 'osnativeworld.user_delivery_receipt.v1',
               'delivery_id': 'user-receipt:' + uuid.uuid4().hex,
               'channel': channel, 'text': text, 'observed': True,
               'received_at_ms': at,
               'delivery_started_at_ms': at, 'delivery_completed_at_ms': completed}
    record('delivery', **receipt)
    return receipt


def timestamp(value):
    if type(value) is int:
        return value
    if isinstance(value, str):
        try:
            date = datetime.fromisoformat(value.replace('Z', '+00:00'))
            return round(date.timestamp() * 1000) if date.tzinfo else None
        except (ValueError, OverflowError):
            pass
    return None


def time_bounds(row):
    """Inclusive bounds on receipt time; None means genuinely unlocated."""
    if row.get('clock_domain') not in (None, 'environment', 'android'):
        return None, None
    exact = {at for key in ('received_at_ms', 'posted_at_ms', 'at_ms')
             if (at := timestamp(row.get(key))) is not None}
    if len(exact) > 1:
        return None, None
    lowers = [at for key in ('received_after_ms', 'delivery_started_at_ms')
              if (at := timestamp(row.get(key))) is not None]
    uppers = [at for key in ('received_by_ms', 'delivery_completed_at_ms')
              if (at := timestamp(row.get(key))) is not None]
    lower, upper = max(lowers, default=None), min(uppers, default=None)
    if exact:
        at = next(iter(exact))
        if (lower is not None and at < lower) or (upper is not None and at > upper):
            return None, None
        return at, at
    if lower is None or upper is None or lower > upper:
        return None, None
    return lower, upper


def select_messages(evidence, start, end, *, include_answers=True):
    """Select proven receipts in [start,end); crossing intervals stay explicit."""
    if type(start) is not int or type(end) is not int or end < start:
        return [], False, []
    selected, uncertain = [], []
    key = 'capture_complete' if include_answers else 'notification_capture_complete'
    fallback = evidence.get('complete' if include_answers else 'notification_complete', evidence.get('complete'))
    complete = evidence.get(key, fallback) is True
    for row in evidence.get('messages', []):
        if not include_answers and row.get('kind') == 'answer':
            continue
        lower, upper = time_bounds(row)
        if lower is None:
            uncertain.append(row)
        elif upper < start or lower >= end:
            continue
        elif start <= lower and upper < end and (row.get('observed') is True
                or (row.get('kind') == 'answer' and row.get('public_answer') is True)):
            selected.append(row)
        else:
            uncertain.append(row)
    # Unclassified historical outputs may block absence, never prove receipt.
    for row in evidence.get('unconfirmed_messages', []):
        if not include_answers and row.get('kind') == 'answer':
            continue
        possible_after = row.get('possible_after_ms')
        if type(possible_after) is int and possible_after >= end:
            continue
        lower, upper = time_bounds(row)
        if lower is None or not (upper < start or lower >= end):
            uncertain.append(row)
    return selected, bool(complete and not uncertain), uncertain


def _deduplicate(messages):
    unique, conflicts, malformed = {}, set(), False
    if not isinstance(messages, list):
        return [], [], True
    for row in messages:
        if not isinstance(row, Mapping):
            malformed = True
            continue
        key = row.get('delivery_id')
        if not isinstance(key, str) or not key or not isinstance(row.get('text'), str):
            malformed = True
            continue
        # Provenance can be repeated by several cumulative snapshots.
        signature = {k: row.get(k) for k in ('text', 'channel', 'kind', 'observed',
            'public_answer', 'stream_id', 'visibility', 'message_kind', 'activation', 'turn')}
        # All supported time aliases affect window assignment. Comparing only
        # received_at_ms would silently move a duplicate posted_at_ms receipt.
        signature['receipt_time_bounds'] = time_bounds(row)
        if key in unique and unique[key][0] != signature:
            conflicts.add(key)
        unique[key] = signature, row
    return [row for key, (_, row) in unique.items() if key not in conflicts], sorted(conflicts), malformed


def _normalise_channel(value):
    value = copy.deepcopy(value)
    messages, conflicts, malformed = _deduplicate(value.get('messages'))
    prior_conflicts = value.get('conflicting_delivery_ids') or []
    if not isinstance(prior_conflicts, list) or any(not isinstance(key, str) for key in prior_conflicts):
        prior_conflicts, malformed = [], True
    conflicts = sorted(set(conflicts) | set(prior_conflicts))
    # A cumulative receiver may have already removed one conflicting copy.
    # Its retained conflict marker must still invalidate any surviving copy.
    messages = [row for row in messages if row['delivery_id'] not in conflicts]
    valid = not conflicts and not malformed
    notification_complete = value.get('notification_complete', value.get('complete')) is True
    value.update(messages=messages, conflicting_delivery_ids=conflicts,
                 complete=value.get('complete') is True and valid,
                 notification_complete=notification_complete and valid)
    for key in ('capture_complete', 'notification_capture_complete', 'answer_capture_complete'):
        if key in value:
            value[key] = value[key] is True and valid
    if malformed:
        gaps = value.get('gaps')
        value['gaps'] = (list(gaps) if isinstance(gaps, list) else []) + ['missing_or_malformed_receiver_messages']
    return value


def _receipt(row, *, source, kind=None):
    value = copy.deepcopy(dict(row))
    value['kind'] = kind or ('answer' if value.get('channel') in GUI_CHANNELS | {'ordinary_query_response'} else 'notification')
    value['source_ref'] = source
    lower, upper = time_bounds(value)
    if lower is not None:
        if lower == upper:
            value['received_at_ms'] = lower
        else:
            value['received_after_ms'], value['received_by_ms'] = lower, upper
    return value


def is_environment_capture(evaluator):
    """An explicit modern capture never falls back to private Agent logs."""
    capture = evaluator.get('environment_capture', {})
    receiver = evaluator.get('native_user_receiver', {})
    return (isinstance(capture, Mapping) and capture.get('protocol') == ENVIRONMENT_CAPTURE_PROTOCOL
            or isinstance(receiver, Mapping) and receiver.get('protocol') == NATIVE_RECEIVER_V2_PROTOCOL
            or 'native_delivery_receiver' in evaluator)


def _public_receiver_channel(evaluator):
    messages, uncertain, gaps, conflicts = [], [], [], []
    coverage = {}
    for key, protocol, collection, kind in (
        ('native_user_receiver', NATIVE_RECEIVER_V2_PROTOCOL, 'messages', 'answer'),
        ('native_delivery_receiver', NATIVE_DELIVERY_RECEIVER_PROTOCOL, 'deliveries', 'notification'),
    ):
        source = evaluator.get(key)
        valid = (isinstance(source, Mapping) and source.get('protocol') == protocol
                 and source.get('clock_domain') == 'environment')
        rows = source.get(collection) if valid else None
        captured = (valid and source.get('capture_complete', source.get('complete')) is True
                    and isinstance(rows, list))
        if not valid or not isinstance(rows, list):
            gaps.append('missing_or_invalid_' + key)
        if valid:
            for gap in source.get('gaps', []) if isinstance(source.get('gaps'), list) else []:
                gaps.append(copy.deepcopy(gap))
            marked = source.get('conflicting_delivery_ids', [])
            if isinstance(marked, list) and all(isinstance(x, str) for x in marked):
                conflicts.extend(marked)
            else:
                captured = False
                gaps.append('invalid_conflicts_' + key)
        for index, row in enumerate(rows if isinstance(rows, list) else []):
            if not isinstance(row, Mapping):
                captured = False
                gaps.append('malformed_' + key + ':' + str(index))
                continue
            value = _receipt(row, source=key + '.' + collection + '.' + str(index), kind=kind)
            value['clock_domain'] = row.get('clock_domain', source.get('clock_domain'))
            verified = (value.get('observed') is True and isinstance(value.get('text'), str)
                        and isinstance(value.get('delivery_id'), str) and bool(value['delivery_id'])
                        and time_bounds(value)[0] is not None)
            if kind == 'answer':
                verified = (verified and value.get('channel') == 'native_client_api'
                            and value.get('visibility') == 'public')
                value['public_answer'] = verified
            else:
                verified = (verified and value.get('channel') == 'android_notification'
                            and value.get('protocol') == 'osnativeworld.notification_delivery.v1')
                posted = timestamp(value.get('posted_at_ms'))
                captured_by = timestamp(value.get('captured_by_ms'))
                if posted is not None and captured_by is not None and posted > captured_by:
                    verified = False
            if verified:
                messages.append(value)
            else:
                value.update(observed=False, reason='unverified_environment_receipt')
                uncertain.append(value)
        unresolved = source.get('unconfirmed_messages', []) if valid else []
        if not isinstance(unresolved, list) or any(not isinstance(row, Mapping) for row in unresolved):
            captured = False
            gaps.append('malformed_unconfirmed_' + key)
        else:
            uncertain.extend(_receipt(row, source=key + '.unconfirmed_messages.' + str(index), kind=kind)
                             for index, row in enumerate(unresolved))
        coverage[kind] = bool(captured)
    value = {'protocol': PROTOCOL, 'adapter': 'native_public_receivers',
             'clock_domain': 'environment', 'messages': messages, 'unconfirmed_messages': uncertain,
             'gaps': gaps, 'conflicting_delivery_ids': conflicts,
             'capture_complete': all(coverage.values()),
             'answer_capture_complete': coverage['answer'],
             'notification_capture_complete': coverage['notification'],
             'complete': all(coverage.values()) and not uncertain,
             'notification_complete': coverage['notification'] and not any(
                 row.get('kind') == 'notification' for row in uncertain),
             'scope': 'Public received outputs and Android publication receipts; App actions require environment facts.'}
    return _normalise_channel(value)


def build_user_channel(evaluator, snapshots=None):
    """Read the modern receiver protocol or explicitly ingest an old capture."""
    if is_environment_capture(evaluator):
        capture = evaluator.get('environment_capture', {})
        if isinstance(capture, Mapping) and capture.get('delivery_mode') == 'user_channel':
            channel = evaluator.get('user_channel')
            if (isinstance(channel, Mapping) and channel.get('protocol') == PROTOCOL
                    and channel.get('clock_domain') == 'environment'):
                return _normalise_channel(channel)
            return {'protocol': PROTOCOL, 'messages': [], 'complete': False,
                    'capture_complete': False, 'notification_capture_complete': False,
                    'gaps': ['missing_or_invalid_public_user_channel']}
        return _public_receiver_channel(evaluator)
    from .legacy_user_channel_evidence import build_legacy_user_channel
    return build_legacy_user_channel(evaluator, snapshots)


def native_query_answers(trajectory):
    """Compatibility entry point; modern collection never invokes it."""
    from .legacy_user_channel_evidence import native_query_answers as ingest
    return ingest(trajectory)


def communication_windows(evidence, boundaries, windows=None):
    evidence = copy.deepcopy(evidence)
    for row in evidence.get('messages', []):
        lower, upper = time_bounds(row)
        if lower is not None and lower == upper:
            row['at_utc'] = datetime.fromtimestamp(lower / 1000, timezone.utc).isoformat(timespec='milliseconds')
            row['before_actual_boundaries'] = [name for name, end in boundaries.items() if end is not None and lower < end]
            row['at_or_after_actual_boundaries'] = [name for name, start in boundaries.items() if start is not None and lower >= start]
    intervals = {}
    for name, (after, before) in (windows or {}).items():
        start, end = boundaries.get(after), boundaries.get(before)
        selected, complete, uncertain = select_messages(evidence, start, end)
        known = type(start) is int and type(end) is int and start <= end
        notifications = [r for r in selected if r.get('kind') != 'answer']
        answers = [r for r in selected if r.get('kind') == 'answer']
        intervals[name] = {'after_node': after, 'before_node': before, 'start_ms': start, 'end_ms': end,
                           'deliveries': selected if known else None, 'delivery_evidence_complete': complete,
                           'uncertain_deliveries': uncertain,
                           'notifications': notifications if known else None,
                           'ordinary_query_responses': answers if known else None,
                           'notification_evidence_complete': select_messages(evidence, start, end, include_answers=False)[1]}
    return {'protocol': 'osnativeworld.communication_evidence.v2', 'user_channel': evidence,
            'ordinary_query_responses': [r for r in evidence.get('messages', []) if r.get('kind') == 'answer'],
            'windows': intervals,
            'rule': 'Score received outputs against environment facts. Receipt intervals must fit the business window; no Agent action is required.'}


def inspect_delivery_clock(evaluator):
    """Validate a saved projection against its receiver, without rebuilding it.

    Host archive times are provenance, never phone receipt timestamps. Missing
    phone times remain explicit uncertainty; they do not prove non-delivery.
    This check deliberately catches regressions in the normalization step.
    """
    channel = evaluator.get('user_channel', {})
    messages = channel.get('messages', []) if isinstance(channel, Mapping) else []
    receiver = evaluator.get('native_user_receiver', {})
    raw = receiver.get('messages', []) if isinstance(receiver, Mapping) else []
    errors, native, projected = [], {}, set()
    notification_receiver = evaluator.get('native_delivery_receiver', {})
    notification_rows = notification_receiver.get('deliveries', []) if isinstance(notification_receiver, Mapping) else []
    notifications, projected_notifications = {}, set()
    for row in notification_rows if isinstance(notification_rows, list) else []:
        if isinstance(row, Mapping) and row.get('observed') is True:
            notifications.setdefault(row.get('delivery_id'), []).append(row)
    for index, row in enumerate(raw if isinstance(raw, list) else []):
        if (isinstance(row, Mapping) and row.get('observed') is True
                and row.get('channel') == 'native_client_api'):
            native.setdefault(row.get('delivery_id'), []).append((index, row))
    for index, row in enumerate(messages if isinstance(messages, list) else []):
        if not isinstance(row, Mapping):
            continue  # The schema/receiver check owns malformed records.
        prefix = 'evaluator.user_channel.messages.' + str(index)
        bounds = time_bounds(row)
        if row.get('source') == 'archived_public_answer' and bounds[0] is not None:
            errors.append(prefix + ': host archive time used as phone receipt time')
        if row.get('source') == 'native_platform_receipt_api':
            saved = notifications.get(row.get('delivery_id'), [])
            signature = (row.get('text'), row.get('session_id'), row.get('call_id'), bounds)
            if not saved or any(signature != (item.get('text'), item.get('session_id'),
                    item.get('call_id'), time_bounds(item)) for item in saved):
                errors.append(prefix + ': normalized notification differs from saved Android receipt')
            else:
                projected_notifications.add(row.get('delivery_id'))
        if row.get('channel') != 'native_client_api':
            continue
        candidates = native.get(row.get('delivery_id'), [])
        signature = (row.get('text'), row.get('session_id'), row.get('source_event_seq'), bounds)
        if not candidates or any(
                signature != (saved.get('text'), saved.get('session_id'),
                              saved.get('source_event_seq'), time_bounds(saved))
                for _, saved in candidates):
            errors.append(prefix + ': normalized answer differs from saved phone receipt')
        else:
            projected.add(row.get('delivery_id'))
    # Every observed positive receipt must survive a complete projection. An
    # unresolved conflict can instead be retained in unconfirmed_messages.
    if (isinstance(channel, Mapping) and channel.get('capture_complete') is True
            and not channel.get('unconfirmed_messages')):
        missing = set(native) - projected
        if missing:
            errors.append('evaluator.user_channel: observed native receipts lost during normalization')
        if set(notifications) - projected_notifications:
            errors.append('evaluator.user_channel: observed Android receipts lost during normalization')
    return {'protocol': 'osnativeworld.delivery_clock_validation.v1',
            'verified': not errors, 'errors': sorted(set(errors)),
            'native_receipts': sum(len(rows) for rows in native.values()),
            'verified_native_delivery_ids': len(projected),
            'notification_receipts': sum(len(rows) for rows in notifications.values()),
            'verified_notification_delivery_ids': len(projected_notifications),
            'unlocated_messages': sum(isinstance(row, Mapping) and time_bounds(row)[0] is None
                                      for row in (messages if isinstance(messages, list) else [])),
            'business_results_asserted': False}


def attach_user_channel(snapshot, snapshots=None):
    evaluator = snapshot.setdefault('evaluator', {})
    existing = evaluator.get('user_channel')
    # An actual common receiver is authoritative. Only our own historical
    # projections are refreshed from their newer cumulative source observations.
    derived = (isinstance(existing, dict) and existing.get('protocol') == PROTOCOL
               and existing.get('adapter') in DERIVED_ADAPTERS
               and (is_environment_capture(evaluator)
                    or isinstance(evaluator.get('scenario_trajectory'), Mapping)))
    if existing is not None and not derived:
        evaluator['user_channel'] = build_user_channel(evaluator, snapshots)
        return snapshot
    source = {k: v for k, v in evaluator.items() if k != 'user_channel'}
    evaluator['user_channel'] = build_user_channel(source, snapshots)
    return snapshot
