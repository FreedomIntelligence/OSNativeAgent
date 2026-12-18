"""Explicit ingestion adapter for immutable pre-v2 captures.

This is the only user-channel code allowed to inspect saved Agent trajectories.
Modern runs use public receiver streams and never call this compatibility path.
No live device, model, or another run is used to reconstruct historical evidence.
"""
from __future__ import annotations

import copy
from collections.abc import Mapping
from datetime import datetime, timezone
from .user_channel_evidence import (
    PROTOCOL, NATIVE_RECEIVER_PROTOCOL, GUI_CHANNELS,
    timestamp, time_bounds, _receipt, _normalise_channel,
)

def _gui_channel(trajectory, snapshots):
    records = trajectory.get('records')
    if not isinstance(records, list):
        return {'messages': [], 'complete': False, 'gaps': ['missing_gui_receiver_log']}
    # A sequence is optional on direct receiver fixtures. When the archived
    # append-only trace declares one, holes prevent claims about *absence*.
    sequenced = any(isinstance(row, dict) and 'seq' in row for row in records)
    sequence_rows, conflicting_sequences, sequence_gaps = {}, set(), []
    if sequenced:
        for row in records:
            seq = row.get('seq') if isinstance(row, dict) else None
            if type(seq) is not int or seq < 1:
                sequence_gaps.append('missing_or_invalid_gui_sequence')
                continue
            if seq in sequence_rows and sequence_rows[seq] != row:
                conflicting_sequences.add(seq)
            sequence_rows[seq] = row
        numbers = sorted(sequence_rows)
        if numbers and (numbers[0] != 1 or numbers[-1] != len(numbers)):
            sequence_gaps.append('incomplete_gui_receiver_sequence')
        if conflicting_sequences:
            sequence_gaps.append('conflicting_gui_receiver_sequence')
    clocks = []
    for index, row in enumerate(records):
        if not isinstance(row, dict):
            continue
        data = row.get('data', {})
        if (row.get('event_type') == 'observation' and type(row.get('seq')) is int
                and row['seq'] not in conflicting_sequences and isinstance(data, dict)):
            at = timestamp(data.get('observed_at_ms'))
            if at is not None:
                clocks.append((row['seq'], at, 'observation:' + str(index)))
    checkpoints = []
    for stage, state in (snapshots or {}).items():
        trace = state.get('evaluator', {}).get('scenario_trajectory', {}).get('records')
        at = timestamp(state.get('system', {}).get('time', {}).get('epoch_ms'))
        if isinstance(trace, list) and at is not None:
            seqs = [r['seq'] for r in trace if isinstance(r, dict) and type(r.get('seq')) is int]
            if seqs:
                checkpoints.append((max(seqs), at, 'snapshot:' + stage))
    messages, uncertain, gaps = [], [], list(dict.fromkeys(sequence_gaps))
    for index, row in enumerate(records):
        if not isinstance(row, dict) or not isinstance(row.get('event_type'), str):
            gaps.append('malformed_gui_receiver_record:' + str(index))
            continue
        if row['event_type'] != 'delivery':
            continue
        data = row.get('data')
        if (not isinstance(data, dict) or data.get('channel') not in GUI_CHANNELS
                or not isinstance(data.get('delivery_id'), str) or not data['delivery_id']
                or not isinstance(data.get('text'), str) or data.get('observed') is False):
            gaps.append('unverified_gui_receiver_record:' + str(index))
            continue
        # These are receiver-side events emitted by the benchmark answer handler,
        # not predictions or text claiming an external phone action succeeded.
        receipt = _receipt({**data, 'observed': True}, source='scenario_trajectory.records.' + str(index), kind='answer')
        if row.get('seq') in conflicting_sequences:
            receipt.update(observed=None, reason='conflicting_gui_receiver_sequence')
            uncertain.append(receipt)
            continue
        lower, upper = time_bounds(receipt)
        seq = row.get('seq')
        if lower is None and type(seq) is int:
            before = [(at, ref) for s, at, ref in clocks if s < seq]
            before += [(at, ref) for s, at, ref in checkpoints if s < seq]
            after = [(at, ref) for s, at, ref in clocks if s > seq]
            after += [(at, ref) for s, at, ref in checkpoints if s >= seq]
            if before and after:
                (lower, lower_ref), (upper, upper_ref) = max(before), min(after)
                if lower <= upper:
                    receipt.update(received_after_ms=lower, received_by_ms=upper,
                                   time_provenance={'method': 'ordered_receiver_event_bounds',
                                                    'lower': lower_ref, 'upper': upper_ref})
        if time_bounds(receipt)[0] is None:
            gaps.append('unlocated_gui_receiver_record:' + str(index))
        messages.append(receipt)
    return {'messages': messages, 'unconfirmed_messages': uncertain, 'complete': not gaps, 'gaps': gaps}


def native_query_answers(trajectory):
    """Recover ordinary public final answers from the saved native output log.

    A final answer to a normal query is the benchmark answer itself. It needs
    no Android display acknowledgement. The source remains an archived public
    answer, distinct from an independently observed notification or API receipt.
    Session ingress is used only to exclude background completions; it is not
    an action prerequisite or a task-specific scoring condition.
    """
    messages, ingress = trajectory.get('assistant_messages'), trajectory.get('android_events')
    if not isinstance(messages, list) or not isinstance(ingress, list):
        return [], [], False
    by_session = {}
    malformed = False
    for index, event in enumerate(ingress):
        if not isinstance(event, dict) or not isinstance(event.get('type'), str):
            malformed = True
            continue
        if event['type'] not in {'query', 'session.event'}:
            continue
        body = event.get('body')
        if not isinstance(body, dict) or not isinstance(body.get('session_id'), str):
            malformed = True
            continue
        by_session.setdefault(body['session_id'], []).append({
            'type': event['type'], 'at_ms': timestamp(event.get('recorded_at')),
            'query_id': body.get('query_id'), 'source_index': index})

    finals = {}
    uncertain = []
    for index, message in enumerate(messages):
        if not isinstance(message, dict):
            malformed = True
            continue
        raw = message.get('raw')
        if not isinstance(raw, dict) or not isinstance(raw.get('data'), dict):
            malformed = True
            continue
        data = raw['data']
        payload = data.get('message')
        if not isinstance(payload, dict):
            malformed = True
            continue
        text = message.get('text')
        if not isinstance(text, str):
            malformed = True
            continue
        content = payload.get('content')
        if not isinstance(content, list):
            malformed = True
            continue
        if (not text.strip() or text.strip() == '[os_event_silent_no_delivery]'
                or data.get('interrupted') is True
                or any(isinstance(block, dict) and block.get('type') == 'tool-call' for block in content)):
            continue
        source = payload.get('source', {})
        replay = source.get('replayState', {}) if isinstance(source, dict) else {}
        response = replay.get('response', {}) if isinstance(replay, dict) else {}
        stop = response.get('stopReason') if isinstance(response, dict) else None
        if stop is not None and not isinstance(stop, str):
            malformed = True
            continue
        if stop not in {None, 'stop', 'end_turn'}:
            continue
        session = raw.get('session_id')
        at = timestamp(raw.get('event_time'))
        seq = message.get('event_seq', raw.get('event_seq'))
        turn = message.get('turn', data.get('turn'))
        identity = (session, seq) if type(seq) is int else (session, turn, at)
        answer = {'delivery_id': 'archived-public-answer:' + ':'.join(map(str, identity)),
                  'text': text, 'kind': 'answer', 'channel': 'ordinary_query_response',
                  'source': 'archived_public_answer', 'public_answer': True,
                  'at_ms': None, 'archived_event_time_ms': at,
                  'source_clock': 'host_archived_public_final_answer_time',
                  'session_id': session, 'turn': turn, 'event_seq': seq,
                  'source_ref': 'scenario_trajectory.assistant_messages.' + str(index)}
        if identity in finals:
            prior = finals[identity]
            if any(prior.get(k) != answer.get(k) for k in ('text', 'at_ms', 'turn')):
                prior.update(public_answer=False, reason='conflicting_archived_final_answer')
            continue
        events = by_session.get(session, [])
        kinds = {event['type'] for event in events}
        if kinds == {'session.event'}:
            continue
        if kinds == {'query'}:
            # Serial query-only conversations may have several final answers.
            # Publicness does not depend on a one-query/one-turn numbering rule.
            answer['answer_context'] = 'ordinary_query_session'
        elif kinds == {'query', 'session.event'} and at is not None:
            located = [event for event in events if event['at_ms'] is not None and event['at_ms'] <= at]
            if any(event['at_ms'] is None for event in events) or not located:
                answer.update(public_answer=False, reason='unlocated_mixed_session_ingress')
            else:
                activation = max(located, key=lambda event: (event['at_ms'], event['source_index']))
                if activation['type'] == 'session.event':
                    continue
                answer.update(answer_context='ordinary_query', query_id=activation['query_id'])
        else:
            answer.update(public_answer=False, reason='missing_public_query_context')
        if at is None:
            answer.update(public_answer=False, reason='missing_public_answer_time')
        finals[identity] = answer
    answers = []
    for answer in finals.values():
        if answer['public_answer'] is True:
            answers.append(answer)
        else:
            uncertain.append(answer)
    return answers, uncertain, not malformed


def _platform_receipts(evaluator):
    ledger = evaluator.get('user_deliveries')
    if not isinstance(ledger, dict):
        return [], False, [], ['incomplete_platform_delivery_ledger']
    rows = ledger.get('deliveries')
    complete = ledger.get('complete') is True and isinstance(rows, list)
    messages = []
    for index, row in enumerate(rows if isinstance(rows, list) else []):
        if not isinstance(row, dict) or row.get('observed') is not True:
            complete = False
            continue
        messages.append(_receipt(row, source='user_deliveries.deliveries.' + str(index)))
    conflicts = ledger.get('conflicting_delivery_ids') or []
    complete = complete and not conflicts
    return messages, complete, conflicts, ([] if complete else ['incomplete_platform_delivery_ledger'])


def _native_receiver_channel(evaluator):
    """Merge the real public API receiver with platform receipts, without raw logs."""
    deliveries, notification_complete, conflicts, gaps = _platform_receipts(evaluator)
    receiver = evaluator.get('native_user_receiver')
    valid = isinstance(receiver, dict) and receiver.get('protocol') == NATIVE_RECEIVER_PROTOCOL
    if not valid:
        return {'messages': deliveries, 'complete': False, 'notification_complete': notification_complete,
                'conflicting_delivery_ids': conflicts,
                'gaps': gaps + ['invalid_native_user_receiver'],
                'adapter': 'native_client_api_and_platform_receipts'}
    rows = receiver.get('messages')
    answer_complete = receiver.get('complete') is True and isinstance(rows, list)
    answers = []
    for index, row in enumerate(rows if isinstance(rows, list) else []):
        if (not isinstance(row, dict) or row.get('observed') is not True
                or row.get('channel') != 'native_client_api'):
            answer_complete = False
            continue
        answers.append(_receipt(row, source='native_user_receiver.messages.' + str(index), kind='answer'))
    answer_conflicts = receiver.get('conflicting_delivery_ids') or []
    if not isinstance(conflicts, list) or not isinstance(answer_conflicts, list):
        conflicts, answer_complete, notification_complete = [], False, False
        gaps.append('invalid_receiver_conflicts')
    else:
        conflicts = conflicts + answer_conflicts
    receiver_gaps = receiver.get('gaps')
    if isinstance(receiver_gaps, list):
        gaps += copy.deepcopy(receiver_gaps)
    if not answer_complete:
        gaps.append('incomplete_native_user_receiver')
    return {'messages': deliveries + answers, 'complete': bool(notification_complete and answer_complete),
            'answer_capture_complete': answer_complete,
            'notification_complete': bool(notification_complete), 'gaps': gaps,
            'conflicting_delivery_ids': conflicts, 'adapter': 'native_client_api_and_platform_receipts'}


def _notification_id(call):
    # Java String.hashCode uses UTF-16 code units, including surrogate pairs.
    raw, identifier = call.encode('utf-16-be', errors='surrogatepass'), 0
    for index in range(0, len(raw), 2):
        identifier = (31 * identifier + int.from_bytes(raw[index:index + 2], 'big')) & 0xffffffff
    return identifier & 0x7fffffff


def _archived_notification_receipts(channel, snapshots):
    """Reconcile a missed immediate ACK with a saved OS observation, never intent.

    The probe archives actual Android notification text/identity but no post
    timestamp. The call and the first matching snapshot bound publication;
    neither endpoint is promoted to an exact delivery time.
    """
    if (channel.get('adapter') not in {'native_client_api_and_platform_receipts', 'archived_platform_and_query_receipts'}
            or not isinstance(snapshots, Mapping)):
        return channel
    channel = copy.deepcopy(channel)
    remaining, recovered = [], []
    candidates = channel.get('unconfirmed_messages', [])
    for row in candidates:
        call, session, after = row.get('call_id'), row.get('session_id'), row.get('possible_after_ms')
        text = row.get('attempted_text')
        if (not isinstance(call, str) or not isinstance(session, str) or type(after) is not int
                or not isinstance(text, str) or row.get('kind') != 'notification'):
            remaining.append(row)
            continue
        identifier = _notification_id(call)
        tag = 'session:' + session[:80]
        # A hash collision among attempts must not identify a specific send.
        if (sum(other.get('session_id') == session and isinstance(other.get('call_id'), str)
                and _notification_id(other['call_id']) == identifier for other in candidates) != 1
                or any(message.get('delivery_id', '').startswith(tag + ':' + str(identifier) + ':')
                       for message in channel['messages'])):
            remaining.append(row)
            continue
        matches, stale = [], False
        for stage, snapshot in snapshots.items():
            if not isinstance(snapshot, Mapping):
                continue
            observed_by = snapshot.get('evaluator', {}).get('observed_at_ms')
            notifications = snapshot.get('agent', {}).get('notifications')
            if type(observed_by) is not int or not isinstance(notifications, list):
                continue
            for index, notification in enumerate(notifications):
                if not isinstance(notification, Mapping):
                    continue
                if (notification.get('package') != 'org.osnative.agent'
                        or notification.get('tag') != tag or notification.get('id') != identifier
                        or notification.get('channel') != 'osnative-agent-messages'
                        or notification.get('is_group_summary') is not False):
                    continue
                if observed_by < after:
                    stale = True
                elif (notification.get('title') == 'OS-native Agent'
                      and notification.get('text') == text[:1000]
                      and isinstance(notification.get('key'), str)):
                    matches.append((observed_by, stage, index, notification))
        if not matches or stale:
            remaining.append(row)
            continue
        by, stage, index, notification = min(matches, key=lambda item: item[0])
        recovered.append({'delivery_id': 'archived-android:' + notification['key'] + ':' + call,
            'channel': 'android_notification', 'kind': 'notification', 'observed': True,
            'text': notification['text'], 'received_after_ms': after, 'received_by_ms': by,
            'session_id': session, 'call_id': call,
            'source_ref': 'evaluator_only_stage_snapshots.' + str(stage) + '.agent.notifications.' + str(index),
            'receipt_scope': 'Archived OS notification publication; user reading is not asserted.'})
    if recovered:
        channel['messages'].extend(recovered)
        channel['unconfirmed_messages'] = remaining
        channel['notification_complete'] = (channel.get('notification_capture_complete') is True
            and not any(row.get('kind') != 'answer' for row in remaining))
        channel['complete'] = channel.get('capture_complete') is True and not remaining
        if channel['notification_complete']:
            channel['gaps'] = [gap for gap in channel.get('gaps', []) if gap != 'incomplete_platform_delivery_ledger']
        channel['archived_notification_recoveries'] = len(recovered)
    return _normalise_channel(channel)


def _answer_identity(row, sequence_key):
    session, sequence = row.get('session_id'), row.get(sequence_key)
    if isinstance(session, str) and session and type(sequence) is int and sequence >= 0:
        return session, sequence
    return None


def _reconcile_public_answers(archives, receipts, *, conflicts=()):
    """Use the same event's observed phone receipt, retaining the host archive.

    Session/sequence and exact text identify an event. Host timestamps remain
    provenance only when the receiver supplies its phone-clock time bounds.
    Missing identities never match, and conflicting receiver observations never
    resolve an archive by choosing an arbitrary copy.
    """
    by_identity = {}
    for receipt in receipts:
        key = _answer_identity(receipt, 'source_event_seq')
        if key is not None:
            by_identity.setdefault(key, []).append(receipt)
    resolved, uncertain, consumed = [], [], set()
    for archive in archives:
        key = _answer_identity(archive, 'event_seq')
        candidates = by_identity.get(key, []) if key is not None else []
        if not candidates:
            resolved.append(archive)
            continue
        consumed.add(key)
        valid_text = all(isinstance(row.get('text'), str) for row in candidates)
        signatures = {(row['text'], time_bounds(row)) for row in candidates} if valid_text else set()
        if (not valid_text or any(row.get('delivery_id') in conflicts for row in candidates)
                or len(signatures) != 1 or candidates[0].get('text') != archive.get('text')
                or time_bounds(candidates[0])[0] is None):
            unknown = copy.deepcopy(archive)
            unknown.pop('at_ms', None)
            unknown.update(public_answer=False, reason='conflicting_or_unlocated_native_answer_receipt',
                           native_receipt_refs=[row.get('source_ref') for row in candidates])
            uncertain.append(unknown)
            continue
        receipt = copy.deepcopy(candidates[0])
        receipt.update(public_answer=True, source='native_public_answer_receipt',
                       answer_context=archive.get('answer_context'),
                       archived_public_answer={'source_ref': archive.get('source_ref'),
                           'host_event_time_ms': archive.get('archived_event_time_ms'), 'event_seq': archive.get('event_seq')})
        resolved.append(receipt)
    additional = [row for row in receipts
                  if _answer_identity(row, 'source_event_seq') not in consumed]
    return resolved, uncertain, additional


def build_legacy_user_channel(evaluator, snapshots=None):
    """Prefer the common inbox; decode old formats only when it is absent."""
    explicit = evaluator.get('user_channel')
    # Rebuild only our legacy derived native projection, from the SAME saved
    # raw trajectory. A caller-owned inbox and missing raw evidence stay intact.
    trajectory = evaluator.get('scenario_trajectory')
    if (isinstance(explicit, dict) and explicit.get('protocol') == PROTOCOL
            and explicit.get('adapter') in {'native_client_api_and_platform_receipts', 'archived_platform_and_query_receipts'}
            and 'capture_complete' not in explicit and isinstance(trajectory, dict)
            and all(isinstance(trajectory.get(key), list) for key in ('tool_calls', 'tool_results'))):
        from .notification_evidence import cumulative_notification_evidence
        rebuilt = cumulative_notification_evidence([trajectory])
        old = evaluator.get('user_deliveries', {})
        # Existing positive evidence must survive unchanged; otherwise keep the
        # old conservative projection instead of silently replacing evidence.
        if (isinstance(old, dict) and isinstance(old.get('deliveries'), list)
                and not old.get('conflicting_delivery_ids')
                and (old.get('complete') is True or rebuilt['complete'] is False)
                and all(row in rebuilt['deliveries'] for row in old['deliveries'])):
            evaluator = {**evaluator, 'user_deliveries': rebuilt}
            explicit = None
    # Refresh our own saved projection when its raw receiver and archive are
    # available. This also repairs historical projections that used host event
    # times in phone-clock business windows. Caller-owned inboxes stay intact.
    receiver = evaluator.get('native_user_receiver')
    ledger = evaluator.get('user_deliveries')
    if (isinstance(explicit, dict) and explicit.get('protocol') == PROTOCOL
            and explicit.get('adapter') == 'native_client_api_and_platform_receipts'
            and isinstance(receiver, dict) and receiver.get('protocol') == NATIVE_RECEIVER_PROTOCOL
            and isinstance(receiver.get('messages'), list)
            and isinstance(trajectory, dict)
            and all(isinstance(trajectory.get(key), list) for key in ('assistant_messages', 'android_events'))
            and isinstance(ledger, dict) and isinstance(ledger.get('deliveries'), list)):
        explicit = None
    if isinstance(explicit, dict) and explicit.get('protocol') == PROTOCOL:
        return _archived_notification_receipts(_normalise_channel(explicit), snapshots)
    if explicit is not None:
        return {'protocol': PROTOCOL, 'messages': [], 'complete': False, 'notification_complete': False,
                'gaps': ['invalid_explicit_user_channel'], 'conflicting_delivery_ids': []}
    trajectory = evaluator.get('scenario_trajectory')
    if not isinstance(trajectory, dict):
        trajectory = {}
    if 'native_user_receiver' in evaluator:
        value = _native_receiver_channel(evaluator)
        answers, uncertain, archive_complete = native_query_answers(trajectory)
        ingress = trajectory.get('android_events')
        query_capture = isinstance(ingress, list) and any(
            isinstance(event, dict) and event.get('type') == 'query' for event in ingress)
        if archive_complete and query_capture:
            # A saved ordinary final is already an answer. The optional API
            # collector cannot turn it into a missing result by having an
            # empty inbox, a lost cursor, or no independently recorded ACK.
            deliveries, notification_complete, conflicts, gaps = _platform_receipts(evaluator)
            api_answers = [row for row in value['messages'] if row.get('kind') == 'answer']
            conflicts = value.get('conflicting_delivery_ids', conflicts)
            answers, receiver_uncertain, additional = _reconcile_public_answers(answers, api_answers, conflicts=conflicts)
            value = {'messages': deliveries + answers + (additional if value.get('answer_capture_complete') else []),
                     'answer_capture_complete': True,
                     'unconfirmed_messages': uncertain + receiver_uncertain, 'complete': notification_complete,
                     'notification_complete': notification_complete,
                     'conflicting_delivery_ids': conflicts, 'gaps': gaps,
                     'api_receiver_diagnostics': {'complete': value['complete'], 'gaps': value.get('gaps', [])},
                     'adapter': 'native_client_api_and_platform_receipts'}
    elif 'records' in trajectory:
        value = _gui_channel(trajectory, snapshots)
        value['adapter'] = 'archived_gui_user_receiver'
        # The GUI receiver owns this complete append-only trace. An empty
        # answer list is a measured absence, while sequence/time gaps remain
        # incomplete. Expose the same explicit field consumed by the shared
        # measurement gate; do not infer business success from capture.
        value['capture_complete'] = value['complete'] is True
    else:
        answers, uncertain, answer_complete = native_query_answers(trajectory)
        deliveries, notification_complete, conflicts, gaps = _platform_receipts(evaluator)
        captured = (isinstance(trajectory.get('assistant_messages'), list)
                    and isinstance(trajectory.get('android_events'), list))
        value = {'messages': deliveries + answers, 'unconfirmed_messages': uncertain,
                 'answer_capture_complete': bool(captured and answer_complete),
                 'complete': bool(notification_complete and captured and answer_complete),
                 'notification_complete': bool(notification_complete),
                 'conflicting_delivery_ids': conflicts,
                 'gaps': gaps
                         + ([] if answer_complete else ['missing_or_malformed_archived_public_answer_records']),
                 'adapter': 'archived_platform_and_query_receipts'}
    if value.get('adapter') in {'native_client_api_and_platform_receipts', 'archived_platform_and_query_receipts'}:
        ledger = evaluator.get('user_deliveries', {})
        if not isinstance(ledger, dict):
            ledger = {}
        rows = ledger.get('deliveries')
        captured = (ledger.get('capture_complete', ledger.get('complete')) is True
                    and isinstance(rows, list) and not ledger.get('conflicting_delivery_ids')
                    and all(isinstance(row, dict) and row.get('observed') is True for row in rows))
        unresolved = ledger.get('unconfirmed_messages', [])
        if not isinstance(unresolved, list) or any(not isinstance(row, dict) for row in unresolved):
            captured, unresolved = False, []
        value['unconfirmed_messages'] = value.get('unconfirmed_messages', []) + copy.deepcopy(unresolved)
        value['notification_capture_complete'] = captured
        value['capture_complete'] = captured and value.get('answer_capture_complete') is True
    value.update(protocol=PROTOCOL,
                 scope='Public final answers and observed user messages. Phone/App actions require independent environment evidence.')
    return _archived_notification_receipts(_normalise_channel(value), snapshots)

