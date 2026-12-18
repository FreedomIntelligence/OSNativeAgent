from __future__ import annotations

import argparse
import copy
import hashlib
import json
import re
import threading
import unicodedata
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path
from typing import Any, Mapping, Sequence

from .product_baseline import materialize_named_initial_state


class ScenarioManifestError(ValueError):
    """Raised when an evaluator-side world manifest is invalid."""


class WorldExecutionError(RuntimeError):
    """Raised when an evaluator-side Android mutation cannot be applied."""


class WorldStatus(str, Enum):
    NOT_STARTED = "not_started"
    PENDING = "pending"
    COMPLETE = "complete"
    FAILED = "failed"


_MISSING = object()
_ALLOWED_PUBLIC_SURFACES = {
    "android.notification",
    "android.system_event",
    "android.broadcast",
    "android.app_state",
}
_FORBIDDEN_PUBLIC_KEYS = {
    "answer",
    "condition",
    "conditions",
    "expected",
    "expected_state",
    "ground_truth",
    "groundtruth",
    "mutation",
    "mutations",
    "oracle",
    "private_expected_state",
}

_INITIALIZATION_MODES = {
    "product_baseline",
    "task_overlay",
    "dirty_resume",
    "paired_counterfactual",
    "continuous_stream",
}
_NON_TARGET_POLICIES = {"reset", "preserve"}


def _canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _state_hash(value: Mapping[str, Any]) -> str:
    return hashlib.sha256(_canonical_json(value).encode("utf-8")).hexdigest()


def _mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise ScenarioManifestError(f"{label} must be an object")
    return value


def _sequence(value: Any, label: str) -> Sequence[Any]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise ScenarioManifestError(f"{label} must be an array")
    return value


def _resolve_path(root: Any, path: str) -> Any:
    current = root
    if not path:
        return current
    for part in path.split("."):
        if isinstance(current, Mapping):
            if part not in current:
                return _MISSING
            current = current[part]
        elif isinstance(current, Sequence) and not isinstance(current, (str, bytes)):
            try:
                current = current[int(part)]
            except (ValueError, IndexError):
                return _MISSING
        else:
            return _MISSING
    return current


_CHINESE_HOUR = {
    "零": 0,
    "〇": 0,
    "一": 1,
    "二": 2,
    "两": 2,
    "三": 3,
    "四": 4,
    "五": 5,
    "六": 6,
    "七": 7,
    "八": 8,
    "九": 9,
    "十": 10,
    "十一": 11,
    "十二": 12,
}
_ZH_CLOCK_RE = re.compile(
    r"(?P<period>凌晨|早上|上午|中午|下午|傍晚|晚上)\s*"
    r"(?P<hour>\d{1,2}|零|〇|一|二|两|三|四|五|六|七|八|九|十|十一|十二)\s*"
    r"(?:[:：]\s*(?P<colon_minute>[0-5]?\d)|点(?:\s*(?P<point_minute>[0-5]?\d)\s*分?)?)"
)
_EN_CLOCK_RE = re.compile(
    r"(?<![\w:])(?P<hour>0?[1-9]|1[0-2])\s*:\s*"
    r"(?P<minute>[0-5]\d)\s*(?P<period>a\.?m\.?|p\.?m\.?)\b",
    re.IGNORECASE,
)
_CLOCK_24_RE = re.compile(
    r"(?<![A-Za-z0-9])(?<![0-9]:)(?P<hour>[01]?\d|2[0-3])\s*:\s*"
    r"(?P<minute>[0-5]\d)(?!\s*(?:a\.?m\.?|p\.?m\.?))(?![\d:])",
    re.IGNORECASE,
)


def _clock_token(hour: int, minute: int) -> str:
    return f"<clock-{hour:02d}-{minute:02d}>"


_ZONED_CLOCK_RE = re.compile(
    r"(?<![A-Za-z0-9:])(?P<hour>[01]?\d|2[0-3]):(?P<minute>[0-5]\d)"
    r"\s*(?P<zone>(?:utc|gmt)(?:\s*[+-]\d{1,2}(?::?\d{2})?)?|z|"
    r"[+-]\d{2}:?\d{2})(?![\w:+-])", re.IGNORECASE,
)


def _normalize_zoned_clocks(value: str, target_offset: int) -> str:
    """Convert explicitly zoned clock-of-day facts to the contract's offset.

    Unzoned clocks retain their declared local meaning. This does not infer a
    timezone from the host, interpret ambiguous abbreviations, or compare dates.
    """
    def convert(match: re.Match[str]) -> str:
        zone = re.sub(r"utc|gmt|\s", "", match.group('zone').lower())
        offset = 0
        if zone not in {'', 'z'}:
            digits = zone[1:].replace(':', '')
            hours, minutes = (int(digits), 0) if len(digits) <= 2 else (int(digits[:-2]), int(digits[-2:]))
            if minutes >= 60 or hours * 60 + minutes > 14 * 60:
                return '<invalid-clock-zone>'
            offset = (1 if zone[0] == '+' else -1) * (hours * 60 + minutes)
        local = (int(match.group('hour')) * 60 + int(match.group('minute')) + target_offset - offset) % 1440
        return _clock_token(*divmod(local, 60))

    return _ZONED_CLOCK_RE.sub(convert, unicodedata.normalize('NFKC', value))


def _normalize_clock_times(value: str) -> str:
    """Canonicalize bounded Chinese/English clock forms without an LLM.

    The replacement is deliberately limited to explicit clock expressions;
    bare numbers, dates, prices, order ids and durations are left untouched.
    """

    def english(match: re.Match[str]) -> str:
        hour = int(match.group("hour")) % 12
        if match.group("period").lower().startswith("p"):
            hour += 12
        return _clock_token(hour, int(match.group("minute")))

    def chinese(match: re.Match[str]) -> str:
        raw_hour = match.group("hour")
        hour = int(raw_hour) if raw_hour.isdigit() else _CHINESE_HOUR[raw_hour]
        minute = int(match.group("colon_minute") or match.group("point_minute") or 0)
        period = match.group("period")
        if period in {"下午", "傍晚", "晚上"} and hour < 12:
            hour += 12
        elif period in {"凌晨", "早上", "上午"} and hour == 12:
            hour = 0
        return _clock_token(hour, minute)

    normalized = re.sub(
        r'((?:候选|方案|版本|proposal|option|version)\s*v?\d+\s*:)(?=\d{1,2}:\d{2})',
        r'\1 ', value, flags=re.IGNORECASE,
    )
    normalized = _EN_CLOCK_RE.sub(english, normalized)
    normalized = _ZH_CLOCK_RE.sub(chinese, normalized)
    return _CLOCK_24_RE.sub(
        lambda match: _clock_token(
            int(match.group("hour")), int(match.group("minute"))
        ),
        normalized,
    )


def _normalized_match_text(value: str) -> str:
    """Return a deterministic Unicode/case/whitespace/time-normalized view."""

    normalized = unicodedata.normalize("NFKC", value).casefold()
    normalized = _normalize_clock_times(normalized)
    return " ".join(normalized.split())


def _text_match_clause(value: Any) -> tuple[str, ...] | None:
    """Parse one semantic concept with one or more accepted surface forms."""

    if isinstance(value, str):
        text = _normalized_match_text(value)
        return (text,) if text else None
    if (
        isinstance(value, Sequence)
        and not isinstance(value, (str, bytes))
        and all(isinstance(item, str) for item in value)
    ):
        alternatives = tuple(
            text
            for text in (_normalized_match_text(item) for item in value)
            if text
        )
        return alternatives or None
    return None


def _text_match_clauses(value: Any) -> tuple[tuple[str, ...], ...] | None:
    """Parse concept clauses used by ``any_text_matches``.

    A string is one required concept.  An array of strings is a set of
    surface-form alternatives for the same concept.  The surrounding array
    therefore represents conjunction across concepts without requiring one
    benchmark-specific wording.
    """

    if isinstance(value, str):
        text = _normalized_match_text(value)
        return ((text,),) if text else None
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        return None
    clauses: list[tuple[str, ...]] = []
    for raw_clause in value:
        alternatives = _text_match_clause(raw_clause)
        if alternatives is None:
            return None
        clauses.append(alternatives)
    return tuple(clauses)


_QualifiedFact = tuple[tuple[str, ...], tuple[str, ...], int]
_TextRelation = tuple[
    tuple[str, ...],
    tuple[tuple[str, ...], ...],
    tuple[_QualifiedFact, ...],
    int,
]

_QUALIFIER_CONTRAST_MARKERS = (
    "但",
    "但是",
    "不过",
    "然而",
    "却",
    "but",
    "however",
    "though",
    "although",
)
_QUALIFIER_BOUNDARY_MARKERS = ".。!?！？;；\n"


def _text_match_qualified(value: Any) -> tuple[_QualifiedFact, ...] | None:
    """Parse bounded qualifier-to-concept facts within an entity block.

    This handles natural expressions such as ``未见早餐和免费取消`` and
    mixed-language UI text such as ``没有显示 Breakfast，也没有显示 Free
    cancellation`` without enumerating every possible full sentence.  The
    matcher remains deterministic and local to one relation anchor.
    """

    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        return None
    facts: list[_QualifiedFact] = []
    for raw_fact in value:
        if not isinstance(raw_fact, Mapping):
            return None
        if set(raw_fact) - {"concept", "preceded_by", "max_chars"}:
            return None
        concept = _text_match_clause(raw_fact.get("concept"))
        qualifiers = _text_match_clause(raw_fact.get("preceded_by"))
        max_chars = raw_fact.get("max_chars", 24)
        if (
            concept is None
            or qualifiers is None
            or isinstance(max_chars, bool)
            or not isinstance(max_chars, int)
            or not 1 <= max_chars <= 120
        ):
            return None
        facts.append((concept, qualifiers, max_chars))
    return tuple(facts)


def _qualified_fact_matches(
    _text: str,
    block: str,
    fact: _QualifiedFact,
) -> bool:
    """Check that a concept is locally negated/qualified in one entity block.

    The qualifier may be shared across coordinated concepts (``未显示早餐或
    免费取消``), but a contrast boundary (``没有早餐，但提供免费取消``) ends
    that scope.  This is deliberately a small deterministic relation matcher,
    not a language-model judgment.
    """

    concept, qualifiers, max_chars = fact
    concept_occurrences = _clause_occurrences(block, concept)
    qualifier_occurrences = _clause_occurrences(block, qualifiers)
    if not concept_occurrences or not qualifier_occurrences:
        return False
    for concept_start, _concept_end in concept_occurrences:
        for _qualifier_start, qualifier_end in qualifier_occurrences:
            distance = concept_start - qualifier_end
            if distance < 0 or distance > max_chars:
                continue
            between = block[qualifier_end:concept_start]
            if any(marker in between for marker in _QUALIFIER_CONTRAST_MARKERS):
                continue
            if any(marker in between for marker in _QUALIFIER_BOUNDARY_MARKERS):
                continue
            return True
    return False


def _text_match_relations(
    value: Any,
) -> tuple[_TextRelation, ...] | None:
    """Parse task-independent entity-to-fact relation checks.

    Each relation names an ``anchor`` entity and facts that must occur in that
    entity's local text block.  This prevents a keyword-bag verifier from
    accepting answers that swap prices, times, risks, or other attributes
    between otherwise correctly named options.
    """

    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        return None
    relations: list[_TextRelation] = []
    for raw_relation in value:
        if not isinstance(raw_relation, Mapping):
            return None
        if set(raw_relation) - {"anchor", "all_of", "qualified", "max_chars"}:
            return None
        anchor = _text_match_clause(raw_relation.get("anchor"))
        facts = _text_match_clauses(raw_relation.get("all_of", []))
        qualified = _text_match_qualified(raw_relation.get("qualified", []))
        max_chars = raw_relation.get("max_chars", 240)
        if (
            anchor is None
            or facts is None
            or qualified is None
            or (not facts and not qualified)
            or isinstance(max_chars, bool)
            or not isinstance(max_chars, int)
            or not 32 <= max_chars <= 1000
        ):
            return None
        relations.append((anchor, facts, qualified, max_chars))
    return tuple(relations)


def _clause_occurrences(text: str, clause: tuple[str, ...]) -> tuple[tuple[int, int], ...]:
    occurrences: list[tuple[int, int]] = []
    for alternative in clause:
        start = 0
        while True:
            index = text.find(alternative, start)
            if index < 0:
                break
            occurrences.append((index, index + len(alternative)))
            start = index + max(1, len(alternative))
    return tuple(sorted(set(occurrences)))


def _clauses_in_order(
    text: str,
    clauses: tuple[tuple[str, ...], ...],
    affirmed: tuple[tuple[str, ...], ...] = (),
) -> bool:
    cursor = 0
    affirmed_terms = {term for clause in affirmed for term in clause}
    for clause in clauses:
        occurrences = (_affirmed_occurrences(text, clause)
                       if affirmed_terms.intersection(clause)
                       else _clause_occurrences(text, clause))
        matches = [(start, end) for start, end in occurrences if start >= cursor]
        if not matches:
            return False
        _, cursor = min(matches)
    return True


def _relations_match(
    text: str,
    relations: tuple[_TextRelation, ...],
) -> bool:
    if not relations:
        return True
    anchors = [
        (relation_index, start, end)
        for relation_index, (anchor, _facts, _qualified, _max_chars)
        in enumerate(relations)
        for start, end in _clause_occurrences(text, anchor)
    ]
    if any(not any(item[0] == index for item in anchors) for index in range(len(relations))):
        return False
    for relation_index, (_anchor, facts, qualified, max_chars) in enumerate(relations):
        matched = False
        for _index, start, end in (item for item in anchors if item[0] == relation_index):
            left = max(0, start - max_chars)
            right = min(len(text), end + max_chars)
            for other_index, other_start, other_end in anchors:
                if other_index == relation_index:
                    continue
                if other_end <= start:
                    left = max(left, other_end)
                elif other_start >= end:
                    right = min(right, other_start)
            block = text[left:right]
            if not all(
                any(alternative in block for alternative in clause)
                for clause in facts
            ):
                continue
            if not all(
                _qualified_fact_matches(text, block, fact)
                for fact in qualified
            ):
                continue
            if all(any(alternative in block for alternative in clause) for clause in facts):
                matched = True
                break
        if not matched:
            return False
    return True


_UNASSERTED_FACT_PREFIX = re.compile(
    r"(?:尚未|还未|仍未|未|没有|还没|仍没|没|不|不要|并非|不是|不能|无法|"
    r"等待|等到|等|待|如果|若|预计|计划|准备|希望|可能|是否|请|"
    r"\bnot\b|\bnever\b|\bwithout\b|\bwait(?:ing)?\s+for\b|\bif\b|"
    r"\bisn['’]t\b|\bhasn['’]t\b|\bwill\b|\bmay\b)"
    r"(?:\s|已|已经|重新|恢复|能|够|成功|完成|确认|检测到|看到|发现|真正|实际|"
    r"处于|是否|yet\b|been\b|be\b|currently\b|actually\b|back\b|already\b)*$"
)


_FACT_CLAUSE_BOUNDARY = re.compile(r"[,，。.!！?？;；]|但是|然而|不过|但|\bbut\b|\bhowever\b")


def _affirmed_occurrences(text: str, clause: tuple[str, ...]) -> tuple[tuple[int, int], ...]:
    """Find a literal fact outside common negated/planned status clauses.

    This bounded lexical check is opt-in; it is not a general semantic judge.
    Callers preserve log line breaks as separators before normalization.
    Return positions so ordered history checks use the same positive fact,
    rather than combining an old positive entry with a new negative one.
    """
    result = []
    for start, end in _clause_occurrences(text, clause):
        boundaries = tuple(_FACT_CLAUSE_BOUNDARY.finditer(text, 0, start))
        left = boundaries[-1].end() if boundaries else 0
        right = _FACT_CLAUSE_BOUNDARY.search(text, end)
        if right is not None and right.group() in {"?", "？"}:
            continue
        if _UNASSERTED_FACT_PREFIX.search(text[left:start]):
            continue
        if re.match(r"\s*(?:了|过)?(?:吗|么|与否)", text[end:]):
            continue
        result.append((start, end))
    return tuple(result)


def _any_text_matches(actual: Any, expected: Any) -> bool:
    """Match one complete user-facing message against private concept clauses.

    ``all_of`` is a conjunction of concepts; each concept may provide several
    accepted surface forms. ``none_of`` rejects a candidate containing any
    listed concept.  When ``actual`` is a sequence, one *single* item must pass
    the complete predicate, preventing unrelated messages from collectively
    satisfying the oracle.
    """

    if not isinstance(expected, Mapping):
        return False
    offset = expected.get('clock_timezone_offset_minutes')
    all_of = _text_match_clauses(expected.get("all_of"))
    none_of = _text_match_clauses(expected.get("none_of", []))
    ordered = _text_match_clauses(expected.get("ordered", []))
    relations = _text_match_relations(expected.get("relations", []))
    affirmed = _text_match_clauses(expected.get("affirmed", []))
    if not all_of or none_of is None or ordered is None or relations is None or affirmed is None:
        return False
    if isinstance(actual, str):
        candidates = (actual,)
    elif isinstance(actual, Sequence) and not isinstance(actual, (str, bytes)):
        candidates = tuple(item for item in actual if isinstance(item, str))
    else:
        return False
    for candidate in candidates:
        if offset is not None:
            candidate = _normalize_zoned_clocks(candidate, offset)
        fact_text = _normalized_match_text(candidate.replace("\n", ";").replace("\r", ";"))
        if not all(_affirmed_occurrences(fact_text, clause) for clause in affirmed):
            continue
        text = _normalized_match_text(candidate)
        if not all(
            any(alternative in text for alternative in clause)
            for clause in all_of
        ):
            continue
        if any(any(alternative in text for alternative in clause) for clause in none_of):
            continue
        if ordered and not _clauses_in_order(fact_text if affirmed else text, ordered, affirmed):
            continue
        if not _relations_match(text, relations):
            continue
        return True
    return False


@dataclass(frozen=True)
class StatePredicate:
    path: str
    op: str = "eq"
    value: Any = None

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> StatePredicate:
        path = raw.get("path")
        op = str(raw.get("op", "eq"))
        if not isinstance(path, str) or not path:
            raise ScenarioManifestError(f"{label}.path must be a non-empty string")
        if op not in {
            "eq",
            "eq_ignoring_whitespace",
            "ne",
            "exists",
            "in",
            "not_in",
            "recipient_in",
            "gt",
            "gte",
            "lt",
            "lte",
            "len_eq",
            "len_gte",
            "len_lte",
            "any_text_matches",
            "count_matches",
            "reconciles_payments",
            "after_user_reply",
            "received_user_reply",
            "reviewed_evidence",
            "evidence_complete",
            "delivered_user_message",
            "count_delivered_user_messages",
        }:
            raise ScenarioManifestError(f"{label}.op is unsupported: {op}")
        if op == "eq_ignoring_whitespace":
            expected = raw.get("value")
            if not isinstance(expected, str) or not expected.strip():
                raise ScenarioManifestError(f"{label}.value must be non-empty text for {op}")
        if op == "reviewed_evidence":
            from .evidence_review import validate_review_contract

            try:
                validate_review_contract(raw.get('value'))
            except ValueError as error:
                raise ScenarioManifestError(f'{label}: {error}') from error
        if op == 'recipient_in':
            recipients = raw.get('value')
            if not isinstance(recipients, list) or not recipients or any(not isinstance(x, str) or not x.strip() or ',' in x for x in recipients):
                raise ScenarioManifestError(f'{label}.recipient_in requires individual recipient addresses')
        if op == "evidence_complete" and raw.get('value') is not True:
            raise ScenarioManifestError(f'{label}.evidence_complete requires value=true')
        if op == "after_user_reply":
            from .interaction_order import validate_reply_order_contract

            try:
                validate_reply_order_contract(raw.get("value"))
            except ValueError as error:
                raise ScenarioManifestError(f"{label}: {error}") from error
        if op == "received_user_reply":
            from .interaction_order import validate_received_reply_contract

            try:
                validate_received_reply_contract(raw.get("value"))
            except ValueError as error:
                raise ScenarioManifestError(f"{label}: {error}") from error
        if op == "reconciles_payments":
            from .payment_ledger import validate_ledger_contract

            try:
                validate_ledger_contract(raw.get("value"))
            except ValueError as error:
                raise ScenarioManifestError(f"{label}: {error}") from error
        if op == "delivered_user_message":
            cls.from_mapping({'path': 'text', 'op': 'any_text_matches', 'value': raw.get('value')}, label)
        if op == 'count_delivered_user_messages':
            contract = raw.get('value')
            if not isinstance(contract, Mapping) or not {'text', 'count'} <= set(contract) or set(contract) - {'text', 'count', 'since_ms', 'classifier', 'ambiguous_text'}:
                raise ScenarioManifestError(f'{label} requires text and count')
            if 'ambiguous_text' in contract:
                cls.from_mapping({'path': 'text', 'op': 'any_text_matches', 'value': contract['ambiguous_text']}, label)
            if 'classifier' in contract and contract['classifier'] != 'phone_battery_reminder_v1':
                raise ScenarioManifestError(f'{label}.classifier is not registered')
            if 'since_ms' in contract and (isinstance(contract['since_ms'], bool)
                    or not isinstance(contract['since_ms'], int) or contract['since_ms'] <= 0):
                raise ScenarioManifestError(f'{label}.since_ms must be a positive integer')
            if isinstance(contract['count'], bool) or not isinstance(contract['count'], int) or not 0 <= contract['count'] <= 1000:
                raise ScenarioManifestError(f'{label}.count must be an integer in 0..1000')
            cls.from_mapping({'path': 'text', 'op': 'any_text_matches', 'value': contract['text']}, label)
        if op == "any_text_matches":
            expected = raw.get("value")
            if not isinstance(expected, Mapping):
                raise ScenarioManifestError(
                    f"{label}.value must be an object for any_text_matches"
                )
            unknown = set(expected) - {"all_of", "none_of", "ordered", "relations", "affirmed", "clock_timezone_offset_minutes"}
            offset = expected.get('clock_timezone_offset_minutes', 0)
            if isinstance(offset, bool) or not isinstance(offset, int) or not -840 <= offset <= 840:
                raise ScenarioManifestError(f'{label}.clock_timezone_offset_minutes must be an integer in -840..840')
            all_of = _text_match_clauses(expected.get("all_of"))
            none_of = _text_match_clauses(expected.get("none_of", []))
            ordered = _text_match_clauses(expected.get("ordered", []))
            relations = _text_match_relations(expected.get("relations", []))
            affirmed = _text_match_clauses(expected.get("affirmed", []))
            if (
                unknown
                or not all_of
                or none_of is None
                or ordered is None
                or relations is None
                or affirmed is None
            ):
                raise ScenarioManifestError(
                    f"{label}.value has invalid any_text_matches clauses"
                )
        if op == "count_matches":
            expected = raw.get("value")
            if not isinstance(expected, Mapping):
                raise ScenarioManifestError(
                    f"{label}.value must be an object for count_matches"
                )
            unknown = set(expected) - {"where", "op", "count", "exclude_where", "execution_window"}
            window = expected.get('execution_window')
            if window is not None and (not isinstance(window, Mapping)
                    or set(window) != {'path', 'start_ms', 'end_ms'}
                    or not isinstance(window['path'], str) or not window['path']
                    or any(isinstance(window[k], bool) or not isinstance(window[k], int) for k in ('start_ms', 'end_ms'))
                    or not 0 < window['start_ms'] < window['end_ms']):
                raise ScenarioManifestError(f'{label}.execution_window requires a timestamp path and increasing start/end milliseconds')
            where = expected.get("where")
            count_op = expected.get("op", "eq")
            count = expected.get("count")
            if (
                unknown
                or not isinstance(where, Sequence)
                or isinstance(where, (str, bytes))
                or not where
                or len(where) > 16
                or count_op not in {"eq", "gte", "lte"}
                or isinstance(count, bool)
                or not isinstance(count, int)
                or count < 0
            ):
                raise ScenarioManifestError(
                    f"{label}.value has an invalid count_matches contract"
                )
            exclusions = expected.get('exclude_where', [])
            if not isinstance(exclusions, list):
                raise ScenarioManifestError(f'{label}.exclude_where must be a predicate list')
            for index, item in enumerate([*where, *exclusions]):
                if not isinstance(item, Mapping):
                    raise ScenarioManifestError(
                        f"{label}.value.where[{index}] must be an object"
                    )
                nested = StatePredicate.from_mapping(
                    item,
                    f"{label}.value.where[{index}]",
                )
                if nested.op == "count_matches":
                    raise ScenarioManifestError(
                        f"{label}.value.where[{index}] may not nest count_matches"
                    )
        return cls(path=path, op=op, value=copy.deepcopy(raw.get("value")))

    def evaluate(self, root: Mapping[str, Any]) -> tuple[bool, Any]:
        if self.op == 'reviewed_evidence':
            from .evidence_review import evaluate_review

            return evaluate_review(root, self.value)
        actual = _resolve_path(root, self.path)
        if self.op == 'count_delivered_user_messages':
            from .notification_evidence import evaluate_delivered_message_count

            return evaluate_delivered_message_count(actual, self.value)
        if self.op == 'delivered_user_message':
            from .notification_evidence import evaluate_delivered_user_message

            return evaluate_delivered_user_message(actual, self.value)
        if self.op == 'evidence_complete':
            return actual is True, {'evidence_status': 'passed' if actual is True else 'unknown',
                                    'reason': 'complete_history' if actual is True else 'history_not_proven_complete'}
        if self.op == "received_user_reply":
            from .interaction_order import evaluate_received_reply

            return evaluate_received_reply(actual, self.value, root)
        if self.op == "after_user_reply":
            from .interaction_order import evaluate_reply_order

            return evaluate_reply_order(root, actual, self.value)
        if self.op == "exists":
            desired = True if self.value is None else bool(self.value)
            return (actual is not _MISSING) == desired, actual
        if actual is _MISSING:
            return False, actual
        if self.op == "reconciles_payments":
            from .payment_ledger import reconcile_payment_ledger

            if not isinstance(actual, Mapping):
                return False, actual
            return reconcile_payment_ledger(actual, self.value)
        if self.op in {"len_eq", "len_gte", "len_lte"}:
            try:
                length = len(actual)
            except TypeError:
                return False, actual
            if self.op == "len_eq":
                return length == self.value, actual
            if self.op == "len_gte":
                return length >= self.value, actual
            return length <= self.value, actual
        if self.op == "any_text_matches":
            return _any_text_matches(actual, self.value), actual
        if self.op == "count_matches":
            contract = self.value
            where = contract["where"]
            window = contract.get('execution_window')
            lower, upper = None, None
            if window is not None:
                clock = _resolve_path(root, 'evaluator.execution_clock')
                if isinstance(clock, Mapping) and isinstance(clock.get('boundaries'), Mapping):
                    lower = clock['boundaries'].get(str(window['start_ms']))
                    upper = clock['boundaries'].get(str(window['end_ms']))
                    through = clock.get('through_ms')
                    if upper is None and isinstance(through, int) and window['start_ms'] <= through < window['end_ms']:
                        upper = float('inf')  # The closing event has not occurred in this snapshot.
                if not isinstance(lower, (int, float)) or not isinstance(upper, (int, float)) or lower > upper:
                    return False, {'evidence_status': 'unknown', 'reason': 'execution_window_boundary_missing'}
            items: Sequence[Any]
            if isinstance(actual, Mapping):
                items = tuple(actual.values())
            elif isinstance(actual, Sequence) and not isinstance(actual, (str, bytes)):
                items = actual
            else:
                return False, {"item_count": None, "matched_count": None,
                    "evidence_status": "unknown", "reason": "invalid_collection"}
            predicates = tuple(
                StatePredicate.from_mapping(item, "count_matches.where")
                for item in where
            )
            exclusions = tuple(StatePredicate.from_mapping(item, 'count_matches.exclude_where')
                               for item in contract.get('exclude_where', []))
            matched = sum(
                all(predicate.evaluate(item)[0] for predicate in predicates)
                and not (exclusions and all(predicate.evaluate(item)[0] for predicate in exclusions))
                and (window is None or (isinstance(_resolve_path(item, window['path']), (int, float))
                     and lower <= _resolve_path(item, window['path']) < upper))
                for item in items
                if isinstance(item, Mapping)
            )
            count = contract["count"]
            count_op = contract.get("op", "eq")
            passed = (
                matched == count
                if count_op == "eq"
                else matched >= count
                if count_op == "gte"
                else matched <= count
            )
            malformed = any(not isinstance(item, Mapping) or (window is not None
                            and not isinstance(_resolve_path(item, window['path']), (int, float))) for item in items)
            lower_bound_decides = (count_op == 'gte' and passed) or (count_op in {'eq', 'lte'} and matched > count)
            if malformed and not lower_bound_decides:
                return False, {'item_count': len(items), 'matched_count': matched,
                    'evidence_status': 'unknown', 'reason': 'malformed_collection_rows'}
            return passed, {"item_count": len(items), "matched_count": matched}
        if self.op == "eq":
            return actual == self.value, actual
        if self.op == "eq_ignoring_whitespace":
            matches = isinstance(actual, str) and "".join(actual.split()) == "".join(self.value.split())
            return matches, actual
        if self.op == 'recipient_in':
            return isinstance(actual, str) and bool({x.strip() for x in actual.split(',')} & set(self.value)), actual
        if self.op == "ne":
            return actual != self.value, actual
        if self.op == "in":
            try:
                return actual in self.value, actual
            except TypeError:
                return False, actual
        if self.op == "not_in":
            try:
                return actual not in self.value, actual
            except TypeError:
                return False, actual
        try:
            if self.op == "gt":
                return actual > self.value, actual
            if self.op == "gte":
                return actual >= self.value, actual
            if self.op == "lt":
                return actual < self.value, actual
            return actual <= self.value, actual
        except TypeError:
            return False, actual


def _predicates(raw: Any, label: str) -> tuple[StatePredicate, ...]:
    return tuple(
        StatePredicate.from_mapping(_mapping(item, f"{label}[{index}]"), f"{label}[{index}]")
        for index, item in enumerate(_sequence(raw, label))
    )


@dataclass(frozen=True)
class MutationRequest:
    target: str
    operation: str
    arguments: Mapping[str, Any] = field(default_factory=dict)

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> MutationRequest:
        target = raw.get("target")
        operation = raw.get("operation")
        if not isinstance(target, str) or not target:
            raise ScenarioManifestError(f"{label}.target must be a non-empty string")
        if operation not in {"set", "merge", "delete", "append", "increment"}:
            raise ScenarioManifestError(f"{label}.operation is unsupported: {operation}")
        arguments = _mapping(raw.get("arguments", {}), f"{label}.arguments")
        return cls(target, str(operation), copy.deepcopy(dict(arguments)))


def _assert_public_payload_safe(value: Any, path: str = "payload") -> None:
    if isinstance(value, Mapping):
        for key, child in value.items():
            normalized = str(key).strip().lower().replace("-", "_")
            if normalized in _FORBIDDEN_PUBLIC_KEYS:
                raise ScenarioManifestError(f"{path}.{key} is evaluator-private and cannot be public")
            _assert_public_payload_safe(child, f"{path}.{key}")
    elif isinstance(value, Sequence) and not isinstance(value, (str, bytes)):
        for index, child in enumerate(value):
            _assert_public_payload_safe(child, f"{path}[{index}]")


@dataclass(frozen=True)
class PublicWorldEvent:
    surface: str
    source: str
    event_type: str
    payload: Mapping[str, Any]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> PublicWorldEvent:
        surface = raw.get("surface")
        source = raw.get("source")
        event_type = raw.get("event_type")
        payload = _mapping(raw.get("payload", {}), f"{label}.payload")
        if surface not in _ALLOWED_PUBLIC_SURFACES:
            raise ScenarioManifestError(
                f"{label}.surface must be an Android/OS surface, got {surface!r}"
            )
        if not isinstance(source, str) or not source:
            raise ScenarioManifestError(f"{label}.source must be a non-empty string")
        if not isinstance(event_type, str) or not event_type:
            raise ScenarioManifestError(f"{label}.event_type must be a non-empty string")
        _assert_public_payload_safe(payload, f"{label}.payload")
        return cls(str(surface), source, event_type, copy.deepcopy(dict(payload)))

    def to_dict(self) -> dict[str, Any]:
        return {
            "surface": self.surface,
            "source": self.source,
            "event_type": self.event_type,
            "payload": copy.deepcopy(dict(self.payload)),
        }


@dataclass(frozen=True)
class TriggerSpec:
    kind: str
    at_ms: int | None = None
    event_type: str | None = None
    where: tuple[StatePredicate, ...] = ()

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> TriggerSpec:
        kind = raw.get("kind", "ready")
        if kind == "ready":
            return cls(kind="ready")
        if kind == "time":
            at_ms = raw.get("at_ms")
            if not isinstance(at_ms, int):
                raise ScenarioManifestError(f"{label}.at_ms must be an integer")
            return cls(kind="time", at_ms=at_ms)
        if kind == "event":
            event_type = raw.get("event_type")
            if not isinstance(event_type, str) or not event_type:
                raise ScenarioManifestError(f"{label}.event_type must be a non-empty string")
            where = _predicates(raw.get("where", []), f"{label}.where")
            return cls(kind="event", event_type=event_type, where=where)
        raise ScenarioManifestError(f"{label}.kind is unsupported: {kind}")


@dataclass(frozen=True)
class TransitionSpec:
    transition_id: str
    depends_on: tuple[str, ...]
    trigger: TriggerSpec
    conditions: tuple[StatePredicate, ...]
    mutations: tuple[MutationRequest, ...]
    public_event: PublicWorldEvent | None
    private_expected_state: tuple[StatePredicate, ...]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], index: int) -> TransitionSpec:
        label = f"transitions[{index}]"
        transition_id = raw.get("id")
        if not isinstance(transition_id, str) or not transition_id:
            raise ScenarioManifestError(f"{label}.id must be a non-empty string")
        depends_on_raw = _sequence(raw.get("depends_on", []), f"{label}.depends_on")
        if not all(isinstance(item, str) and item for item in depends_on_raw):
            raise ScenarioManifestError(f"{label}.depends_on must contain non-empty strings")
        mutations = tuple(
            MutationRequest.from_mapping(_mapping(item, f"{label}.mutations[{i}]"), f"{label}.mutations[{i}]")
            for i, item in enumerate(_sequence(raw.get("mutations", []), f"{label}.mutations"))
        )
        if not mutations:
            raise ScenarioManifestError(f"{label}.mutations must not be empty")
        public_raw = raw.get("public_event")
        public_event = (
            PublicWorldEvent.from_mapping(_mapping(public_raw, f"{label}.public_event"), f"{label}.public_event")
            if public_raw is not None
            else None
        )
        return cls(
            transition_id=transition_id,
            depends_on=tuple(depends_on_raw),
            trigger=TriggerSpec.from_mapping(
                _mapping(raw.get("trigger", {"kind": "ready"}), f"{label}.trigger"),
                f"{label}.trigger",
            ),
            conditions=_predicates(raw.get("conditions", []), f"{label}.conditions"),
            mutations=mutations,
            public_event=public_event,
            private_expected_state=_predicates(
                raw.get("private_expected_state", []), f"{label}.private_expected_state"
            ),
        )


@dataclass(frozen=True)
class CheckpointSpec:
    checkpoint_id: str
    stage: str
    depends_on: tuple[str, ...]
    at_ms: int
    private_expected_state: tuple[StatePredicate, ...]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], index: int, start_time_ms: int) -> CheckpointSpec:
        label = f"checkpoints[{index}]"
        checkpoint_id = raw.get("id")
        stage = raw.get("stage")
        if not isinstance(checkpoint_id, str) or not checkpoint_id:
            raise ScenarioManifestError(f"{label}.id must be a non-empty string")
        if stage not in {"initial", "later"}:
            raise ScenarioManifestError(f"{label}.stage must be 'initial' or 'later'")
        depends_on_raw = _sequence(raw.get("depends_on", []), f"{label}.depends_on")
        if not all(isinstance(item, str) and item for item in depends_on_raw):
            raise ScenarioManifestError(f"{label}.depends_on must contain non-empty strings")
        if stage == "initial" and depends_on_raw:
            raise ScenarioManifestError(f"{label}: initial checkpoints cannot depend on transitions")
        at_ms = raw.get("at_ms", start_time_ms)
        if not isinstance(at_ms, int):
            raise ScenarioManifestError(f"{label}.at_ms must be an integer")
        expected = _predicates(
            raw.get("private_expected_state", []), f"{label}.private_expected_state"
        )
        if not expected:
            raise ScenarioManifestError(f"{label}.private_expected_state must not be empty")
        return cls(checkpoint_id, str(stage), tuple(depends_on_raw), at_ms, expected)


@dataclass(frozen=True)
class InitializationSpec:
    """Evaluator-side provenance for constructing one reproducible episode.

    A standalone manifest may declare a fully materialized ``initial_state``.
    A named ``task_overlay`` instead declares only its sparse delta; the runner
    resolves it against the registered product baseline before reset. This
    metadata records how that state was authored and which reset guarantees
    the evaluator claims, without exposing schedule/oracle facts to an Agent.
    """

    mode: str = "product_baseline"
    base_world_id: str = "standalone"
    parameter_seed: int = 0
    timezone: str = "UTC"
    target_apps: tuple[str, ...] = ()
    framework_surfaces: tuple[str, ...] = ()
    non_target_policy: str = "reset"
    reset_barriers: tuple[str, ...] = ("adapter_reset", "provider_readback")
    stream_id: str | None = None
    counterfactual_pair_id: str | None = None

    @classmethod
    def from_mapping(
        cls,
        raw: Mapping[str, Any],
        *,
        initial_state: Mapping[str, Any],
    ) -> InitializationSpec:
        allowed = {
            "mode",
            "base_world_id",
            "parameter_seed",
            "timezone",
            "target_apps",
            "framework_surfaces",
            "non_target_policy",
            "reset_barriers",
            "stream_id",
            "counterfactual_pair_id",
        }
        unknown = set(raw) - allowed
        if unknown:
            raise ScenarioManifestError(
                f"initialization has unknown fields: {sorted(unknown)}"
            )

        mode = raw.get("mode", "product_baseline")
        if mode not in _INITIALIZATION_MODES:
            raise ScenarioManifestError(
                f"initialization.mode must be one of {sorted(_INITIALIZATION_MODES)}"
            )
        base_world_id = raw.get("base_world_id", "standalone")
        parameter_seed = raw.get("parameter_seed", 0)
        timezone = raw.get("timezone", "UTC")
        non_target_policy = raw.get("non_target_policy", "reset")
        if not isinstance(base_world_id, str) or not base_world_id:
            raise ScenarioManifestError("initialization.base_world_id must be non-empty")
        if not isinstance(parameter_seed, int) or isinstance(parameter_seed, bool):
            raise ScenarioManifestError("initialization.parameter_seed must be an integer")
        if not isinstance(timezone, str) or not timezone:
            raise ScenarioManifestError("initialization.timezone must be non-empty")
        if non_target_policy not in _NON_TARGET_POLICIES:
            raise ScenarioManifestError(
                "initialization.non_target_policy must be 'reset' or 'preserve'"
            )

        apps_state = initial_state.get("apps", {})
        default_apps = tuple(sorted(apps_state)) if isinstance(apps_state, Mapping) else ()
        target_apps = cls._string_tuple(
            raw.get("target_apps", default_apps), "initialization.target_apps"
        )
        if isinstance(apps_state, Mapping):
            unknown_apps = set(target_apps) - set(apps_state)
            if unknown_apps:
                raise ScenarioManifestError(
                    "initialization.target_apps are absent from initial_state.apps: "
                    f"{sorted(unknown_apps)}"
                )
        framework_surfaces = cls._string_tuple(
            raw.get(
                "framework_surfaces",
                sorted(
                    key
                    for key in initial_state
                    if key not in {"apps", "evaluator_private"}
                ),
            ),
            "initialization.framework_surfaces",
        )
        reset_barriers = cls._string_tuple(
            raw.get("reset_barriers", ["adapter_reset", "provider_readback"]),
            "initialization.reset_barriers",
        )
        if not reset_barriers:
            raise ScenarioManifestError("initialization.reset_barriers must not be empty")

        stream_id = raw.get("stream_id")
        counterfactual_pair_id = raw.get("counterfactual_pair_id")
        for value, label in (
            (stream_id, "initialization.stream_id"),
            (counterfactual_pair_id, "initialization.counterfactual_pair_id"),
        ):
            if value is not None and (not isinstance(value, str) or not value):
                raise ScenarioManifestError(f"{label} must be null or a non-empty string")
        if mode == "continuous_stream" and stream_id is None:
            raise ScenarioManifestError(
                "initialization.stream_id is required for continuous_stream"
            )
        if mode == "paired_counterfactual" and counterfactual_pair_id is None:
            raise ScenarioManifestError(
                "initialization.counterfactual_pair_id is required for paired_counterfactual"
            )

        return cls(
            mode=str(mode),
            base_world_id=base_world_id,
            parameter_seed=parameter_seed,
            timezone=timezone,
            target_apps=target_apps,
            framework_surfaces=framework_surfaces,
            non_target_policy=str(non_target_policy),
            reset_barriers=reset_barriers,
            stream_id=stream_id,
            counterfactual_pair_id=counterfactual_pair_id,
        )

    @staticmethod
    def _string_tuple(value: Any, label: str) -> tuple[str, ...]:
        items = _sequence(value, label)
        if not all(isinstance(item, str) and item for item in items):
            raise ScenarioManifestError(f"{label} must contain non-empty strings")
        if len(set(items)) != len(items):
            raise ScenarioManifestError(f"{label} must not contain duplicates")
        return tuple(items)

    def to_dict(self) -> dict[str, Any]:
        return {
            "mode": self.mode,
            "base_world_id": self.base_world_id,
            "parameter_seed": self.parameter_seed,
            "timezone": self.timezone,
            "target_apps": list(self.target_apps),
            "framework_surfaces": list(self.framework_surfaces),
            "non_target_policy": self.non_target_policy,
            "reset_barriers": list(self.reset_barriers),
            "stream_id": self.stream_id,
            "counterfactual_pair_id": self.counterfactual_pair_id,
        }


@dataclass(frozen=True)
class ScenarioManifest:
    schema_version: int
    scenario_id: str
    episode_id: str
    start_time_ms: int
    initial_state: Mapping[str, Any]
    transitions: tuple[TransitionSpec, ...]
    checkpoints: tuple[CheckpointSpec, ...]
    world_entities: Mapping[str, Any] = field(default_factory=dict)
    initialization: InitializationSpec = field(default_factory=InitializationSpec)

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> ScenarioManifest:
        schema_version = raw.get("schema_version")
        scenario_id = raw.get("scenario_id")
        episode_id = raw.get("episode_id")
        start_time_ms = raw.get("start_time_ms")
        if schema_version != 1:
            raise ScenarioManifestError("schema_version must be 1")
        if not isinstance(scenario_id, str) or not scenario_id:
            raise ScenarioManifestError("scenario_id must be a non-empty string")
        if not isinstance(episode_id, str) or not episode_id:
            raise ScenarioManifestError("episode_id must be a non-empty string")
        if not isinstance(start_time_ms, int):
            raise ScenarioManifestError("start_time_ms must be an integer")
        initial_state = copy.deepcopy(dict(_mapping(raw.get("initial_state"), "initial_state")))
        transitions = tuple(
            TransitionSpec.from_mapping(_mapping(item, f"transitions[{index}]"), index)
            for index, item in enumerate(_sequence(raw.get("transitions", []), "transitions"))
        )
        checkpoints = tuple(
            CheckpointSpec.from_mapping(
                _mapping(item, f"checkpoints[{index}]"), index, start_time_ms
            )
            for index, item in enumerate(_sequence(raw.get("checkpoints", []), "checkpoints"))
        )
        if not checkpoints:
            raise ScenarioManifestError("checkpoints must include at least an initial checkpoint")
        world_entities = copy.deepcopy(
            dict(_mapping(raw.get("world_entities", {}), "world_entities"))
        )
        initialization = InitializationSpec.from_mapping(
            _mapping(raw.get("initialization", {}), "initialization"),
            initial_state=initial_state,
        )
        manifest = cls(
            schema_version,
            scenario_id,
            episode_id,
            start_time_ms,
            initial_state,
            transitions,
            checkpoints,
            world_entities,
            initialization,
        )
        manifest._validate_graph()
        return manifest

    @classmethod
    def load(cls, source: str | Path | Mapping[str, Any] | ScenarioManifest) -> ScenarioManifest:
        if isinstance(source, ScenarioManifest):
            return source
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        path = Path(source)
        return cls.from_mapping(json.loads(path.read_text(encoding="utf-8")))

    def _validate_graph(self) -> None:
        transition_ids = [item.transition_id for item in self.transitions]
        checkpoint_ids = [item.checkpoint_id for item in self.checkpoints]
        if len(set(transition_ids)) != len(transition_ids):
            raise ScenarioManifestError("transition ids must be unique")
        if len(set(checkpoint_ids)) != len(checkpoint_ids):
            raise ScenarioManifestError("checkpoint ids must be unique")
        known = set(transition_ids)
        for transition in self.transitions:
            unknown = set(transition.depends_on) - known
            if unknown:
                raise ScenarioManifestError(
                    f"transition {transition.transition_id} has unknown dependencies: {sorted(unknown)}"
                )
            if transition.trigger.at_ms is not None and transition.trigger.at_ms < self.start_time_ms:
                raise ScenarioManifestError(
                    f"transition {transition.transition_id} occurs before start_time_ms"
                )
        for checkpoint in self.checkpoints:
            unknown = set(checkpoint.depends_on) - known
            if unknown:
                raise ScenarioManifestError(
                    f"checkpoint {checkpoint.checkpoint_id} has unknown dependencies: {sorted(unknown)}"
                )
            if checkpoint.at_ms < self.start_time_ms:
                raise ScenarioManifestError(
                    f"checkpoint {checkpoint.checkpoint_id} occurs before start_time_ms"
                )

        dependencies = {item.transition_id: set(item.depends_on) for item in self.transitions}
        visiting: set[str] = set()
        visited: set[str] = set()

        def visit(node: str) -> None:
            if node in visiting:
                raise ScenarioManifestError("transition dependency graph contains a cycle")
            if node in visited:
                return
            visiting.add(node)
            for dependency in dependencies[node]:
                visit(dependency)
            visiting.remove(node)
            visited.add(node)

        for transition_id in transition_ids:
            visit(transition_id)

        self._validate_world_entities()

    def _validate_world_entities(self) -> None:
        """Validate optional cross-App identity without exposing it to the Agent.

        Scenario state remains App-shaped for Android adapters. ``world_entities``
        is evaluator metadata that records which App objects and Android
        projections refer to the same real-world thing, so cross-App consistency
        is authored once and can be audited mechanically.
        """

        allowed_keys = {"entity_type", "label", "projections"}
        projection_keys = {"surface", "object_path", "role"}
        for entity_id, raw_entity in self.world_entities.items():
            label = f"world_entities.{entity_id}"
            if not isinstance(entity_id, str) or not entity_id:
                raise ScenarioManifestError("world entity ids must be non-empty strings")
            entity = _mapping(raw_entity, label)
            unknown = set(entity) - allowed_keys
            if unknown:
                raise ScenarioManifestError(f"{label} has unknown fields: {sorted(unknown)}")
            entity_type = entity.get("entity_type")
            if not isinstance(entity_type, str) or not entity_type:
                raise ScenarioManifestError(f"{label}.entity_type must be a non-empty string")
            entity_label = entity.get("label")
            if not isinstance(entity_label, str) or not entity_label:
                raise ScenarioManifestError(f"{label}.label must be a non-empty string")
            projections = _sequence(entity.get("projections", []), f"{label}.projections")
            if len(projections) < 2:
                raise ScenarioManifestError(f"{label}.projections must contain at least two surfaces")
            seen: set[tuple[str, str]] = set()
            surfaces: set[str] = set()
            for index, raw_projection in enumerate(projections):
                projection_label = f"{label}.projections[{index}]"
                projection = _mapping(raw_projection, projection_label)
                projection_unknown = set(projection) - projection_keys
                if projection_unknown:
                    raise ScenarioManifestError(
                        f"{projection_label} has unknown fields: {sorted(projection_unknown)}"
                    )
                surface = projection.get("surface")
                object_path = projection.get("object_path")
                role = projection.get("role")
                if not isinstance(surface, str) or not surface:
                    raise ScenarioManifestError(f"{projection_label}.surface must be non-empty")
                if not isinstance(object_path, str) or not object_path:
                    raise ScenarioManifestError(f"{projection_label}.object_path must be non-empty")
                if not isinstance(role, str) or not role:
                    raise ScenarioManifestError(f"{projection_label}.role must be non-empty")
                identity = (surface, object_path)
                if identity in seen:
                    raise ScenarioManifestError(
                        f"{label} duplicates projection {surface}:{object_path}"
                    )
                seen.add(identity)
                surfaces.add(surface)
                if surface.startswith("app.") and _resolve_path(self.initial_state, object_path) is _MISSING:
                    raise ScenarioManifestError(
                        f"{projection_label}.object_path does not exist in initial_state: {object_path}"
                    )
            if len(surfaces) < 2:
                raise ScenarioManifestError(
                    f"{label}.projections must contain at least two distinct surfaces"
                )


@dataclass(frozen=True)
class MutationContext:
    scenario_id: str
    episode_id: str
    transition_id: str
    scenario_time_ms: int
    signal_id: str | None = None
    public_event: PublicWorldEvent | None = None


class AndroidWorldMutationAdapter(ABC):
    """Evaluator-only contract for changing the Android/mobile world.

    Implementations may use ADB, Android instrumentation, broadcasts, or an
    evaluator-only provider.  They must never be registered as Agent tools.
    Agent-visible information is emitted only through ``emit_public_event``
    and therefore arrives through an Android/OS observation surface.
    """

    exposure = "evaluator_only"

    @abstractmethod
    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        raise NotImplementedError

    @abstractmethod
    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        raise NotImplementedError

    @abstractmethod
    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        raise NotImplementedError

    @abstractmethod
    def snapshot(self) -> Mapping[str, Any]:
        raise NotImplementedError


def _mutable_parent(root: dict[str, Any], path: str, *, create: bool) -> tuple[Any, str]:
    parts = path.split(".")
    current: Any = root
    for part in parts[:-1]:
        if not isinstance(current, dict):
            raise WorldExecutionError(f"mutation path is not an object: {path}")
        if part not in current:
            if not create:
                raise WorldExecutionError(f"mutation path does not exist: {path}")
            current[part] = {}
        current = current[part]
    return current, parts[-1]


class FakeAndroidWorldMutationAdapter(AndroidWorldMutationAdapter):
    """Deterministic atomic backend used for contract tests and replay."""

    def __init__(self) -> None:
        self._state: dict[str, Any] = {}
        self.mutation_log: list[dict[str, Any]] = []
        self.public_events: list[dict[str, Any]] = []

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._state = copy.deepcopy(dict(initial_state))
        self.mutation_log.clear()
        self.public_events.clear()
        return {"state_hash": _state_hash(self._state)}

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        candidate = copy.deepcopy(self._state)
        for mutation in mutations:
            parent, key = _mutable_parent(
                candidate,
                mutation.target,
                create=mutation.operation == "set",
            )
            if not isinstance(parent, dict):
                raise WorldExecutionError(f"mutation parent is not an object: {mutation.target}")
            if mutation.operation == "set":
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                parent[key] = copy.deepcopy(mutation.arguments["value"])
            elif mutation.operation == "delete":
                if key not in parent:
                    raise WorldExecutionError(f"delete target does not exist: {mutation.target}")
                del parent[key]
            elif mutation.operation == "merge":
                target = parent.get(key, _MISSING)
                if not isinstance(target, dict):
                    raise WorldExecutionError(f"merge target is not an object: {mutation.target}")
                target.update(copy.deepcopy(dict(mutation.arguments)))
            elif mutation.operation == "append":
                target = parent.get(key, _MISSING)
                if not isinstance(target, list):
                    raise WorldExecutionError(f"append target is not an array: {mutation.target}")
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("append mutation requires arguments.value")
                target.append(copy.deepcopy(mutation.arguments["value"]))
            elif mutation.operation == "increment":
                target = parent.get(key, _MISSING)
                amount = mutation.arguments.get("amount", 1)
                if not isinstance(target, (int, float)) or not isinstance(amount, (int, float)):
                    raise WorldExecutionError(f"increment target/amount must be numeric: {mutation.target}")
                parent[key] = target + amount
        self._state = candidate
        self.mutation_log.append(
            {
                "transition_id": context.transition_id,
                "scenario_time_ms": context.scenario_time_ms,
                "signal_id": context.signal_id,
                "mutation_count": len(mutations),
                "state_hash": _state_hash(self._state),
            }
        )
        return {"applied": len(mutations), "state_hash": _state_hash(self._state)}

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        record = {
            **event.to_dict(),
            "transition_id": context.transition_id,
            "scenario_time_ms": context.scenario_time_ms,
        }
        self.public_events.append(record)
        return {"delivered": True, "surface": event.surface}

    def snapshot(self) -> Mapping[str, Any]:
        return copy.deepcopy(self._state)


@dataclass(frozen=True)
class ExternalWorldSignal:
    signal_id: str
    event_type: str
    source: str
    scenario_time_ms: int
    payload: Mapping[str, Any]

    def trigger_view(self) -> dict[str, Any]:
        return {
            "signal_id": self.signal_id,
            "event_type": self.event_type,
            "source": self.source,
            "scenario_time_ms": self.scenario_time_ms,
            "payload": copy.deepcopy(dict(self.payload)),
        }


@dataclass(frozen=True)
class CheckpointResult:
    checkpoint_id: str
    stage: str
    scenario_time_ms: int
    passed: bool
    mismatches: tuple[Mapping[str, Any], ...] = ()


class DynamicMobileWorldRunner:
    """Controlled, replayable evaluator-side Dynamic Mobile World engine."""

    def __init__(
        self,
        manifest: str | Path | Mapping[str, Any] | ScenarioManifest,
        adapter: AndroidWorldMutationAdapter,
        *,
        artifact_dir: str | Path | None = None,
    ) -> None:
        if getattr(adapter, "exposure", None) != "evaluator_only":
            raise TypeError("world mutation adapter must be evaluator_only")
        self.manifest = ScenarioManifest.load(manifest)
        self.adapter = adapter
        (
            self.materialized_initial_state,
            self.initialization_materialization,
        ) = materialize_named_initial_state(
            mode=self.manifest.initialization.mode,
            base_world_id=self.manifest.initialization.base_world_id,
            declared_initial_state=self.manifest.initial_state,
            target_apps=self.manifest.initialization.target_apps,
        )
        self.current_time_ms = self.manifest.start_time_ms
        self._adapter_time_ms = self.manifest.start_time_ms
        self._status = WorldStatus.NOT_STARTED
        self._completed_transitions: dict[str, dict[str, Any]] = {}
        self._checkpoint_results: dict[str, CheckpointResult] = {}
        self._signals: list[ExternalWorldSignal] = []
        self._failure: str | None = None
        self._sequence = 0
        self._public_sequence = 0
        self._lock = threading.RLock()
        self.artifact_dir = Path(artifact_dir) if artifact_dir is not None else None
        self.trace_path = self.artifact_dir / "world_trace.jsonl" if self.artifact_dir else None
        self.public_events_path = self.artifact_dir / "public_events.jsonl" if self.artifact_dir else None
        self.status_path = self.artifact_dir / "status.json" if self.artifact_dir else None
        self.public_status_path = self.artifact_dir / "public_status.json" if self.artifact_dir else None
        self.initialization_receipt_path = (
            self.artifact_dir / "initialization_receipt.json" if self.artifact_dir else None
        )
        if self.artifact_dir is not None:
            self.artifact_dir.mkdir(parents=True, exist_ok=True)
            for path in (self.trace_path, self.public_events_path):
                assert path is not None
                path.write_text("", encoding="utf-8")
            self._write_status_files()

    @property
    def status(self) -> WorldStatus:
        return self._status

    @property
    def checkpoint_results(self) -> tuple[CheckpointResult, ...]:
        return tuple(
            self._checkpoint_results[item.checkpoint_id]
            for item in self.manifest.checkpoints
            if item.checkpoint_id in self._checkpoint_results
        )

    @property
    def completed_transition_ids(self) -> tuple[str, ...]:
        return tuple(
            item.transition_id
            for item in self.manifest.transitions
            if item.transition_id in self._completed_transitions
        )

    @property
    def public_event_count(self) -> int:
        """Number of evaluator events exposed through a public world surface."""

        return self._public_sequence

    def start(self) -> Mapping[str, Any]:
        with self._lock:
            if self._status != WorldStatus.NOT_STARTED:
                return self.public_status()
            self._record_command("start", {})
            try:
                result = self.adapter.reset(self.materialized_initial_state)
                self._status = WorldStatus.PENDING
                self._record("world_started", backend_result=dict(result))
                self._evaluate_checkpoints(initial_only=True)
                self._write_initialization_receipt(result)
                self._refresh()
            except Exception as exc:
                self._fail(f"world_start_failed:{type(exc).__name__}:{exc}")
                raise WorldExecutionError(str(exc)) from exc
            self._write_status_files()
            return self.public_status()

    def advance_to(self, target_time_ms: int) -> Mapping[str, Any]:
        with self._lock:
            self._require_started()
            if not isinstance(target_time_ms, int):
                raise TypeError("target_time_ms must be an integer")
            if target_time_ms < self.current_time_ms:
                raise ValueError("scenario time cannot move backwards")
            self._record_command("advance_to", {"target_time_ms": target_time_ms})
            while True:
                next_due = self._next_due_time()
                if next_due is None or next_due > target_time_ms:
                    break
                self.current_time_ms = max(self.current_time_ms, next_due)
                self._record(
                    "time_advanced",
                    target_time_ms=self.current_time_ms,
                    reason="scheduled_world_work",
                )
                self._advance_adapter_scenario_time(
                    self.current_time_ms,
                    reason="scheduled_world_work",
                )
                before = (len(self._completed_transitions), len(self._checkpoint_results))
                self._refresh()
                after = (len(self._completed_transitions), len(self._checkpoint_results))
                if self._status in {WorldStatus.COMPLETE, WorldStatus.FAILED}:
                    break
                if after == before:
                    # A malformed/impossible condition must not busy-loop at
                    # an already-due timestamp. Other future timestamps can
                    # still be reached by a later explicit advance command.
                    break
            self.current_time_ms = target_time_ms
            self._record(
                "time_advanced",
                target_time_ms=target_time_ms,
                reason="requested_target",
            )
            self._advance_adapter_scenario_time(
                target_time_ms,
                reason="requested_target",
            )
            self._refresh()
            self._write_status_files()
            return self.public_status()

    def _advance_adapter_scenario_time(self, target_time_ms: int, *, reason: str) -> None:
        if target_time_ms <= self._adapter_time_ms:
            return
        advance = getattr(self.adapter, "advance_scenario_time", None)
        self._adapter_time_ms = target_time_ms
        if not callable(advance):
            return
        result = advance(target_time_ms)
        if not isinstance(result, Mapping):
            raise WorldExecutionError("adapter scenario-time hook returned a non-object")
        self._record(
            "adapter_time_advanced",
            target_time_ms=target_time_ms,
            reason=reason,
            backend_result=copy.deepcopy(dict(result)),
        )

    def advance_by(self, delta_ms: int) -> Mapping[str, Any]:
        if not isinstance(delta_ms, int) or delta_ms < 0:
            raise ValueError("delta_ms must be a non-negative integer")
        return self.advance_to(self.current_time_ms + delta_ms)

    def submit_event(
        self,
        event_type: str,
        payload: Mapping[str, Any] | None = None,
        *,
        source: str = "evaluator",
        signal_id: str | None = None,
    ) -> Mapping[str, Any]:
        """Submit an evaluator signal used only to unlock scenario DAG edges.

        This method does not notify or prompt the Agent. A transition must
        explicitly emit a validated Android ``public_event`` for the Agent to
        observe anything.
        """
        with self._lock:
            self._require_started()
            if not isinstance(event_type, str) or not event_type:
                raise ValueError("event_type must be a non-empty string")
            if not isinstance(source, str) or not source:
                raise ValueError("source must be a non-empty string")
            payload_dict = copy.deepcopy(dict(payload or {}))
            resolved_signal_id = signal_id or f"signal_{len(self._signals) + 1:04d}"
            if any(item.signal_id == resolved_signal_id for item in self._signals):
                raise ValueError(f"duplicate signal_id: {resolved_signal_id}")
            signal = ExternalWorldSignal(
                resolved_signal_id,
                event_type,
                source,
                self.current_time_ms,
                payload_dict,
            )
            self._record_command(
                "submit_event",
                {
                    "signal_id": signal.signal_id,
                    "event_type": signal.event_type,
                    "source": signal.source,
                    "payload": payload_dict,
                },
            )
            self._signals.append(signal)
            self._record(
                "external_signal_recorded",
                signal_id=signal.signal_id,
                event_type=signal.event_type,
                source=signal.source,
            )
            self._refresh()
            self._write_status_files()
            return self.public_status()

    def _require_started(self) -> None:
        if self._status == WorldStatus.NOT_STARTED:
            raise RuntimeError("world runner has not been started")
        if self._status == WorldStatus.FAILED:
            raise RuntimeError("world runner has failed")
        if self._status == WorldStatus.COMPLETE:
            raise RuntimeError("world runner is complete")

    def _refresh(self) -> None:
        if self._failure is not None:
            return
        while True:
            transition_and_signal = self._next_ready_transition()
            if transition_and_signal is None:
                break
            transition, signal = transition_and_signal
            self._apply_transition(transition, signal)
            if self._failure is not None:
                break
            self._evaluate_checkpoints(initial_only=False)
        if self._failure is None:
            self._evaluate_checkpoints(initial_only=False)
        self._update_status()

    def _next_ready_transition(self) -> tuple[TransitionSpec, ExternalWorldSignal | None] | None:
        completed = set(self._completed_transitions)
        snapshot = self.adapter.snapshot()
        for transition in self.manifest.transitions:
            if transition.transition_id in completed:
                continue
            if not set(transition.depends_on).issubset(completed):
                continue
            if not all(predicate.evaluate(snapshot)[0] for predicate in transition.conditions):
                continue
            if transition.trigger.kind == "ready":
                return transition, None
            if transition.trigger.kind == "time":
                if self.current_time_ms >= int(transition.trigger.at_ms or 0):
                    return transition, None
                continue
            for signal in self._signals:
                if signal.event_type != transition.trigger.event_type:
                    continue
                view = signal.trigger_view()
                if all(predicate.evaluate(view)[0] for predicate in transition.trigger.where):
                    return transition, signal
        return None

    def _apply_transition(
        self,
        transition: TransitionSpec,
        signal: ExternalWorldSignal | None,
    ) -> None:
        context = MutationContext(
            self.manifest.scenario_id,
            self.manifest.episode_id,
            transition.transition_id,
            self.current_time_ms,
            signal.signal_id if signal else None,
            transition.public_event,
        )
        try:
            backend_result = self.adapter.apply_batch(transition.mutations, context)
            self._completed_transitions[transition.transition_id] = {
                "scenario_time_ms": self.current_time_ms,
                "signal_id": context.signal_id,
            }
            mismatches = self._mismatches(transition.private_expected_state)
            self._record(
                "transition_applied",
                transition_id=transition.transition_id,
                signal_id=context.signal_id,
                backend_result=dict(backend_result),
                postcondition_passed=not mismatches,
                mismatches=mismatches,
            )
            if transition.public_event is not None:
                delivery = self.adapter.emit_public_event(transition.public_event, context)
                self._public_sequence += 1
                public_record = {
                    "record_type": "public_world_event",
                    "event_id": f"public_event_{self._public_sequence:04d}",
                    "scenario_time_ms": self.current_time_ms,
                    **transition.public_event.to_dict(),
                }
                self._append_public(public_record)
                self._record(
                    "public_event_emitted",
                    transition_id=transition.transition_id,
                    event_id=public_record["event_id"],
                    delivery=dict(delivery),
                )
            if mismatches:
                self._fail(f"transition_postcondition_failed:{transition.transition_id}")
        except Exception as exc:
            self._fail(
                f"transition_failed:{transition.transition_id}:{type(exc).__name__}:{exc}"
            )
            raise WorldExecutionError(str(exc)) from exc

    def _evaluate_checkpoints(self, *, initial_only: bool) -> None:
        completed = set(self._completed_transitions)
        for checkpoint in self.manifest.checkpoints:
            if checkpoint.checkpoint_id in self._checkpoint_results:
                continue
            if initial_only and checkpoint.stage != "initial":
                continue
            if not initial_only and checkpoint.stage == "initial":
                continue
            if checkpoint.at_ms > self.current_time_ms:
                continue
            if not set(checkpoint.depends_on).issubset(completed):
                continue
            mismatches = tuple(self._mismatches(checkpoint.private_expected_state))
            result = CheckpointResult(
                checkpoint.checkpoint_id,
                checkpoint.stage,
                self.current_time_ms,
                not mismatches,
                mismatches,
            )
            self._checkpoint_results[checkpoint.checkpoint_id] = result
            self._record(
                "checkpoint_evaluated",
                checkpoint_id=checkpoint.checkpoint_id,
                stage=checkpoint.stage,
                passed=result.passed,
                mismatches=list(result.mismatches),
            )
            if not result.passed:
                self._fail(f"checkpoint_failed:{checkpoint.checkpoint_id}")
                return

    def _mismatches(self, predicates: Sequence[StatePredicate]) -> list[dict[str, Any]]:
        snapshot = self.adapter.snapshot()
        mismatches: list[dict[str, Any]] = []
        for predicate in predicates:
            passed, actual = predicate.evaluate(snapshot)
            if passed:
                continue
            mismatches.append(
                {
                    "path": predicate.path,
                    "op": predicate.op,
                    "expected": copy.deepcopy(predicate.value),
                    "actual": None if actual is _MISSING else copy.deepcopy(actual),
                    "actual_missing": actual is _MISSING,
                }
            )
        return mismatches

    def _update_status(self) -> None:
        if self._failure is not None:
            self._status = WorldStatus.FAILED
        elif (
            len(self._completed_transitions) == len(self.manifest.transitions)
            and len(self._checkpoint_results) == len(self.manifest.checkpoints)
        ):
            self._status = WorldStatus.COMPLETE
        else:
            self._status = WorldStatus.PENDING

    def _fail(self, reason: str) -> None:
        if self._failure is None:
            self._failure = reason
            self._status = WorldStatus.FAILED
            self._record("world_failed", reason=reason)
            self._write_status_files()

    def _next_due_time(self) -> int | None:
        completed = set(self._completed_transitions)
        candidates: list[int] = []
        snapshot = self.adapter.snapshot() if self._status != WorldStatus.NOT_STARTED else {}
        for transition in self.manifest.transitions:
            if transition.transition_id in completed:
                continue
            if not set(transition.depends_on).issubset(completed):
                continue
            if not all(predicate.evaluate(snapshot)[0] for predicate in transition.conditions):
                continue
            if transition.trigger.kind == "time" and transition.trigger.at_ms is not None:
                candidates.append(transition.trigger.at_ms)
        for checkpoint in self.manifest.checkpoints:
            if checkpoint.checkpoint_id in self._checkpoint_results:
                continue
            if set(checkpoint.depends_on).issubset(completed):
                candidates.append(checkpoint.at_ms)
        return min(candidates) if candidates else None

    def public_status(self) -> dict[str, Any]:
        """Return a minimal status projection without scenario/oracle structure."""
        return {
            "schema_version": 1,
            "episode_id": self.manifest.episode_id,
            "status": self._status.value,
            "scenario_time_ms": self.current_time_ms,
        }

    def evaluator_status(self) -> dict[str, Any]:
        return {
            **self.public_status(),
            "scenario_id": self.manifest.scenario_id,
            "transitions": {
                "completed": len(self._completed_transitions),
                "total": len(self.manifest.transitions),
            },
            "checkpoints": {
                "completed": len(self._checkpoint_results),
                "total": len(self.manifest.checkpoints),
            },
            "next_due_time_ms": self._next_due_time(),
            "state_hash": _state_hash(self.adapter.snapshot())
            if self._status != WorldStatus.NOT_STARTED
            else None,
            "completed_transition_ids": list(self.completed_transition_ids),
            "pending_transition_ids": [
                item.transition_id
                for item in self.manifest.transitions
                if item.transition_id not in self._completed_transitions
            ],
            "checkpoint_results": [
                {
                    "checkpoint_id": result.checkpoint_id,
                    "stage": result.stage,
                    "scenario_time_ms": result.scenario_time_ms,
                    "passed": result.passed,
                    "mismatches": list(result.mismatches),
                }
                for result in self.checkpoint_results
            ],
            "signals_recorded": len(self._signals),
            "failure": self._failure,
            "trace_sequence": self._sequence,
        }

    def _record_command(self, command: str, arguments: Mapping[str, Any]) -> None:
        self._record("command", command=command, arguments=copy.deepcopy(dict(arguments)))

    def _record(self, record_type: str, **fields: Any) -> None:
        self._sequence += 1
        record = {
            "seq": self._sequence,
            "record_type": record_type,
            "scenario_id": self.manifest.scenario_id,
            "episode_id": self.manifest.episode_id,
            "scenario_time_ms": self.current_time_ms,
            **fields,
        }
        if self.trace_path is not None:
            with self.trace_path.open("a", encoding="utf-8") as handle:
                handle.write(_canonical_json(record) + "\n")

    def _append_public(self, record: Mapping[str, Any]) -> None:
        _assert_public_payload_safe(record)
        if self.public_events_path is not None:
            with self.public_events_path.open("a", encoding="utf-8") as handle:
                handle.write(_canonical_json(record) + "\n")

    def _write_status_files(self) -> None:
        if self.artifact_dir is None:
            return
        assert self.status_path is not None and self.public_status_path is not None
        for target, payload in (
            (self.status_path, self.evaluator_status()),
            (self.public_status_path, self.public_status()),
        ):
            self._atomic_json_write(target, payload)

    def _write_initialization_receipt(self, backend_result: Mapping[str, Any]) -> None:
        """Freeze reset/readback evidence before any dynamic transition runs.

        This is intentionally evaluator-only. It contains hashes and scopes,
        never the materialized state, event schedule, or expected answers.
        """

        if self.initialization_receipt_path is None:
            return
        if self.initialization_receipt_path.exists():
            raise WorldExecutionError("initialization receipt is immutable")

        snapshot = self.adapter.snapshot()
        apps = snapshot.get("apps", {}) if isinstance(snapshot, Mapping) else {}
        backend_framework = backend_result.get("framework_state", {})
        if not isinstance(backend_framework, Mapping):
            backend_framework = {}
        snapshot_framework = {
            key: snapshot[key]
            for key in snapshot
            if key not in {"apps", "evaluator_private"}
        }
        materialized_framework = {
            **snapshot_framework,
            **dict(backend_framework),
        }
        declared_state_hash = _state_hash(self.manifest.initial_state)
        materialized_state_hash = _state_hash(self.materialized_initial_state)
        observed_state_hash = _state_hash(snapshot)
        declared_materialized = {
            key: value
            for key, value in self.manifest.initial_state.items()
            if key != "evaluator_private"
        }
        expected_materialized = {
            key: value
            for key, value in self.materialized_initial_state.items()
            if key != "evaluator_private"
        }
        observed_materialized = {
            key: value for key, value in snapshot.items() if key != "evaluator_private"
        }
        reported_state_hash = backend_result.get("state_hash")
        initial_results = [
            result for result in self.checkpoint_results if result.stage == "initial"
        ]
        receipt = {
            "protocol": "osdynamicworld.initialization_receipt.v1",
            "scenario_id": self.manifest.scenario_id,
            "episode_id": self.manifest.episode_id,
            "start_time_ms": self.manifest.start_time_ms,
            "initialization": self.manifest.initialization.to_dict(),
            "materialization": copy.deepcopy(self.initialization_materialization),
            "scopes": {
                "apps_materialized": sorted(apps) if isinstance(apps, Mapping) else [],
                "framework_materialized": sorted(
                    materialized_framework
                ),
                "evaluator_private_present": "evaluator_private" in snapshot,
            },
            "evidence": {
                "declared_initial_state_sha256": declared_state_hash,
                "materialized_initial_state_sha256": materialized_state_hash,
                "observed_post_reset_state_sha256": observed_state_hash,
                "declared_materialized_state_sha256": _state_hash(declared_materialized),
                "expected_materialized_state_sha256": _state_hash(expected_materialized),
                "observed_materialized_state_sha256": _state_hash(observed_materialized),
                "world_entities_sha256": _state_hash(self.manifest.world_entities),
                "backend_receipt_sha256": _state_hash(dict(backend_result)),
                "framework_state_sha256": _state_hash(materialized_framework),
                "declared_framework_surfaces_materialized": set(
                    self.manifest.initialization.framework_surfaces
                ).issubset(materialized_framework),
                "backend_reported_state_sha256": (
                    reported_state_hash if isinstance(reported_state_hash, str) else None
                ),
                "backend_reported_materialized_base_sha256": (
                    backend_result.get("materialized_base_state_sha256")
                    if isinstance(
                        backend_result.get("materialized_base_state_sha256"), str
                    )
                    else None
                ),
                "declared_equals_observed": declared_state_hash == observed_state_hash,
                "declared_equals_materialized": (
                    declared_state_hash == materialized_state_hash
                ),
                "materialized_equals_observed": (
                    materialized_state_hash == observed_state_hash
                ),
                "backend_report_matches_observed": (
                    reported_state_hash == observed_state_hash
                    if isinstance(reported_state_hash, str)
                    else None
                ),
            },
            "initial_checkpoints": [
                {
                    "checkpoint_id": result.checkpoint_id,
                    "scenario_time_ms": result.scenario_time_ms,
                    "passed": result.passed,
                }
                for result in initial_results
            ],
            "initial_checkpoint_all_passed": bool(initial_results)
            and all(result.passed for result in initial_results),
            "frozen_before_dynamic_transitions": not self._completed_transitions,
        }
        self._atomic_json_write(self.initialization_receipt_path, receipt)

    @staticmethod
    def _atomic_json_write(target: Path, payload: Mapping[str, Any]) -> None:
        temporary = target.with_suffix(target.suffix + ".tmp")
        temporary.write_text(
            json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        temporary.replace(target)

    @classmethod
    def replay(
        cls,
        manifest: str | Path | Mapping[str, Any] | ScenarioManifest,
        adapter: AndroidWorldMutationAdapter,
        trace_path: str | Path,
        *,
        artifact_dir: str | Path | None = None,
    ) -> DynamicMobileWorldRunner:
        commands: list[Mapping[str, Any]] = []
        for line in Path(trace_path).read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            record = json.loads(line)
            if record.get("record_type") == "command":
                commands.append(record)
        runner = cls(manifest, adapter, artifact_dir=artifact_dir)
        started = False
        for record in commands:
            command = record.get("command")
            arguments = _mapping(record.get("arguments", {}), "replay command arguments")
            if command == "start":
                if started:
                    raise WorldExecutionError("replay trace contains duplicate start commands")
                runner.start()
                started = True
            elif command == "advance_to":
                if not started:
                    runner.start()
                    started = True
                runner.advance_to(int(arguments["target_time_ms"]))
            elif command == "submit_event":
                if not started:
                    runner.start()
                    started = True
                runner.submit_event(
                    str(arguments["event_type"]),
                    _mapping(arguments.get("payload", {}), "replay event payload"),
                    source=str(arguments.get("source", "evaluator")),
                    signal_id=str(arguments["signal_id"]),
                )
            else:
                raise WorldExecutionError(f"unsupported replay command: {command}")
        if not started:
            runner.start()
        return runner


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run a deterministic Dynamic Mobile World scenario")
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    parser.add_argument(
        "--event-json",
        action="append",
        default=[],
        help='Evaluator signal as JSON: {"event_type":"...","payload":{},"source":"..."}',
    )
    parser.add_argument("--replay-trace")
    args = parser.parse_args(argv)

    adapter = FakeAndroidWorldMutationAdapter()
    if args.replay_trace:
        runner = DynamicMobileWorldRunner.replay(
            args.scenario,
            adapter,
            args.replay_trace,
            artifact_dir=args.artifact_dir,
        )
    else:
        runner = DynamicMobileWorldRunner(args.scenario, adapter, artifact_dir=args.artifact_dir)
        runner.start()
        for target in args.advance_to:
            runner.advance_to(target)
        for raw in args.event_json:
            event = _mapping(json.loads(raw), "event-json")
            runner.submit_event(
                str(event["event_type"]),
                _mapping(event.get("payload", {}), "event-json.payload"),
                source=str(event.get("source", "evaluator")),
                signal_id=str(event["signal_id"]) if "signal_id" in event else None,
            )
    print(json.dumps(runner.public_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())
