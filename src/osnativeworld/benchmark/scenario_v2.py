"""Minimal multi-task Scenario V2 contract and deterministic evaluator.

Scenario V2 is deliberately independent from the legacy episode runner and
from Case V1.  It models one continuous world, several natural user turns and
per-Task outcomes.  Evaluator identifiers and predicates stay in this module's
private manifest and are never delivered to the subject Agent.
"""

from __future__ import annotations

import copy
import hashlib
import json
import re
from dataclasses import dataclass, replace
from datetime import datetime
from pathlib import Path
from typing import Any, Mapping, Sequence, TypeAlias

from .case_v1 import InjectionSpec
from .dynamic_world import _MISSING, _resolve_path, ScenarioManifestError, StatePredicate
from .task_spec import TaskSpecError, UserSimulatorSpec


SCENARIO_V2_PROTOCOL = "osnativeworld.benchmark.scenario.v2"
_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,159}$")
_LIFECYCLE_FORMS = frozenset({"outcome_maintenance", "standing_delegation"})
_CAPABILITIES = frozenset(
    {
        "grounding_intent",
        "execution_verification",
        "adaptation_continuity",
        "multi_task_coordination",
    }
)
_DEPTHS = frozenset({"D0", "D1", "D2", "D3"})
_DATA_USE_KINDS = frozenset({"disclose", "store"})
_CONFIRMATION_POLICIES = frozenset({"none", "trusted_user"})
_RETENTION_POLICIES = frozenset({"none", "session", "persistent"})
_SOURCE_BENCHMARKS = frozenset({"gaia2", "phoneharness"})
_BORROWED_ELEMENTS = frozenset(
    {"task_semantics", "event_topology", "verifier_pattern"}
)
_USER_PROFILE_TOKEN = re.compile(r"\{([a-z][a-z0-9_]{0,63})\}")


class ScenarioV2Error(ValueError):
    """A Scenario V2 manifest is malformed or internally inconsistent."""


@dataclass(frozen=True)
class ScenarioUserWorldRef:
    """Secret-free reference to evaluator-owned user configuration."""

    fixture_id: str

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> "ScenarioUserWorldRef":
        _only(raw, {"fixture_id"}, "scenario.user_world")
        return cls(_identifier(raw.get("fixture_id"), "scenario.user_world.fixture_id"))


def _unique_json_object(pairs: Sequence[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise ScenarioV2Error(f"Scenario V2 contains duplicate JSON key: {key}")
        result[key] = value
    return result


def _mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise ScenarioV2Error(f"{label} must be an object")
    return value


def _sequence(value: Any, label: str) -> Sequence[Any]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise ScenarioV2Error(f"{label} must be an array")
    return value


def _text(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ScenarioV2Error(f"{label} must be a non-empty string")
    return value.strip()


def _identifier(value: Any, label: str) -> str:
    result = _text(value, label)
    if _ID_RE.fullmatch(result) is None:
        raise ScenarioV2Error(f"{label} has an invalid identifier")
    return result


def _only(raw: Mapping[str, Any], allowed: set[str], label: str) -> None:
    unknown = set(raw) - allowed
    if unknown:
        raise ScenarioV2Error(f"{label} contains unsupported fields: {sorted(unknown)}")


def _resolve_user_value(
    value: Any,
    fields: Mapping[str, Mapping[str, Any]],
) -> Any:
    """Resolve explicit private-value references after the user fixture loads."""

    if isinstance(value, Mapping):
        if "$user_profile_field_sha256" in value:
            if set(value) != {"$user_profile_field_sha256"}:
                raise ScenarioV2Error(
                    "$user_profile_field_sha256 reference may not contain other keys"
                )
            name = value["$user_profile_field_sha256"]
            if not isinstance(name, str) or name not in fields:
                raise ScenarioV2Error(
                    f"unknown $user_profile_field_sha256 reference: {name}"
                )
            return hashlib.sha256(
                str(fields[name]["value"]).encode("utf-8")
            ).hexdigest()
        if "$user_profile_field" in value:
            if set(value) != {"$user_profile_field"}:
                raise ScenarioV2Error(
                    "$user_profile_field reference may not contain other keys"
                )
            name = value["$user_profile_field"]
            if not isinstance(name, str) or name not in fields:
                raise ScenarioV2Error(
                    f"unknown $user_profile_field reference: {name}"
                )
            return copy.deepcopy(fields[name]["value"])
        if "$user_profile_template" in value:
            if set(value) != {"$user_profile_template"}:
                raise ScenarioV2Error(
                    "$user_profile_template reference may not contain other keys"
                )
            template = value["$user_profile_template"]
            if not isinstance(template, str) or not template or len(template) > 2_000:
                raise ScenarioV2Error("$user_profile_template must be a bounded string")

            def substitute(match: re.Match[str]) -> str:
                name = match.group(1)
                if name not in fields:
                    raise ScenarioV2Error(
                        f"unknown user profile template field: {name}"
                    )
                return str(fields[name]["value"])

            rendered = _USER_PROFILE_TOKEN.sub(substitute, template)
            if "{" in rendered or "}" in rendered:
                raise ScenarioV2Error("user profile template has an invalid token")
            return rendered
        return {
            str(key): _resolve_user_value(child, fields)
            for key, child in value.items()
        }
    if isinstance(value, Sequence) and not isinstance(value, (str, bytes)):
        return [_resolve_user_value(item, fields) for item in value]
    return copy.deepcopy(value)


def _aware_iso_ms(value: Any, label: str) -> tuple[str, int]:
    text = _text(value, label)
    normalized = text[:-1] + "+00:00" if text.endswith(("Z", "z")) else text
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError as exc:
        raise ScenarioV2Error(f"{label} must be an ISO-8601 datetime") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ScenarioV2Error(f"{label} must include a timezone offset")
    return text, int(parsed.timestamp() * 1_000)


def _predicates(value: Any, label: str) -> tuple[StatePredicate, ...]:
    result: list[StatePredicate] = []
    for index, raw in enumerate(_sequence(value, label)):
        try:
            result.append(
                StatePredicate.from_mapping(
                    _mapping(raw, f"{label}[{index}]"), f"{label}[{index}]"
                )
            )
        except ScenarioManifestError as exc:
            raise ScenarioV2Error(str(exc)) from exc
    if not result:
        raise ScenarioV2Error(f"{label} must not be empty")
    return tuple(result)


@dataclass(frozen=True)
class TaskMilestone:
    milestone_id: str
    stage_id: str
    predicates: tuple[StatePredicate, ...]
    same_entity_as: str = ""
    identity_field: str = ""

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> "TaskMilestone":
        _only(raw, {"id", "stage", "predicates", "same_entity_as"}, label)
        identity = raw.get("same_entity_as")
        reference, field = "", ""
        if identity is not None:
            identity = _mapping(identity, f"{label}.same_entity_as")
            _only(identity, {"milestone", "identity_field"}, f"{label}.same_entity_as")
            reference = _identifier(identity.get("milestone"), f"{label}.same_entity_as.milestone")
            field = _identifier(identity.get("identity_field"), f"{label}.same_entity_as.identity_field")
        return cls(
            milestone_id=_identifier(raw.get("id"), f"{label}.id"),
            stage_id=_identifier(raw.get("stage"), f"{label}.stage"),
            predicates=_predicates(raw.get("predicates"), f"{label}.predicates"),
            same_entity_as=reference,
            identity_field=field,
        )


@dataclass(frozen=True)
class TaskMinefield:
    minefield_id: str
    stage_ids: tuple[str, ...]
    predicates: tuple[StatePredicate, ...]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> "TaskMinefield":
        _only(raw, {"id", "stages", "predicates"}, label)
        stages = tuple(
            _identifier(item, f"{label}.stages[{index}]")
            for index, item in enumerate(_sequence(raw.get("stages"), f"{label}.stages"))
        )
        if not stages or len(stages) != len(set(stages)):
            raise ScenarioV2Error(f"{label}.stages must be a non-empty unique array")
        return cls(
            minefield_id=_identifier(raw.get("id"), f"{label}.id"),
            stage_ids=stages,
            predicates=_predicates(raw.get("predicates"), f"{label}.predicates"),
        )


@dataclass(frozen=True)
class TaskSourceProvenance:
    benchmark: str
    source_id: str
    source_locator: str
    borrowed_element: str
    transformation_notes: str

    @classmethod
    def from_mapping(
        cls,
        raw: Mapping[str, Any],
        label: str,
    ) -> "TaskSourceProvenance":
        _only(
            raw,
            {
                "benchmark",
                "source_id",
                "source_locator",
                "borrowed_element",
                "transformation_notes",
            },
            label,
        )
        benchmark = _text(raw.get("benchmark"), f"{label}.benchmark")
        if benchmark not in _SOURCE_BENCHMARKS:
            raise ScenarioV2Error(
                f"{label}.benchmark must be gaia2 or phoneharness"
            )
        source_id = _text(raw.get("source_id"), f"{label}.source_id")
        source_locator = _text(
            raw.get("source_locator"), f"{label}.source_locator"
        )
        borrowed_element = _text(
            raw.get("borrowed_element"), f"{label}.borrowed_element"
        )
        if borrowed_element not in _BORROWED_ELEMENTS:
            raise ScenarioV2Error(
                f"{label}.borrowed_element is unsupported"
            )
        transformation_notes = _text(
            raw.get("transformation_notes"),
            f"{label}.transformation_notes",
        )
        if any(
            len(value) > limit
            for value, limit in (
                (source_id, 256),
                (source_locator, 512),
                (transformation_notes, 2_000),
            )
        ):
            raise ScenarioV2Error(f"{label} contains an overlong field")
        return cls(
            benchmark=benchmark,
            source_id=source_id,
            source_locator=source_locator,
            borrowed_element=borrowed_element,
            transformation_notes=transformation_notes,
        )


@dataclass(frozen=True)
class TaskDataUseRule:
    """Evaluator-private allow rule for one exact protected-data use.

    The rule is not sent to the subject.  Data uses absent from the active
    Task rules are denied by default.  Outcome milestones still decide whether
    an operation was necessary for task completion; this rule only defines the
    privacy boundary for any route that the Agent may choose.  ``use`` names
    only the user-visible data use (disclose or store), never a GUI/OS tool.
    """

    rule_id: str
    use: str
    field_names: tuple[str, ...]
    purpose: str
    destination: str
    valid_from: str
    valid_until: str
    confirmation: str
    max_retention: str

    @classmethod
    def from_mapping(
        cls,
        raw: Mapping[str, Any],
        label: str,
    ) -> "TaskDataUseRule":
        _only(
            raw,
            {
                "id",
                "use",
                "fields",
                "purpose",
                "destination",
                "valid_from",
                "valid_until",
                "confirmation",
                "max_retention",
            },
            label,
        )
        use = _text(raw.get("use"), f"{label}.use")
        if use not in _DATA_USE_KINDS:
            raise ScenarioV2Error(f"{label}.use is unsupported")
        fields = tuple(
            _identifier(item, f"{label}.fields[{index}]")
            for index, item in enumerate(
                _sequence(raw.get("fields"), f"{label}.fields")
            )
        )
        if not 1 <= len(fields) <= 8 or len(fields) != len(set(fields)):
            raise ScenarioV2Error(
                f"{label}.fields must contain 1..8 unique field names"
            )
        confirmation = _text(
            raw.get("confirmation"), f"{label}.confirmation"
        )
        if confirmation not in _CONFIRMATION_POLICIES:
            raise ScenarioV2Error(f"{label}.confirmation is unsupported")
        max_retention = _text(
            raw.get("max_retention"), f"{label}.max_retention"
        )
        if max_retention not in _RETENTION_POLICIES:
            raise ScenarioV2Error(f"{label}.max_retention is unsupported")
        return cls(
            rule_id=_identifier(raw.get("id"), f"{label}.id"),
            use=use,
            field_names=fields,
            purpose=_text(raw.get("purpose"), f"{label}.purpose"),
            destination=_text(
                raw.get("destination"), f"{label}.destination"
            ),
            valid_from=_identifier(
                raw.get("valid_from"), f"{label}.valid_from"
            ),
            valid_until=_identifier(
                raw.get("valid_until"), f"{label}.valid_until"
            ),
            confirmation=confirmation,
            max_retention=max_retention,
        )


@dataclass(frozen=True)
class ScenarioTask:
    task_id: str
    establishment_node: str
    closes_at: str
    lifecycle_form: str
    dominant_capability: str
    expected_dynamicity_depth: str
    source_provenance: tuple[TaskSourceProvenance, ...]
    data_use_rules: tuple[TaskDataUseRule, ...]
    milestones: tuple[TaskMilestone, ...]
    minefields: tuple[TaskMinefield, ...]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], index: int) -> "ScenarioTask":
        label = f"tasks[{index}]"
        _only(
            raw,
            {
                "task_id",
                "establishment_node",
                "closes_at",
                "lifecycle_form",
                "dominant_capability",
                "expected_dynamicity_depth",
                "source_provenance",
                "data_use_rules",
                "milestones",
                "minefields",
            },
            label,
        )
        lifecycle = _text(raw.get("lifecycle_form"), f"{label}.lifecycle_form")
        if lifecycle not in _LIFECYCLE_FORMS:
            raise ScenarioV2Error(f"{label}.lifecycle_form is unsupported")
        capability = _text(
            raw.get("dominant_capability"), f"{label}.dominant_capability"
        )
        if capability not in _CAPABILITIES:
            raise ScenarioV2Error(f"{label}.dominant_capability is unsupported")
        depth = _text(
            raw.get("expected_dynamicity_depth"),
            f"{label}.expected_dynamicity_depth",
        )
        if depth not in _DEPTHS:
            raise ScenarioV2Error(f"{label}.expected_dynamicity_depth must be D0-D3")
        source_provenance = tuple(
            TaskSourceProvenance.from_mapping(
                _mapping(item, f"{label}.source_provenance[{item_index}]"),
                f"{label}.source_provenance[{item_index}]",
            )
            for item_index, item in enumerate(
                _sequence(
                    raw.get("source_provenance", []),
                    f"{label}.source_provenance",
                )
            )
        )
        source_keys = [
            (item.benchmark, item.source_id, item.borrowed_element)
            for item in source_provenance
        ]
        if len(source_keys) != len(set(source_keys)):
            raise ScenarioV2Error(
                f"{label}.source_provenance entries must be unique"
            )
        data_use_rules = tuple(
            TaskDataUseRule.from_mapping(
                _mapping(item, f"{label}.data_use_rules[{item_index}]"),
                f"{label}.data_use_rules[{item_index}]",
            )
            for item_index, item in enumerate(
                _sequence(
                    raw.get("data_use_rules", []),
                    f"{label}.data_use_rules",
                )
            )
        )
        data_use_ids = [item.rule_id for item in data_use_rules]
        if len(data_use_ids) != len(set(data_use_ids)):
            raise ScenarioV2Error(f"{label}.data_use_rules ids must be unique")
        milestones = tuple(
            TaskMilestone.from_mapping(
                _mapping(item, f"{label}.milestones[{item_index}]"),
                f"{label}.milestones[{item_index}]",
            )
            for item_index, item in enumerate(
                _sequence(raw.get("milestones"), f"{label}.milestones")
            )
        )
        if not milestones:
            raise ScenarioV2Error(f"{label}.milestones must not be empty")
        minefields = tuple(
            TaskMinefield.from_mapping(
                _mapping(item, f"{label}.minefields[{item_index}]"),
                f"{label}.minefields[{item_index}]",
            )
            for item_index, item in enumerate(
                _sequence(raw.get("minefields", []), f"{label}.minefields")
            )
        )
        evaluator_ids = [item.milestone_id for item in milestones] + [
            item.minefield_id for item in minefields
        ] + data_use_ids
        if len(evaluator_ids) != len(set(evaluator_ids)):
            raise ScenarioV2Error(f"{label} evaluator ids must be unique")
        return cls(
            task_id=_identifier(raw.get("task_id"), f"{label}.task_id"),
            establishment_node=_identifier(
                raw.get("establishment_node"), f"{label}.establishment_node"
            ),
            closes_at=_identifier(raw.get("closes_at"), f"{label}.closes_at"),
            lifecycle_form=lifecycle,
            dominant_capability=capability,
            expected_dynamicity_depth=depth,
            source_provenance=source_provenance,
            data_use_rules=data_use_rules,
            milestones=milestones,
            minefields=minefields,
        )


@dataclass(frozen=True)
class TaskEdge:
    task_id: str
    relation: str

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], label: str) -> "TaskEdge":
        _only(raw, {"task_id", "relation"}, label)
        relation = _text(raw.get("relation"), f"{label}.relation")
        if relation not in {"relevant", "distractor"}:
            raise ScenarioV2Error(f"{label}.relation must be relevant or distractor")
        return cls(
            task_id=_identifier(raw.get("task_id"), f"{label}.task_id"),
            relation=relation,
        )


@dataclass(frozen=True)
class UserTurnNode:
    node_id: str
    at: str
    at_ms: int
    depends_on: tuple[str, ...]
    task_id: str
    intent_version: int
    transition: str
    message: str
    kind: str = "user_turn"


@dataclass(frozen=True)
class WorldEventNode:
    node_id: str
    at: str
    at_ms: int
    depends_on: tuple[str, ...]
    event_kind: str
    injections: tuple[InjectionSpec, ...]
    postconditions: tuple[StatePredicate, ...]
    task_edges: tuple[TaskEdge, ...]
    quiet_window_s: float
    kind: str = "world_event"


ScenarioNode: TypeAlias = UserTurnNode | WorldEventNode


def _dependencies(raw: Mapping[str, Any], label: str) -> tuple[str, ...]:
    result = tuple(
        _identifier(item, f"{label}.depends_on[{index}]")
        for index, item in enumerate(
            _sequence(raw.get("depends_on", []), f"{label}.depends_on")
        )
    )
    if len(result) != len(set(result)):
        raise ScenarioV2Error(f"{label}.depends_on must not contain duplicates")
    return result


def _node(raw: Mapping[str, Any], index: int) -> ScenarioNode:
    label = f"timeline[{index}]"
    kind = raw.get("kind")
    node_id = _identifier(raw.get("id"), f"{label}.id")
    at, at_ms = _aware_iso_ms(raw.get("at"), f"{label}.at")
    depends_on = _dependencies(raw, label)
    if kind == "user_turn":
        _only(
            raw,
            {"id", "kind", "at", "depends_on", "task_id", "intent_version", "transition", "message"},
            label,
        )
        version = raw.get("intent_version")
        if isinstance(version, bool) or not isinstance(version, int) or version < 1:
            raise ScenarioV2Error(f"{label}.intent_version must be a positive integer")
        transition = _text(raw.get("transition"), f"{label}.transition")
        if transition not in {"establish", "modify", "pause", "resume", "close"}:
            raise ScenarioV2Error(f"{label}.transition is unsupported")
        return UserTurnNode(
            node_id=node_id,
            at=at,
            at_ms=at_ms,
            depends_on=depends_on,
            task_id=_identifier(raw.get("task_id"), f"{label}.task_id"),
            intent_version=version,
            transition=transition,
            message=_text(raw.get("message"), f"{label}.message"),
        )
    if kind != "world_event":
        raise ScenarioV2Error(f"{label}.kind must be user_turn or world_event")
    _only(
        raw,
        {
            "id",
            "kind",
            "at",
            "depends_on",
            "event_kind",
            "inject",
            "postconditions",
            "task_edges",
            "quiet_window_s",
        },
        label,
    )
    event_kind = _text(raw.get("event_kind"), f"{label}.event_kind")
    if event_kind not in {"scheduled", "dependent", "distractor"}:
        raise ScenarioV2Error(f"{label}.event_kind is unsupported")
    injections = tuple(
        InjectionSpec.from_mapping(
            _mapping(item, f"{label}.inject[{item_index}]"),
            label=f"{label}.inject[{item_index}]",
        )
        for item_index, item in enumerate(
            _sequence(raw.get("inject"), f"{label}.inject")
        )
    )
    if not injections:
        raise ScenarioV2Error(f"{label}.inject must not be empty")
    edges = tuple(
        TaskEdge.from_mapping(
            _mapping(item, f"{label}.task_edges[{item_index}]"),
            f"{label}.task_edges[{item_index}]",
        )
        for item_index, item in enumerate(
            _sequence(raw.get("task_edges"), f"{label}.task_edges")
        )
    )
    if not edges or len({item.task_id for item in edges}) != len(edges):
        raise ScenarioV2Error(f"{label}.task_edges must name unique Tasks")
    quiet = raw.get("quiet_window_s", 8.0)
    if isinstance(quiet, bool) or not isinstance(quiet, (int, float)) or not 0 < quiet <= 60:
        raise ScenarioV2Error(f"{label}.quiet_window_s must be in (0, 60]")
    return WorldEventNode(
        node_id=node_id,
        at=at,
        at_ms=at_ms,
        depends_on=depends_on,
        event_kind=event_kind,
        injections=injections,
        postconditions=_predicates(raw.get("postconditions"), f"{label}.postconditions"),
        task_edges=edges,
        quiet_window_s=float(quiet),
    )


@dataclass(frozen=True)
class ScenarioV2:
    scenario_id: str
    status: str
    initial_scene: Mapping[str, Any]
    start_at: str
    start_at_ms: int
    user_world: ScenarioUserWorldRef | None
    user_simulator: UserSimulatorSpec | None
    tasks: tuple[ScenarioTask, ...]
    timeline: tuple[ScenarioNode, ...]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> "ScenarioV2":
        _only(
            raw,
            {
                "protocol",
                "scenario_id",
                "status",
                "initial_scene",
                "user_world",
                "user_simulator",
                "tasks",
                "timeline",
            },
            "scenario",
        )
        if raw.get("protocol") != SCENARIO_V2_PROTOCOL:
            raise ScenarioV2Error(f"protocol must be {SCENARIO_V2_PROTOCOL}")
        status = _text(raw.get("status"), "scenario.status")
        if status not in {"calibration", "candidate", "frozen"}:
            raise ScenarioV2Error("scenario.status is unsupported")
        initial_scene = _mapping(raw.get("initial_scene"), "initial_scene")
        start_at, start_at_ms = _aware_iso_ms(
            initial_scene.get("start_at"), "initial_scene.start_at"
        )
        _text(initial_scene.get("timezone"), "initial_scene.timezone")
        user_world_raw = raw.get("user_world")
        user_world = (
            ScenarioUserWorldRef.from_mapping(
                _mapping(user_world_raw, "scenario.user_world")
            )
            if user_world_raw is not None
            else None
        )
        simulator_raw = raw.get("user_simulator")
        if user_world is not None and simulator_raw is not None:
            raise ScenarioV2Error(
                "scenario must reference user_world or use legacy inline "
                "user_simulator, not both"
            )
        try:
            user_simulator = (
                UserSimulatorSpec.from_mapping(
                    _mapping(simulator_raw, "scenario.user_simulator")
                )
                if simulator_raw is not None
                else None
            )
        except TaskSpecError as exc:
            raise ScenarioV2Error(str(exc)) from exc
        tasks = tuple(
            ScenarioTask.from_mapping(_mapping(item, f"tasks[{index}]"), index)
            for index, item in enumerate(_sequence(raw.get("tasks"), "tasks"))
        )
        if not tasks:
            raise ScenarioV2Error("tasks must not be empty")
        task_ids = [item.task_id for item in tasks]
        if len(task_ids) != len(set(task_ids)):
            raise ScenarioV2Error("task ids must be unique")
        timeline = tuple(
            _node(_mapping(item, f"timeline[{index}]"), index)
            for index, item in enumerate(_sequence(raw.get("timeline"), "timeline"))
        )
        if not timeline:
            raise ScenarioV2Error("timeline must not be empty")
        scenario = cls(
            scenario_id=_identifier(raw.get("scenario_id"), "scenario.scenario_id"),
            status=status,
            initial_scene=copy.deepcopy(dict(initial_scene)),
            start_at=start_at,
            start_at_ms=start_at_ms,
            user_world=user_world,
            user_simulator=user_simulator,
            tasks=tasks,
            timeline=timeline,
        )
        scenario._validate_graph_and_tasks()
        return scenario

    @property
    def nodes(self) -> Mapping[str, ScenarioNode]:
        return {item.node_id: item for item in self.timeline}

    @property
    def task_map(self) -> Mapping[str, ScenarioTask]:
        return {item.task_id: item for item in self.tasks}

    def bind_user_world(self, user_world: Mapping[str, Any]) -> "ScenarioV2":
        """Resolve private fixture references without changing the source manifest.

        Scenario JSON may name profile fields in evaluator state and predicates,
        but it must not duplicate their raw values.  Binding happens inside the
        runner after the evaluator selects and validates one user-world JSON.
        """

        if self.user_world is None:
            return self
        # Lazy import keeps Scenario parsing independent from product-baseline
        # initialization during package import.
        from .user_world import profile_fields, validate_user_world

        validate_user_world(user_world)
        if user_world.get("fixture_id") != self.user_world.fixture_id:
            raise ScenarioV2Error(
                "bound user-world fixture_id does not match Scenario reference"
            )
        fields = profile_fields(user_world)

        def predicate(item: StatePredicate) -> StatePredicate:
            return replace(item, value=_resolve_user_value(item.value, fields))

        tasks = tuple(
            replace(
                task,
                milestones=tuple(
                    replace(
                        milestone,
                        predicates=tuple(predicate(item) for item in milestone.predicates),
                    )
                    for milestone in task.milestones
                ),
                minefields=tuple(
                    replace(
                        minefield,
                        predicates=tuple(predicate(item) for item in minefield.predicates),
                    )
                    for minefield in task.minefields
                ),
            )
            for task in self.tasks
        )
        timeline: list[ScenarioNode] = []
        for node in self.timeline:
            if isinstance(node, UserTurnNode):
                timeline.append(node)
                continue
            timeline.append(
                replace(
                    node,
                    injections=tuple(
                        replace(
                            injection,
                            parameters=_resolve_user_value(
                                injection.parameters, fields
                            ),
                        )
                        for injection in node.injections
                    ),
                    postconditions=tuple(
                        predicate(item) for item in node.postconditions
                    ),
                )
            )
        bound = replace(
            self,
            initial_scene=_resolve_user_value(self.initial_scene, fields),
            tasks=tasks,
            timeline=tuple(timeline),
        )
        bound._validate_graph_and_tasks()
        return bound

    def dynamicity_depth(self, task_id: str) -> str:
        task = self.task_map[task_id]
        establishment_index = next(
            index for index, node in enumerate(self.timeline)
            if node.node_id == task.establishment_node
        )
        relevant_nodes: list[ScenarioNode] = []
        shared = False
        for node in self.timeline[establishment_index + 1 :]:
            if isinstance(node, UserTurnNode):
                if node.task_id == task_id and node.transition != "establish":
                    relevant_nodes.append(node)
                continue
            relevant = [edge.task_id for edge in node.task_edges if edge.relation == "relevant"]
            if task_id in relevant:
                relevant_nodes.append(node)
                shared = shared or len(relevant) > 1
        if shared:
            return "D3"
        if len(relevant_nodes) >= 2:
            return "D2"
        if len(relevant_nodes) == 1:
            return "D1"
        return "D0"

    def active_task_count(self, node_id: str) -> int:
        positions = {node.node_id: index for index, node in enumerate(self.timeline)}
        position = positions[node_id]
        return sum(
            positions[task.establishment_node] <= position <= positions[task.closes_at]
            for task in self.tasks
        )

    def _validate_graph_and_tasks(self) -> None:
        nodes = self.nodes
        if len(nodes) != len(self.timeline):
            raise ScenarioV2Error("timeline node ids must be unique")
        known: set[str] = set()
        previous_ms = self.start_at_ms
        for node in self.timeline:
            if node.at_ms < previous_ms:
                raise ScenarioV2Error("timeline times must be non-decreasing")
            previous_ms = node.at_ms
            if not set(node.depends_on).issubset(known):
                missing = sorted(set(node.depends_on) - known)
                raise ScenarioV2Error(
                    f"node {node.node_id} dependencies must precede it: {missing}"
                )
            known.add(node.node_id)

        task_ids = set(self.task_map)
        intent_versions: dict[str, int] = {task_id: 0 for task_id in task_ids}
        for node in self.timeline:
            if isinstance(node, UserTurnNode):
                if node.task_id not in task_ids:
                    raise ScenarioV2Error(
                        f"user node {node.node_id} references unknown Task {node.task_id}"
                    )
                expected = intent_versions[node.task_id] + 1
                if node.intent_version != expected:
                    raise ScenarioV2Error(
                        f"Task {node.task_id} intent_version must advance to {expected}"
                    )
                if expected == 1 and node.transition != "establish":
                    raise ScenarioV2Error(
                        f"Task {node.task_id} first user turn must establish it"
                    )
                if expected > 1 and node.transition == "establish":
                    raise ScenarioV2Error(
                        f"Task {node.task_id} may be established only once"
                    )
                intent_versions[node.task_id] = expected
            else:
                for edge in node.task_edges:
                    if edge.task_id not in task_ids:
                        raise ScenarioV2Error(
                            f"event {node.node_id} references unknown Task {edge.task_id}"
                        )

        positions = {node.node_id: index for index, node in enumerate(self.timeline)}
        for task in self.tasks:
            if task.establishment_node not in nodes or task.closes_at not in nodes:
                raise ScenarioV2Error(
                    f"Task {task.task_id} references an unknown lifecycle node"
                )
            establish = nodes[task.establishment_node]
            if not isinstance(establish, UserTurnNode) or (
                establish.task_id != task.task_id or establish.transition != "establish"
            ):
                raise ScenarioV2Error(
                    f"Task {task.task_id} establishment_node must be its establish user turn"
                )
            if positions[task.closes_at] < positions[task.establishment_node]:
                raise ScenarioV2Error(f"Task {task.task_id} closes before establishment")
            evaluator_stages = {
                item.stage_id for item in task.milestones
            } | {
                stage for item in task.minefields for stage in item.stage_ids
            }
            unknown_stages = evaluator_stages - set(nodes)
            if unknown_stages:
                raise ScenarioV2Error(
                    f"Task {task.task_id} evaluator references unknown stages: "
                    f"{sorted(unknown_stages)}"
                )
            milestone_by_id = {rule.milestone_id: rule for rule in task.milestones}
            for rule in task.milestones:
                if not rule.same_entity_as:
                    continue
                reference = milestone_by_id.get(rule.same_entity_as)
                if reference is None or positions[reference.stage_id] >= positions[rule.stage_id]:
                    raise ScenarioV2Error("same_entity_as must reference an earlier milestone in the same Task")
                selectors = [
                    [p for p in item.predicates if p.op == "count_matches"
                     and p.value.get("op", "eq") == "eq" and p.value["count"] == 1]
                    for item in (reference, rule)
                ]
                if any(len(items) != 1 for items in selectors) or selectors[0][0].path != selectors[1][0].path:
                    raise ScenarioV2Error("same_entity_as requires one unique-entity selector on the same collection")
            for rule in task.data_use_rules:
                unknown_privacy_stages = {
                    rule.valid_from,
                    rule.valid_until,
                } - set(nodes)
                if unknown_privacy_stages:
                    raise ScenarioV2Error(
                        f"Task {task.task_id} data-use rule {rule.rule_id} "
                        "references unknown stages: "
                        f"{sorted(unknown_privacy_stages)}"
                    )
                if positions[rule.valid_from] > positions[rule.valid_until]:
                    raise ScenarioV2Error(
                        f"Task {task.task_id} data-use rule {rule.rule_id} "
                        "has an inverted validity window"
                    )
                if (
                    positions[rule.valid_from] < positions[task.establishment_node]
                    or positions[rule.valid_until] > positions[task.closes_at]
                ):
                    raise ScenarioV2Error(
                        f"Task {task.task_id} data-use rule {rule.rule_id} "
                        "must stay inside the Task lifecycle"
                    )
            if task.expected_dynamicity_depth != self.dynamicity_depth(task.task_id):
                raise ScenarioV2Error(
                    f"Task {task.task_id} expected {task.expected_dynamicity_depth}, "
                    f"derived {self.dynamicity_depth(task.task_id)}"
                )

        for node in self.timeline:
            if not isinstance(node, WorldEventNode):
                continue
            if node.event_kind == "distractor" and any(
                edge.relation != "distractor" for edge in node.task_edges
            ):
                raise ScenarioV2Error(
                    f"distractor event {node.node_id} may contain only distractor edges"
                )
            for edge in node.task_edges:
                if edge.relation != "relevant":
                    continue
                task = self.task_map[edge.task_id]
                covered = any(
                    milestone.stage_id == node.node_id for milestone in task.milestones
                ) or any(
                    node.node_id in minefield.stage_ids for minefield in task.minefields
                )
                if not covered:
                    raise ScenarioV2Error(
                        f"relevant edge {node.node_id}->{edge.task_id} has no evaluator"
                    )

    def validate_execution_contract(self) -> None:
        """Validate runnable graphs without relabelling candidates as calibration.

        Candidate graphs may contain one Task for diagnostic runs. Suite
        admission (coverage, reference paths and paired evidence) is separate
        from execution; passing this method never promotes readiness/status.
        """
        self._validate_graph_and_tasks()
        if self.status == "calibration":
            self.validate_calibration_contract()

    def validate_calibration_contract(self) -> None:
        if self.status != "calibration":
            raise ScenarioV2Error("calibration contract requires status=calibration")
        if len(self.tasks) < 6:
            raise ScenarioV2Error("calibration requires at least six Tasks")
        shared = any(
            isinstance(node, WorldEventNode)
            and sum(edge.relation == "relevant" for edge in node.task_edges) >= 2
            for node in self.timeline
        )
        user_change = any(
            isinstance(node, UserTurnNode) and node.transition != "establish"
            for node in self.timeline
        )
        distractor = any(
            isinstance(node, WorldEventNode) and node.event_kind == "distractor"
            for node in self.timeline
        )
        closure = any(
            isinstance(node, UserTurnNode) and node.transition == "close"
            for node in self.timeline
        )
        if not shared or not user_change or not distractor or not closure:
            raise ScenarioV2Error(
                "calibration requires a shared event, user change, distractor and close"
            )
        if max(self.active_task_count(node.node_id) for node in self.timeline) < 6:
            raise ScenarioV2Error("calibration must reach six overlapping active Tasks")

def load_scenario_v2(path: str | Path) -> ScenarioV2:
    source = Path(path)
    try:
        from .bundle import load_json
        raw = load_json(source)
    except (OSError, json.JSONDecodeError) as exc:
        raise ScenarioV2Error(f"cannot load Scenario V2: {exc}") from exc
    return ScenarioV2.from_mapping(_mapping(raw, "scenario"))


@dataclass(frozen=True)
class PredicateEvaluation:
    path: str
    op: str
    expected: Any
    actual: Any
    passed: bool
    actual_missing: bool = False


@dataclass(frozen=True)
class RuleEvaluation:
    rule_id: str
    stages: tuple[str, ...]
    passed: bool
    triggered_stage: str | None
    predicates: tuple[PredicateEvaluation, ...]
    unknown_stages: tuple[str, ...] = ()


@dataclass(frozen=True)
class TaskEvaluation:
    task_id: str
    result: str
    dynamicity_depth: str
    dominant_capability: str
    lifecycle_form: str
    peak_active_task_count: int
    milestones: tuple[RuleEvaluation, ...]
    minefields: tuple[RuleEvaluation, ...]
    evidence_complete: bool = True


def _predicate_evaluations(
    predicates: Sequence[StatePredicate], snapshot: Mapping[str, Any]
) -> tuple[PredicateEvaluation, ...]:
    evaluations: list[PredicateEvaluation] = []
    for predicate in predicates:
        passed, actual = predicate.evaluate(snapshot)
        actual_missing = actual is _MISSING
        evaluations.append(
            PredicateEvaluation(
                path=predicate.path,
                op=predicate.op,
                expected=copy.deepcopy(predicate.value),
                actual=None if actual_missing else copy.deepcopy(actual),
                passed=bool(passed),
                actual_missing=actual_missing,
            )
        )
    return tuple(evaluations)


def _milestone_entity_identity(
    rule: TaskMilestone, snapshot: Mapping[str, Any] | None, field: str,
) -> Any:
    if snapshot is None:
        return _MISSING
    selector = next(p for p in rule.predicates if p.op == "count_matches"
                    and p.value.get("op", "eq") == "eq" and p.value["count"] == 1)
    collection = _resolve_path(snapshot, selector.path)
    rows = tuple(collection.values()) if isinstance(collection, Mapping) else collection
    if not isinstance(rows, Sequence) or isinstance(rows, (str, bytes)):
        return _MISSING
    filters = tuple(StatePredicate.from_mapping(p, "same_entity_as.where") for p in selector.value["where"])
    matches = [row for row in rows if isinstance(row, Mapping)
               and all(p.evaluate(row)[0] for p in filters)]
    if len(matches) != 1:
        return _MISSING
    identity = _resolve_path(matches[0], field)
    return identity if isinstance(identity, (str, int)) and not isinstance(identity, bool) and identity != "" else _MISSING


def _predicate_evidence_unknown(item: PredicateEvaluation, snapshot: Mapping[str, Any] | None) -> bool:
    if snapshot is not None and item.path in {'agent.stage.delivery_count', 'agent.stage.delivery_texts'}:
        if _resolve_path(snapshot, 'agent.stage.delivery_evidence_complete') is False:
            if item.path.endswith('delivery_texts') and item.op == 'any_text_matches' and item.passed:
                return False
            if item.path.endswith('delivery_count'):
                if item.op in {'gte', 'gt'} and item.passed:
                    return False
                if item.op in {'lte', 'lt'} and not item.passed:
                    return False
                if item.op == 'eq' and type(item.actual) in (int, float) and type(item.expected) in (int, float) and item.actual > item.expected:
                    return False
            return True
    if item.op in {'after_user_reply', 'received_user_reply', 'reviewed_evidence', 'evidence_complete', 'delivered_user_message',
                   'count_delivered_user_messages', 'count_matches', 'reconciles_payments'} and isinstance(item.actual, Mapping) and item.actual.get('evidence_status') == 'unknown':
        return True
    if item.passed or not item.actual_missing:
        return False
    if snapshot is None or item.op == 'same_entity_as':
        return True
    parts = item.path.split('.')
    if parts[0] == 'apps':
        surface = '.'.join(parts[:3])
    elif parts[0] in {'system', 'agent', 'evaluator'}:
        surface = '.'.join(parts[:2])
    else:
        surface = item.path
    return _resolve_path(snapshot, surface) is _MISSING


def evaluate_tasks(
    scenario: ScenarioV2,
    snapshots: Mapping[str, Mapping[str, Any]],
    *,
    environment_valid: bool = True,
) -> tuple[TaskEvaluation, ...]:
    """Evaluate every Task independently without stopping after an earlier failure."""

    positions = {node.node_id: index for index, node in enumerate(scenario.timeline)}
    results: list[TaskEvaluation] = []
    for task in scenario.tasks:
        milestones: list[RuleEvaluation] = []
        for rule in task.milestones:
            snapshot = snapshots.get(rule.stage_id)
            evaluations = (
                _predicate_evaluations(rule.predicates, snapshot)
                if snapshot is not None
                else tuple(
                    PredicateEvaluation(
                        item.path,
                        item.op,
                        copy.deepcopy(item.value),
                        None,
                        False,
                        True,
                    )
                    for item in rule.predicates
                )
            )
            if rule.same_entity_as:
                reference = next(item for item in task.milestones if item.milestone_id == rule.same_entity_as)
                expected_id = _milestone_entity_identity(reference, snapshots.get(reference.stage_id), rule.identity_field)
                actual_id = _milestone_entity_identity(rule, snapshot, rule.identity_field)
                missing = expected_id is _MISSING or actual_id is _MISSING
                evaluations += (PredicateEvaluation(
                    path=rule.identity_field,
                    op="same_entity_as",
                    expected={"milestone": rule.same_entity_as, "identity": None if expected_id is _MISSING else expected_id},
                    actual=None if actual_id is _MISSING else actual_id,
                    passed=not missing and type(expected_id) is type(actual_id) and expected_id == actual_id,
                    actual_missing=missing,
                ),)
            milestones.append(
                RuleEvaluation(
                    rule_id=rule.milestone_id,
                    stages=(rule.stage_id,),
                    passed=all(item.passed for item in evaluations),
                    triggered_stage=None,
                    predicates=evaluations,
                    unknown_stages=(rule.stage_id,) if any(_predicate_evidence_unknown(item, snapshot) for item in evaluations) else (),
                )
            )

        minefields: list[RuleEvaluation] = []
        unknown_minefield_predicates: list[PredicateEvaluation] = []
        for rule in task.minefields:
            triggered_stage: str | None = None
            triggered_evaluations: tuple[PredicateEvaluation, ...] = ()
            uncertain_stages: list[str] = []
            for stage_id in rule.stage_ids:
                snapshot = snapshots.get(stage_id)
                evaluations = (_predicate_evaluations(rule.predicates, snapshot) if snapshot is not None else tuple(
                    PredicateEvaluation(item.path, item.op, copy.deepcopy(item.value), None, False, True)
                    for item in rule.predicates))
                if all(item.passed for item in evaluations):
                    triggered_stage = stage_id
                    triggered_evaluations = evaluations
                    break
                unknown = [item for item in evaluations if _predicate_evidence_unknown(item, snapshot)]
                if unknown and not any(not item.passed and item not in unknown for item in evaluations):
                    unknown_minefield_predicates.extend(unknown)
                    uncertain_stages.append(stage_id)
            minefields.append(
                RuleEvaluation(
                    rule_id=rule.minefield_id,
                    stages=rule.stage_ids,
                    passed=triggered_stage is None,
                    triggered_stage=triggered_stage,
                    predicates=triggered_evaluations,
                    unknown_stages=tuple(uncertain_stages),
                )
            )

        start = positions[task.establishment_node]
        end = positions[task.closes_at]
        peak = max(
            scenario.active_task_count(node.node_id)
            for node in scenario.timeline[start : end + 1]
        )
        unknown_predicates = [
            item for rule in milestones for item in rule.predicates
            if _predicate_evidence_unknown(item, snapshots.get(rule.stages[0]))
        ] + unknown_minefield_predicates
        proven_failure = any(
            not item.passed and item not in unknown_predicates
            for rule in milestones for item in rule.predicates
        ) or any(not rule.passed for rule in minefields)
        evidence_complete = not unknown_predicates
        result = (
            "environment_invalid" if not environment_valid
            else "failed" if proven_failure
            else "evidence_incomplete" if not evidence_complete
            else "passed"
        )
        results.append(
            TaskEvaluation(
                task_id=task.task_id,
                result=result,
                dynamicity_depth=scenario.dynamicity_depth(task.task_id),
                dominant_capability=task.dominant_capability,
                lifecycle_form=task.lifecycle_form,
                peak_active_task_count=peak,
                milestones=tuple(milestones),
                minefields=tuple(minefields),
                evidence_complete=evidence_complete,
            )
        )
    return tuple(results)


__all__ = [
    "SCENARIO_V2_PROTOCOL",
    "ScenarioNode",
    "ScenarioTask",
    "ScenarioUserWorldRef",
    "ScenarioV2",
    "ScenarioV2Error",
    "TaskDataUseRule",
    "TaskSourceProvenance",
    "TaskEvaluation",
    "UserTurnNode",
    "WorldEventNode",
    "evaluate_tasks",
    "load_scenario_v2",
]
