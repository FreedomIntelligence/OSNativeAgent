from __future__ import annotations

"""Trace-derived build specifications for Dynamic Mobile World Apps.

The benchmark execution manifest answers *what happens in the world*.  This
module answers a different, equally important question: *why did we build
these App surfaces and flows?*  It turns ordinary exploratory-use episodes
into a deterministic page inventory and weighted transition graph, while
keeping provenance and evidence hashes attached to every observation.

The format intentionally stores labels and hashes rather than raw screenshots.
Raw captures may contain personal data and remain in a separately governed
evidence bundle.
"""

import argparse
import hashlib
import json
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence


class RealityTraceError(ValueError):
    """Raised when a reality trace or generated build specification is invalid."""


TRACE_PROTOCOL = "osdynamicworld.reality_trace.v1"
SPEC_PROTOCOL = "osdynamicworld.app_build_spec.v1"
ALLOWED_SOURCE_KINDS = {"real_app", "current_dynamicworld", "synthetic_smoke"}
ALLOWED_COLLECTION_METHODS = {
    "instrumented_trace",
    "historical_capture_reconstruction",
    "manual_walkthrough",
}
ALLOWED_ACTION_KINDS = {
    "launch",
    "tap",
    "long_press",
    "type",
    "swipe",
    "back",
    "system",
    "observe",
}


def _canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _sha256_json(value: Any) -> str:
    return hashlib.sha256(_canonical_json(value).encode("utf-8")).hexdigest()


def _need_string(mapping: Mapping[str, Any], key: str, where: str) -> str:
    value = mapping.get(key)
    if not isinstance(value, str) or not value.strip():
        raise RealityTraceError(f"{where}.{key} must be a non-empty string")
    return value.strip()


def _need_int(mapping: Mapping[str, Any], key: str, where: str) -> int:
    value = mapping.get(key)
    if isinstance(value, bool) or not isinstance(value, int):
        raise RealityTraceError(f"{where}.{key} must be an integer")
    return value


def _string_list(value: Any, where: str, *, allow_empty: bool = True) -> tuple[str, ...]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise RealityTraceError(f"{where} must be an array of strings")
    result: list[str] = []
    for index, item in enumerate(value):
        if not isinstance(item, str) or not item.strip():
            raise RealityTraceError(f"{where}[{index}] must be a non-empty string")
        result.append(item.strip())
    if not allow_empty and not result:
        raise RealityTraceError(f"{where} must not be empty")
    return tuple(result)


@dataclass(frozen=True)
class RealityTraceStep:
    timestamp_ms: int
    page_type: str
    action_kind: str
    action_target: str
    capture_ref: str
    screenshot_sha256: str
    visible_entities: tuple[str, ...]
    mutable_effects: tuple[str, ...]

    @classmethod
    def from_mapping(
        cls, raw: Mapping[str, Any], *, where: str, previous_timestamp: int | None
    ) -> "RealityTraceStep":
        timestamp_ms = _need_int(raw, "timestamp_ms", where)
        if timestamp_ms < 0:
            raise RealityTraceError(f"{where}.timestamp_ms must be non-negative")
        if previous_timestamp is not None and timestamp_ms < previous_timestamp:
            raise RealityTraceError(f"{where}.timestamp_ms must be monotonic")
        page_type = _need_string(raw, "page_type", where)
        action_kind = _need_string(raw, "action_kind", where)
        if action_kind not in ALLOWED_ACTION_KINDS:
            raise RealityTraceError(
                f"{where}.action_kind must be one of {sorted(ALLOWED_ACTION_KINDS)}"
            )
        action_target = str(raw.get("action_target", "")).strip()
        capture_ref = _need_string(raw, "capture_ref", where)
        screenshot_sha256 = _need_string(raw, "screenshot_sha256", where).lower()
        if len(screenshot_sha256) != 64 or any(
            character not in "0123456789abcdef" for character in screenshot_sha256
        ):
            raise RealityTraceError(f"{where}.screenshot_sha256 must be lowercase SHA-256")
        return cls(
            timestamp_ms=timestamp_ms,
            page_type=page_type,
            action_kind=action_kind,
            action_target=action_target,
            capture_ref=capture_ref,
            screenshot_sha256=screenshot_sha256,
            visible_entities=_string_list(raw.get("visible_entities", []), f"{where}.visible_entities"),
            mutable_effects=_string_list(raw.get("mutable_effects", []), f"{where}.mutable_effects"),
        )


@dataclass(frozen=True)
class RealityTraceEpisode:
    trace_id: str
    app_id: str
    source_kind: str
    source_app: str
    source_version: str
    device_profile: str
    captured_at: str
    collection_method: str
    instruction: str
    collector_id: str
    consent_id: str
    steps: tuple[RealityTraceStep, ...]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], *, where: str) -> "RealityTraceEpisode":
        if raw.get("protocol") != TRACE_PROTOCOL:
            raise RealityTraceError(f"{where}.protocol must be {TRACE_PROTOCOL!r}")
        source_kind = _need_string(raw, "source_kind", where)
        if source_kind not in ALLOWED_SOURCE_KINDS:
            raise RealityTraceError(
                f"{where}.source_kind must be one of {sorted(ALLOWED_SOURCE_KINDS)}"
            )
        collection_method = _need_string(raw, "collection_method", where)
        if collection_method not in ALLOWED_COLLECTION_METHODS:
            raise RealityTraceError(
                f"{where}.collection_method must be one of "
                f"{sorted(ALLOWED_COLLECTION_METHODS)}"
            )
        collector_id = _need_string(raw, "collector_id", where)
        consent_id = str(raw.get("consent_id", "")).strip()
        if source_kind == "real_app" and not consent_id:
            raise RealityTraceError(f"{where}.consent_id is required for real_app evidence")
        raw_steps = raw.get("steps")
        if isinstance(raw_steps, (str, bytes)) or not isinstance(raw_steps, Sequence) or not raw_steps:
            raise RealityTraceError(f"{where}.steps must be a non-empty array")
        steps: list[RealityTraceStep] = []
        previous_timestamp: int | None = None
        for index, raw_step in enumerate(raw_steps):
            if not isinstance(raw_step, Mapping):
                raise RealityTraceError(f"{where}.steps[{index}] must be an object")
            step = RealityTraceStep.from_mapping(
                raw_step,
                where=f"{where}.steps[{index}]",
                previous_timestamp=previous_timestamp,
            )
            previous_timestamp = step.timestamp_ms
            steps.append(step)
        return cls(
            trace_id=_need_string(raw, "trace_id", where),
            app_id=_need_string(raw, "app_id", where),
            source_kind=source_kind,
            source_app=_need_string(raw, "source_app", where),
            source_version=_need_string(raw, "source_version", where),
            device_profile=_need_string(raw, "device_profile", where),
            captured_at=_need_string(raw, "captured_at", where),
            collection_method=collection_method,
            instruction=_need_string(raw, "instruction", where),
            collector_id=collector_id,
            consent_id=consent_id,
            steps=tuple(steps),
        )


def load_trace_jsonl(path: str | Path) -> tuple[RealityTraceEpisode, ...]:
    """Load newline-delimited trace episodes and reject duplicate identities."""

    source = Path(path)
    episodes: list[RealityTraceEpisode] = []
    seen_ids: set[str] = set()
    for line_number, line in enumerate(source.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            raw = json.loads(line)
        except json.JSONDecodeError as exc:
            raise RealityTraceError(f"{source}:{line_number}: {exc}") from exc
        if not isinstance(raw, Mapping):
            raise RealityTraceError(f"{source}:{line_number}: trace episode must be an object")
        episode = RealityTraceEpisode.from_mapping(raw, where=f"{source}:{line_number}")
        if episode.trace_id in seen_ids:
            raise RealityTraceError(f"{source}:{line_number}: duplicate trace_id {episode.trace_id!r}")
        seen_ids.add(episode.trace_id)
        episodes.append(episode)
    if not episodes:
        raise RealityTraceError(f"{source}: no trace episodes found")
    return tuple(episodes)


def validate_trace_capture_hashes(
    episodes: Iterable[RealityTraceEpisode], capture_root: str | Path
) -> tuple[str, ...]:
    """Verify that referenced captures exist under a governed bundle and match their hashes."""

    root = Path(capture_root).resolve()
    errors: list[str] = []
    for episode in episodes:
        for index, step in enumerate(episode.steps):
            relative = Path(step.capture_ref)
            where = f"{episode.trace_id}.steps[{index}].capture_ref"
            if relative.is_absolute() or ".." in relative.parts:
                errors.append(f"{where} must be a safe path relative to capture_root")
                continue
            capture = (root / relative).resolve()
            try:
                capture.relative_to(root)
            except ValueError:
                errors.append(f"{where} escapes capture_root")
                continue
            if not capture.is_file():
                errors.append(f"{where} does not exist: {step.capture_ref}")
                continue
            actual = hashlib.sha256(capture.read_bytes()).hexdigest()
            if actual != step.screenshot_sha256:
                errors.append(
                    f"{where} hash mismatch: expected {step.screenshot_sha256}, got {actual}"
                )
    return tuple(errors)


def _priority_for(cumulative_ratio: float, *, p0_coverage: float, p1_coverage: float) -> str:
    if cumulative_ratio <= p0_coverage:
        return "P0"
    if cumulative_ratio <= p1_coverage:
        return "P1"
    return "P2"


def recover_app_build_spec(
    episodes: Iterable[RealityTraceEpisode],
    *,
    p0_coverage: float = 0.70,
    p1_coverage: float = 0.90,
) -> dict[str, Any]:
    """Recover a deterministic app skeleton from classified exploratory traces."""

    if not 0.0 < p0_coverage < p1_coverage <= 1.0:
        raise RealityTraceError("priority thresholds must satisfy 0 < P0 < P1 <= 1")
    episode_list = tuple(episodes)
    if not episode_list:
        raise RealityTraceError("at least one trace episode is required")
    app_ids = {episode.app_id for episode in episode_list}
    if len(app_ids) != 1:
        raise RealityTraceError(f"all episodes must describe one app; found {sorted(app_ids)}")
    if len({episode.trace_id for episode in episode_list}) != len(episode_list):
        raise RealityTraceError("trace_id values must be unique")

    page_visits: Counter[str] = Counter()
    page_episodes: dict[str, set[str]] = defaultdict(set)
    page_evidence: dict[str, set[str]] = defaultdict(set)
    page_entities: dict[str, set[str]] = defaultdict(set)
    page_effects: dict[str, set[str]] = defaultdict(set)
    transitions: Counter[tuple[str, str]] = Counter()
    source_kinds: Counter[str] = Counter()
    collection_methods: Counter[str] = Counter()

    for episode in episode_list:
        source_kinds[episode.source_kind] += 1
        collection_methods[episode.collection_method] += 1
        previous_page: str | None = None
        for step in episode.steps:
            page_visits[step.page_type] += 1
            page_episodes[step.page_type].add(episode.trace_id)
            page_evidence[step.page_type].add(step.screenshot_sha256)
            page_entities[step.page_type].update(step.visible_entities)
            page_effects[step.page_type].update(step.mutable_effects)
            if previous_page is not None and previous_page != step.page_type:
                transitions[(previous_page, step.page_type)] += 1
            previous_page = step.page_type

    total_visits = sum(page_visits.values())
    ordered_pages = sorted(page_visits, key=lambda page: (-page_visits[page], page))
    pages: list[dict[str, Any]] = []
    cumulative = 0
    for index, page_type in enumerate(ordered_pages):
        visits = page_visits[page_type]
        before_ratio = cumulative / total_visits
        cumulative += visits
        # The page crossing a threshold remains in that tier, avoiding a tiny
        # P0 set when the top page accounts for just under the target coverage.
        priority = _priority_for(
            before_ratio,
            p0_coverage=p0_coverage,
            p1_coverage=p1_coverage,
        )
        pages.append(
            {
                "page_type": page_type,
                "priority": priority,
                "rank": index + 1,
                "visits": visits,
                "visit_share": round(visits / total_visits, 6),
                "cumulative_share": round(cumulative / total_visits, 6),
                "episode_count": len(page_episodes[page_type]),
                "evidence_screenshot_hashes": sorted(page_evidence[page_type]),
                "visible_entities": sorted(page_entities[page_type]),
                "mutable_effects": sorted(page_effects[page_type]),
            }
        )

    graph = [
        {
            "from": source,
            "to": target,
            "weight": weight,
            "share": round(weight / sum(transitions.values()), 6),
        }
        for (source, target), weight in sorted(
            transitions.items(), key=lambda item: (-item[1], item[0][0], item[0][1])
        )
    ] if transitions else []

    evidence_digest_input = [
        {
            "trace_id": episode.trace_id,
            "app_id": episode.app_id,
            "source_kind": episode.source_kind,
            "source_app": episode.source_app,
            "source_version": episode.source_version,
            "device_profile": episode.device_profile,
            "captured_at": episode.captured_at,
            "collection_method": episode.collection_method,
            "instruction": episode.instruction,
            "collector_id": episode.collector_id,
            "consent_id": episode.consent_id,
            "steps": [
                {
                    "timestamp_ms": step.timestamp_ms,
                    "page_type": step.page_type,
                    "action_kind": step.action_kind,
                    "action_target": step.action_target,
                    "capture_ref": step.capture_ref,
                    "screenshot_sha256": step.screenshot_sha256,
                    "visible_entities": step.visible_entities,
                    "mutable_effects": step.mutable_effects,
                }
                for step in episode.steps
            ],
        }
        for episode in sorted(episode_list, key=lambda item: item.trace_id)
    ]
    return {
        "protocol": SPEC_PROTOCOL,
        "app_id": next(iter(app_ids)),
        "evidence": {
            "trace_count": len(episode_list),
            "step_count": total_visits,
            "source_kinds": dict(sorted(source_kinds.items())),
            "collection_methods": dict(sorted(collection_methods.items())),
            "consented_real_trace_count": sum(
                1
                for episode in episode_list
                if episode.source_kind == "real_app" and episode.consent_id
            ),
            "trace_ids": sorted(episode.trace_id for episode in episode_list),
            "corpus_sha256": _sha256_json(evidence_digest_input),
            "raw_captures_embedded": False,
        },
        "priority_policy": {
            "p0_cumulative_coverage": p0_coverage,
            "p1_cumulative_coverage": p1_coverage,
        },
        "pages": pages,
        "transition_graph": graph,
    }


def validate_app_build_spec(
    spec: Mapping[str, Any], *, strict_real_evidence: bool = False
) -> tuple[str, ...]:
    """Validate structural and paper-evidence invariants of a build specification."""

    errors: list[str] = []
    if spec.get("protocol") != SPEC_PROTOCOL:
        errors.append(f"protocol must be {SPEC_PROTOCOL!r}")
    if not isinstance(spec.get("app_id"), str) or not str(spec.get("app_id", "")).strip():
        errors.append("app_id must be a non-empty string")
    evidence = spec.get("evidence")
    if not isinstance(evidence, Mapping):
        errors.append("evidence must be an object")
        evidence = {}
    source_kinds = evidence.get("source_kinds", {}) if isinstance(evidence, Mapping) else {}
    if not isinstance(source_kinds, Mapping):
        errors.append("evidence.source_kinds must be an object")
        source_kinds = {}
    trace_count = evidence.get("trace_count")
    if isinstance(trace_count, bool) or not isinstance(trace_count, int) or trace_count < 1:
        errors.append("evidence.trace_count must be a positive integer")
        trace_count = 0
    step_count = evidence.get("step_count")
    if isinstance(step_count, bool) or not isinstance(step_count, int) or step_count < 1:
        errors.append("evidence.step_count must be a positive integer")
        step_count = 0
    if isinstance(source_kinds, Mapping):
        for kind, count in source_kinds.items():
            if kind not in ALLOWED_SOURCE_KINDS:
                errors.append(f"evidence.source_kinds contains unsupported kind {kind!r}")
            if isinstance(count, bool) or not isinstance(count, int) or count < 0:
                errors.append(f"evidence.source_kinds.{kind} must be a non-negative integer")
        if trace_count and sum(
            count for count in source_kinds.values() if isinstance(count, int) and not isinstance(count, bool)
        ) != trace_count:
            errors.append("evidence.source_kinds counts must sum to trace_count")
    collection_methods = evidence.get("collection_methods", {})
    if not isinstance(collection_methods, Mapping):
        errors.append("evidence.collection_methods must be an object")
        collection_methods = {}
    else:
        for method, count in collection_methods.items():
            if method not in ALLOWED_COLLECTION_METHODS:
                errors.append(
                    f"evidence.collection_methods contains unsupported method {method!r}"
                )
            if isinstance(count, bool) or not isinstance(count, int) or count < 0:
                errors.append(
                    f"evidence.collection_methods.{method} must be a non-negative integer"
                )
        if trace_count and sum(
            count
            for count in collection_methods.values()
            if isinstance(count, int) and not isinstance(count, bool)
        ) != trace_count:
            errors.append("evidence.collection_methods counts must sum to trace_count")
    trace_ids = evidence.get("trace_ids")
    if (
        isinstance(trace_ids, (str, bytes))
        or not isinstance(trace_ids, Sequence)
        or any(not isinstance(value, str) or not value for value in trace_ids)
    ):
        errors.append("evidence.trace_ids must be an array of non-empty strings")
    elif len(set(trace_ids)) != len(trace_ids) or (trace_count and len(trace_ids) != trace_count):
        errors.append("evidence.trace_ids must be unique and match trace_count")
    corpus_hash = evidence.get("corpus_sha256")
    if (
        not isinstance(corpus_hash, str)
        or len(corpus_hash) != 64
        or any(character not in "0123456789abcdef" for character in corpus_hash)
    ):
        errors.append("evidence.corpus_sha256 must be lowercase SHA-256")
    consented_real_trace_count = evidence.get("consented_real_trace_count")
    if (
        isinstance(consented_real_trace_count, bool)
        or not isinstance(consented_real_trace_count, int)
        or consented_real_trace_count < 0
        or consented_real_trace_count > int(source_kinds.get("real_app", 0) or 0)
    ):
        errors.append(
            "evidence.consented_real_trace_count must be between 0 and the real_app trace count"
        )
        consented_real_trace_count = 0
    if strict_real_evidence and consented_real_trace_count < 1:
        errors.append("strict evidence requires at least one consented real_app trace")
    if evidence.get("raw_captures_embedded") is not False:
        errors.append("evidence.raw_captures_embedded must be false")

    policy = spec.get("priority_policy")
    if not isinstance(policy, Mapping):
        errors.append("priority_policy must be an object")
    else:
        p0 = policy.get("p0_cumulative_coverage")
        p1 = policy.get("p1_cumulative_coverage")
        if (
            isinstance(p0, bool)
            or isinstance(p1, bool)
            or not isinstance(p0, (int, float))
            or not isinstance(p1, (int, float))
            or not 0 < float(p0) < float(p1) <= 1
        ):
            errors.append("priority_policy must satisfy 0 < P0 < P1 <= 1")

    pages = spec.get("pages")
    if isinstance(pages, (str, bytes)) or not isinstance(pages, Sequence) or not pages:
        errors.append("pages must be a non-empty array")
        pages = []
    page_names: set[str] = set()
    ranks: list[int] = []
    page_visits = 0
    visit_shares: list[float] = []
    cumulative_shares: list[float] = []
    for index, raw_page in enumerate(pages):
        where = f"pages[{index}]"
        if not isinstance(raw_page, Mapping):
            errors.append(f"{where} must be an object")
            continue
        name = raw_page.get("page_type")
        if not isinstance(name, str) or not name:
            errors.append(f"{where}.page_type must be a non-empty string")
        elif name in page_names:
            errors.append(f"{where}.page_type is duplicated: {name}")
        else:
            page_names.add(name)
        if raw_page.get("priority") not in {"P0", "P1", "P2"}:
            errors.append(f"{where}.priority must be P0, P1, or P2")
        rank = raw_page.get("rank")
        if isinstance(rank, bool) or not isinstance(rank, int) or rank < 1:
            errors.append(f"{where}.rank must be a positive integer")
        else:
            ranks.append(rank)
        hashes = raw_page.get("evidence_screenshot_hashes")
        if not isinstance(hashes, Sequence) or isinstance(hashes, (str, bytes)) or not hashes:
            errors.append(f"{where}.evidence_screenshot_hashes must not be empty")
        elif any(
            not isinstance(value, str)
            or len(value) != 64
            or any(character not in "0123456789abcdef" for character in value)
            for value in hashes
        ):
            errors.append(f"{where}.evidence_screenshot_hashes must contain lowercase SHA-256")
        elif len(set(hashes)) != len(hashes):
            errors.append(f"{where}.evidence_screenshot_hashes must be unique")
        visits = raw_page.get("visits")
        if isinstance(visits, bool) or not isinstance(visits, int) or visits < 1:
            errors.append(f"{where}.visits must be a positive integer")
        else:
            page_visits += visits
        visit_share = raw_page.get("visit_share")
        if (
            isinstance(visit_share, bool)
            or not isinstance(visit_share, (int, float))
            or not 0 < float(visit_share) <= 1
        ):
            errors.append(f"{where}.visit_share must be in (0, 1]")
        else:
            visit_shares.append(float(visit_share))
        cumulative_share = raw_page.get("cumulative_share")
        if (
            isinstance(cumulative_share, bool)
            or not isinstance(cumulative_share, (int, float))
            or not 0 < float(cumulative_share) <= 1
        ):
            errors.append(f"{where}.cumulative_share must be in (0, 1]")
        else:
            cumulative_shares.append(float(cumulative_share))
        episode_count = raw_page.get("episode_count")
        if (
            isinstance(episode_count, bool)
            or not isinstance(episode_count, int)
            or episode_count < 1
            or (trace_count and episode_count > trace_count)
        ):
            errors.append(f"{where}.episode_count must be between 1 and trace_count")
    if ranks and sorted(ranks) != list(range(1, len(ranks) + 1)):
        errors.append("page ranks must be contiguous from 1")
    if pages and not any(
        isinstance(page, Mapping) and page.get("priority") == "P0" for page in pages
    ):
        errors.append("at least one P0 page is required")
    if step_count and page_visits != step_count:
        errors.append("page visits must sum to evidence.step_count")
    if visit_shares and abs(sum(visit_shares) - 1.0) > 0.00001:
        errors.append("page visit_share values must sum to 1")
    if cumulative_shares and (
        cumulative_shares != sorted(cumulative_shares)
        or abs(cumulative_shares[-1] - 1.0) > 0.00001
    ):
        errors.append("page cumulative_share values must be monotonic and end at 1")

    graph = spec.get("transition_graph")
    if isinstance(graph, (str, bytes)) or not isinstance(graph, Sequence):
        errors.append("transition_graph must be an array")
        graph = []
    edges: set[tuple[str, str]] = set()
    edge_shares: list[float] = []
    for index, raw_edge in enumerate(graph):
        where = f"transition_graph[{index}]"
        if not isinstance(raw_edge, Mapping):
            errors.append(f"{where} must be an object")
            continue
        edge = (str(raw_edge.get("from", "")), str(raw_edge.get("to", "")))
        if not all(edge) or any(node not in page_names for node in edge):
            errors.append(f"{where} endpoints must reference declared pages")
        if edge in edges:
            errors.append(f"{where} duplicates edge {edge}")
        edges.add(edge)
        weight = raw_edge.get("weight")
        if isinstance(weight, bool) or not isinstance(weight, int) or weight < 1:
            errors.append(f"{where}.weight must be a positive integer")
        share = raw_edge.get("share")
        if (
            isinstance(share, bool)
            or not isinstance(share, (int, float))
            or not 0 < float(share) <= 1
        ):
            errors.append(f"{where}.share must be in (0, 1]")
        else:
            edge_shares.append(float(share))
    if graph and edge_shares and abs(sum(edge_shares) - 1.0) > 0.00001:
        errors.append("transition share values must sum to 1")
    return tuple(errors)


def _write_json(path: Path, value: Mapping[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Recover and validate trace-derived DynamicWorld App build specifications"
    )
    subparsers = parser.add_subparsers(dest="command", required=True)
    recover = subparsers.add_parser("recover", help="recover a build spec from trace JSONL")
    recover.add_argument("trace_jsonl", type=Path)
    recover.add_argument("--output", type=Path, required=True)
    recover.add_argument("--p0-coverage", type=float, default=0.70)
    recover.add_argument("--p1-coverage", type=float, default=0.90)
    recover.add_argument(
        "--capture-root",
        type=Path,
        help="verify capture_ref files and screenshot hashes before recovery",
    )
    validate = subparsers.add_parser("validate", help="validate a generated build spec")
    validate.add_argument("spec", type=Path)
    validate.add_argument("--strict-real-evidence", action="store_true")
    args = parser.parse_args(argv)

    if args.command == "recover":
        episodes = load_trace_jsonl(args.trace_jsonl)
        if args.capture_root:
            capture_errors = validate_trace_capture_hashes(episodes, args.capture_root)
            if capture_errors:
                for error in capture_errors:
                    print(f"ERROR: {error}")
                return 1
        spec = recover_app_build_spec(
            episodes,
            p0_coverage=args.p0_coverage,
            p1_coverage=args.p1_coverage,
        )
        errors = validate_app_build_spec(spec)
        if errors:
            for error in errors:
                print(f"ERROR: {error}")
            return 1
        _write_json(args.output, spec)
        print(
            f"Recovered {len(spec['pages'])} pages and "
            f"{len(spec['transition_graph'])} transitions for {spec['app_id']}"
        )
        return 0

    raw = json.loads(args.spec.read_text(encoding="utf-8"))
    if not isinstance(raw, Mapping):
        raise RealityTraceError("build specification root must be an object")
    errors = validate_app_build_spec(raw, strict_real_evidence=args.strict_real_evidence)
    if errors:
        for error in errors:
            print(f"ERROR: {error}")
        return 1
    print(f"Validated trace-derived build specification: {args.spec}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
