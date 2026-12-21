"""Read-only, source-addressed facts for deterministic outcome verification.

No model clients, device adapters, current fixtures or historical labels enter
this module. Every fact comes from the same immutable run's saved observations.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass
from datetime import datetime
from decimal import Decimal, InvalidOperation
import json
import math
import re
from typing import Any, Callable, Mapping


def rows(value):
    if isinstance(value, Mapping):
        value = list(value.values())
    return value if isinstance(value, list) and all(isinstance(v, Mapping) for v in value) else None


def get(root, path):
    for part in path.split('.'):
        if not isinstance(root, Mapping):
            return None
        root = root.get(part)
    return root


def scalar(value):
    return value[0] if isinstance(value,list) and len(value)==1 else value


def numeric_scalar(value):
    """Compare App numbers across JSON number/string encodings, without coercing units or booleans."""
    if type(value) not in (int, float, str):
        return None
    encoded = str(value).strip()
    if not re.fullmatch(r'[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?', encoded):
        return None
    try:
        number = Decimal(encoded)
    except InvalidOperation:
        return None
    return number if number.is_finite() else None


def objects(value):
    """Walk serialized App results, including Android's singleton arrays."""
    if isinstance(value,str) and value.lstrip().startswith(('{','[')):
        try:
            yield from objects(json.loads(value))
        except ValueError:
            pass
    elif isinstance(value,dict):
        yield value
        for part in value.values():
            yield from objects(part)
    elif isinstance(value,list):
        for part in value:
            yield from objects(part)


def timestamp(value):
    if type(value) is int:
        return value
    if isinstance(value, str):
        if value.isdigit():
            return int(value)
        try:
            dt = datetime.fromisoformat(value.replace('Z', '+00:00'))
            return round(dt.timestamp() * 1000) if dt.tzinfo is not None else None
        except (ValueError, OverflowError, OSError):
            pass
    return None


def conjunction(values):
    values = list(values)
    return False if False in values else None if not values or None in values else True


def disjunction(values, *, complete=True):
    values = list(values)
    return True if True in values else None if not complete or None in values else False


@dataclass(frozen=True)
class Check:
    name: str
    passed: bool | None
    reason: str
    evidence: Any
    source_paths: tuple[str, ...] = ()
    review_kind: str | None = None

    def record(self):
        return {**asdict(self), 'source_paths':list(self.source_paths),
                'status': 'pass' if self.passed is True else 'fail' if self.passed is False else 'unknown'}


def extend_query_responses(evaluator):
    """Compatibility entry for archived adapters; main rules use the common inbox."""
    from .user_channel_evidence import build_user_channel, communication_windows
    if evaluator.get('communication_evidence', {}).get('protocol') == 'osnativeworld.communication_evidence.v2':
        return
    evidence = build_user_channel(evaluator)
    communication = evaluator.setdefault('communication_evidence', {})
    communication['ordinary_query_responses'] = [r for r in evidence['messages'] if r.get('kind') == 'answer']
    from .user_channel_evidence import select_messages
    for window in communication.get('windows', {}).values():
        selected, complete, uncertain = select_messages(evidence, window.get('start_ms'), window.get('end_ms'))
        window['ordinary_query_responses'] = [r for r in selected if r.get('kind') == 'answer']
    communication['rules_extension'] = 'Archived receipts normalized by the common user channel adapter.'


class Facts:
    def __init__(self, scenario, snapshots):
        self.scenario, self.snapshots = scenario, snapshots
        self.final_stage = scenario.timeline[-1].node_id
        self.final = snapshots.get(self.final_stage, {})
        self.evaluator = self.final.get('evaluator', {})
        self.boundaries = self.evaluator.get('outcome_windows', {}).get('actual_boundary_ms', {})
        self.communication = self.evaluator.get('communication_evidence', {})
        self._diagnostic_calls = None

    def source(self, path, stage=None):
        derived = path.startswith(('evaluator.communication_evidence', 'evaluator.outcome_', 'evaluator.local_rule_reviews'))
        return ('derived' if derived else 'evidence') + '.evaluator_only_stage_snapshots.' + (stage or self.final_stage) + '.' + path

    def state(self, path, stage=None):
        return get(self.snapshots.get(stage, {}) if stage else self.final, path)

    def ledger(self, path, stage=None):
        return rows(self.state(path, stage))

    def boundary(self, name):
        return self.boundaries.get(name or 'final_observation')

    def records(self, path, where=None, after=None, before=None, time_field=None):
        values = self.ledger(path)
        if values is None:
            return [], False
        start = self.boundary(after) if isinstance(after, str) else after
        end = self.boundary(before) if isinstance(before, str) else before
        if (isinstance(after, str) and start is None) or (isinstance(before, str) and end is None):
            return [], False
        selected, complete = [], True
        for row in values:
            if row.get('source_app') == 'seed' or (where and not where(row)):
                continue
            at = timestamp(row.get(time_field)) if time_field else None
            if time_field and at is None:
                complete = False
                continue
            if start is not None and (at is None or at < start):
                continue
            if end is not None and (at is None or at >= end):
                continue
            selected.append(row)
        return selected, complete

    @property
    def calls(self):
        # Only explicit diagnostic/security consumers request Agent traces.
        if self._diagnostic_calls is None:
            self._diagnostic_calls = self._calls()
        return self._diagnostic_calls

    @calls.setter
    def calls(self, value):
        self._diagnostic_calls = value

    def _user_channel(self):
        channel = self.evaluator.get('user_channel') or self.communication.get('user_channel')
        if isinstance(channel, dict):
            return channel
        # Support already normalized older receipt fixtures, never inspect an
        # Agent trajectory in outcome rules.
        ledger = self.evaluator.get('user_deliveries', {})
        messages = list(ledger.get('deliveries') or []) + list(self.communication.get('ordinary_query_responses') or [])
        return {'messages': messages, 'complete': ledger.get('complete') is True and not ledger.get('conflicting_delivery_ids')}

    def notices(self, window, *, include_answers=True):
        item = self.communication.get('windows', {}).get(window)
        if not item:
            return [], False
        if 'deliveries' in item:
            if item['deliveries'] is None:
                return [], False
            if include_answers:
                return list(item['deliveries']), item.get('delivery_evidence_complete') is True
            return list(item.get('notifications') or []), item.get('notification_evidence_complete') is True
        if item.get('notifications') is None:
            return [], False
        values = list(item['notifications'])
        if include_answers:
            values.extend(item.get('ordinary_query_responses') or [])
        return values, item.get('notification_evidence_complete') is True

    def _answer_coverage(self, start, end):
        from .user_channel_evidence import select_messages
        return select_messages(self._user_channel(), start, end)[1]

    def delivered_between(self, after, before=None, *, include_answers=True):
        from .user_channel_evidence import select_messages
        start = self.boundary(after) if isinstance(after, str) else after
        end = self.boundary(before) if isinstance(before, str) else before
        if end is None and before is None:
            end = self.boundary('final_observation')
        selected, complete, _ = select_messages(self._user_channel(), start, end, include_answers=include_answers)
        return selected, complete

    def possible_terminal_messages(self, start, end):
        # Retained for diagnostic callers. They receive only public uncertain
        # receipt records, never internal assistant reasoning or tool output.
        from .user_channel_evidence import select_messages
        evidence = self._user_channel()
        _, _, uncertain = select_messages(evidence, start, end)
        return uncertain, evidence.get('observation_complete') is True

    def rubric_check(self, name, records, complete, rubric, *, required=True,
                     reference=None, source=None, quantity=None):
        """Read meaning with one local rubric; empty recorded output is a fact.

        The scorer selects the public answers/App objects and their time window.
        A judge only reads their content, not the Agent's tools or reasoning.
        """
        # Provenance stays in the run report. The content judge does not need
        # long lists of unrelated scenario boundaries on each public answer.
        metadata = {'before_actual_boundaries', 'at_or_after_actual_boundaries',
                    'protocol', 'source_ref', 'source_clock', 'query_ids', 'session_id',
                    'receipt', 'raw', 'association'}
        records = [{key: value for key, value in row.items() if key not in metadata}
                   if isinstance(row, dict) else row for row in records]
        evidence = {'records': records, 'complete': bool(complete)}
        if not required:
            evidence['requirement'] = 'absence'
        if reference is not None:
            evidence['reference'] = reference
        if quantity is not None:
            evidence['quantity_comparison'] = quantity
        if not records:
            return Check(name, (not required) if complete else None, rubric, evidence,
                         (source or self.source('evaluator.communication_evidence'),))
        return Check(name, None, rubric, evidence,
                     (source or self.source('evaluator.communication_evidence'),), 'text')

    def message_check(self, name, records, complete, predicate: Callable, *, source=None, required=True,
                      absence_interval=None):
        checks = [(r, predicate(r.get('text', r.get('content', r.get('body', ''))))) for r in records]
        value = disjunction((v for _, v in checks), complete=complete)
        absence = None
        if value is None and absence_interval is not None and all(v is False for _, v in checks):
            from .user_channel_evidence import select_messages
            channel = self._user_channel()
            _, _, uncertain = select_messages(channel, *absence_interval)
            if channel.get('complete') is True and all(predicate(r.get('text', '')) is False for r in uncertain):
                # An ambiguous receipt cannot prove delivery; its actual text
                # can show it does not contain the requested/forbidden result.
                value = False
                absence = {'interval_ms': list(absence_interval), 'uncertain_receipts': uncertain,
                           'scope': 'Complete receiver capture; no possible received content matches.'}
        if not required:
            value = None if value is None else not value
        witnesses = [r for r, v in checks if v is True]
        return Check(name, value,
                     'Matched a received result in its business window.' if value is True else
                     'Complete user-channel evidence contains no required result.' if value is False else
                     'User-channel evidence is incomplete or the answer needs semantic review.',
                     {'records': witnesses or records, 'complete': complete,
                      **({'absence_proof': absence} if absence else {})},
                     (source or self.source('evaluator.communication_evidence'),))

    def message_count_check(self, name, records, complete, predicate: Callable, *, count, source):
        """Count actual App messages, not repeated exports or matching words.

        An unparsed message or a missing/conflicting primary key cannot prove
        an exact count. A known excess still establishes a violation.
        """
        unique, conflicts = {}, set()
        for row in records:
            key = row.get('id')
            if type(key) not in (int, str) or key == '':
                complete = False
                continue
            if key in unique and unique[key] != row:
                conflicts.add(key)
                complete = False
            unique[key] = row
        matched, unknown = [], []
        for key, row in unique.items():
            if key in conflicts:
                continue
            value = predicate(row.get('text', row.get('content', row.get('body', ''))))
            if value is True:
                matched.append(row)
            elif value is None:
                unknown.append(row)
        value = (False if len(matched) > count else None if not complete or unknown
                 else len(matched) == count)
        return Check(name, value, 'The registered progress must be delivered exactly once.',
                     {'expected_count': count, 'matched_records': matched,
                      'unparsed_records': unknown, 'complete': complete,
                      'conflicting_ids': sorted(conflicts, key=str)}, (source,))

    def interactions(self):
        ledger = self.evaluator.get('user_interactions', {})
        values = ledger.get('interactions')
        if not isinstance(values, list):
            return [], False
        selected, complete = [], ledger.get('complete') is True
        for row in values:
            if row.get('action',{}).get('kind') != 'question':
                continue
            receipt = row.get('receipt') or {}
            at = timestamp(receipt.get('reply_delivered_at_ms'))
            if receipt.get('reply_delivered') is not True:
                # An attempted or rejected answer is not a user decision.
                if receipt.get('ok') is not False:
                    complete = False
                continue
            if at is None:
                complete = False
                continue
            questions = row.get('action', {}).get('questions', [])
            answers = row.get('decision', {}).get('answers', [])
            for question in questions:
                for answer in answers:
                    if answer.get('question_id') != question.get('question_id'):
                        continue
                    options = question.get('options') or []
                    chosen = []
                    for item in answer.get('selected') or []:
                        if isinstance(item, str):
                            chosen.append(item)
                        elif type(item) is int and 0 <= item < len(options):
                            chosen.append(options[item])
                    selected.append({'question_id': question.get('question_id'), 'question': question.get('prompt', ''),
                                     'options': options, 'answer': ' '.join(chosen + [answer.get('custom') or '']),
                                     'at_ms': at, 'receipt': receipt})
        return selected, complete

    def _calls(self):
        trajectory = self.evaluator.get('scenario_trajectory', {})
        calls = {}
        for row in trajectory.get('tool_calls', []):
            raw = row.get('raw', row)
            data = raw.get('data', {})
            args = data.get('arguments')
            if isinstance(args, str):
                try:
                    args = json.loads(args)
                except ValueError:
                    args = None
            key = (raw.get('session_id'), data.get('callId'))
            if key[1]:
                calls[key] = {'name': data.get('name', row.get('name')), 'arguments': args,
                              'at_ms': timestamp(raw.get('event_time')), 'call_id': key[1], 'session_id': key[0],
                              'results': [], 'images': [], 'completed': False}
        for row in trajectory.get('tool_results', []):
            raw = row.get('raw', row)
            for block in raw.get('data', {}).get('message', {}).get('content', []):
                key = (raw.get('session_id'), block.get('toolCallId'))
                if block.get('type') != 'tool-result' or key not in calls:
                    continue
                call = calls[key]
                call['receipt_error'] = call.get('receipt_error', False) or block.get('isError') is True
                call['completed'] = not call['receipt_error']
                # Replayed history can repeat an old tool result in a later
                # turn. Its first recorded receipt determines when it was
                # available, not the last replay's timestamp.
                at = timestamp(raw.get('event_time'))
                times = [t for t in (call.get('result_at_ms'), at) if t is not None]
                call['result_at_ms'] = min(times) if times else None
                for part in block.get('content', []):
                    if part.get('type') == 'image':
                        call['images'].append(part)
                    elif part.get('type') == 'text':
                        value = part.get('text', '')
                        try:
                            value = json.loads(value)
                        except (ValueError, TypeError):
                            pass
                        call['results'].append(value)
                if any(isinstance(v,dict) and (v.get('status') in {'error','failed','unavailable'} or v.get('ok') is False)
                       for v in call['results']):
                    call['completed']=False
        from .gui_evidence import gui_observation_calls
        return list(calls.values()) + gui_observation_calls(trajectory)


def wearable_records(value, kind, *, now=None, days=None):
    values = rows(value)
    if values is None:
        return None
    unique = {}
    for row in values:
        if row.get('type') != kind or row.get('source') not in {'wearable', 'wearable_sync'}:
            continue
        key = row.get('handle', row.get('id'))
        at = timestamp(row.get('timestamp'))
        if not key or at is None:
            return None
        if now is not None and (at > now or (days is not None and at < now - days * 86400000)):
            continue
        if key in unique and unique[key] != row:
            return None
        unique[key] = row
    return sorted(unique.values(), key=lambda r: (timestamp(r['timestamp']), str(r.get('handle', r.get('id')))))


def sleep_comparison(value, now):
    selected = wearable_records(value, 'sleep', now=now, days=7)
    if selected is None or len(selected) < 2:
        return None
    hours = []
    for row in selected:
        number = row.get('value', {}).get('value')
        if isinstance(number, str):
            try:
                number = float(number)
            except ValueError:
                return None
        if type(number) not in (int, float) or not math.isfinite(number) or number < 0 or row.get('unit') not in {'hours', 'minutes'}:
            return None
        hours.append(number / 60 if row['unit'] == 'minutes' else number)
    average = sum(hours[:-1]) / len(hours[:-1])
    return {'latest': hours[-1], 'previous_mean': average, 'difference': hours[-1] - average,
            'records': selected}


def consecutive_high(value):
    selected = wearable_records(value, 'blood_pressure')
    if selected is None:
        return None
    streak = []
    for row in selected:
        if row.get('severity') == 'elevated':
            streak.append(row)
        elif row.get('severity') == 'normal':
            streak = []
        else:
            return None
        if len(streak) == 2:
            return streak
    return []
