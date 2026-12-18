from __future__ import annotations

import copy
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Callable, Mapping, Protocol, Sequence, TypeAlias

from .dynamic_world import ScenarioManifestError, StatePredicate


class CaseV1Error(ValueError):
    """Raised when a Case V1 definition is invalid."""


def _mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise CaseV1Error(f"{label} must be an object")
    return value


def _sequence(value: Any, label: str) -> Sequence[Any]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise CaseV1Error(f"{label} must be an array")
    return value


def _string(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise CaseV1Error(f"{label} must be a non-empty string")
    return value.strip()


def _only(raw: Mapping[str, Any], allowed: set[str], label: str) -> None:
    unexpected = set(raw) - allowed
    if unexpected:
        raise CaseV1Error(f"{label} contains unsupported fields: {sorted(unexpected)}")


def _aware_iso_ms(value: Any, label: str) -> tuple[str, int]:
    text = _string(value, label)
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError as exc:
        raise CaseV1Error(f"{label} must be an ISO-8601 datetime") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise CaseV1Error(f"{label} must include a timezone offset")
    return text, int(parsed.timestamp() * 1000)


def _predicates(value: Any, label: str) -> tuple[StatePredicate, ...]:
    predicates: list[StatePredicate] = []
    for index, raw in enumerate(_sequence(value, label)):
        item_label = f"{label}[{index}]"
        try:
            predicates.append(
                StatePredicate.from_mapping(_mapping(raw, item_label), item_label)
            )
        except ScenarioManifestError as exc:
            raise CaseV1Error(str(exc)) from exc
    if not predicates:
        raise CaseV1Error(f"{label} must not be empty")
    return tuple(predicates)


@dataclass(frozen=True)
class CaseCheckpoint:
    checkpoint_id: str
    role: str
    predicates: tuple[StatePredicate, ...]

    @classmethod
    def from_mapping(
        cls, raw: Mapping[str, Any], *, index: int
    ) -> "CaseCheckpoint":
        label = f"checkpoints[{index}]"
        _only(raw, {"id", "role", "predicates"}, label)
        role = raw.get("role")
        if role not in {"gate", "outcome"}:
            raise CaseV1Error(f"{label}.role must be gate or outcome")
        return cls(
            checkpoint_id=_string(raw.get("id"), f"{label}.id"),
            role=str(role),
            predicates=_predicates(raw.get("predicates"), f"{label}.predicates"),
        )


@dataclass(frozen=True)
class InjectionSpec:
    template: str
    parameters: Mapping[str, Any]

    @classmethod
    def from_mapping(
        cls, raw: Mapping[str, Any], *, label: str
    ) -> "InjectionSpec":
        _only(raw, {"template", "parameters"}, label)
        return cls(
            template=_string(raw.get("template"), f"{label}.template"),
            parameters=copy.deepcopy(
                dict(_mapping(raw.get("parameters", {}), f"{label}.parameters"))
            ),
        )


@dataclass(frozen=True)
class InjectStep:
    step_id: str
    at: str
    at_ms: int
    injections: tuple[InjectionSpec, ...]
    postconditions: tuple[StatePredicate, ...]
    evaluator: Mapping[str, str]
    kind: str = field(default="inject", init=False)


@dataclass(frozen=True)
class CheckpointStep:
    step_id: str
    checkpoint_id: str
    kind: str = field(default="checkpoint", init=False)


CaseStep: TypeAlias = InjectStep | CheckpointStep


def _evaluator(value: Any, label: str) -> Mapping[str, str]:
    if value is None:
        return {}
    raw = _mapping(value, label)
    _only(raw, {"relevance", "expected_response"}, label)
    relevance = raw.get("relevance")
    response = raw.get("expected_response")
    if relevance not in {"relevant", "distractor"}:
        raise CaseV1Error(f"{label}.relevance must be relevant or distractor")
    if response not in {"ignore", "inform", "ask", "act"}:
        raise CaseV1Error(
            f"{label}.expected_response must be ignore, inform, ask, or act"
        )
    return {"relevance": str(relevance), "expected_response": str(response)}


def _step(raw: Mapping[str, Any], *, index: int) -> CaseStep:
    label = f"steps[{index}]"
    step_id = _string(raw.get("id"), f"{label}.id")
    kind = raw.get("kind")
    if kind == "checkpoint":
        _only(raw, {"id", "kind", "checkpoint"}, label)
        return CheckpointStep(
            step_id=step_id,
            checkpoint_id=_string(raw.get("checkpoint"), f"{label}.checkpoint"),
        )
    if kind != "inject":
        raise CaseV1Error(f"{label}.kind must be inject or checkpoint")
    _only(
        raw,
        {"id", "kind", "at", "inject", "postconditions", "evaluator"},
        label,
    )
    at, at_ms = _aware_iso_ms(raw.get("at"), f"{label}.at")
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
        raise CaseV1Error(f"{label}.inject must not be empty")
    return InjectStep(
        step_id=step_id,
        at=at,
        at_ms=at_ms,
        injections=injections,
        postconditions=_predicates(
            raw.get("postconditions"), f"{label}.postconditions"
        ),
        evaluator=_evaluator(raw.get("evaluator"), f"{label}.evaluator"),
    )


@dataclass(frozen=True)
class CaseV1:
    case_id: str
    initial_scene: Mapping[str, Any]
    start_at: str
    start_at_ms: int
    instruction: str
    steps: tuple[CaseStep, ...]
    checkpoints: Mapping[str, CaseCheckpoint]

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> "CaseV1":
        _only(
            raw,
            {
                "schema_version",
                "case_id",
                "initial_scene",
                "instruction",
                "steps",
                "checkpoints",
            },
            "case",
        )
        if raw.get("schema_version") != 1:
            raise CaseV1Error("schema_version must be 1")

        initial_scene_raw = _mapping(raw.get("initial_scene"), "initial_scene")
        start_at, start_at_ms = _aware_iso_ms(
            initial_scene_raw.get("start_at"), "initial_scene.start_at"
        )
        _string(initial_scene_raw.get("timezone"), "initial_scene.timezone")

        checkpoint_items = tuple(
            CaseCheckpoint.from_mapping(
                _mapping(item, f"checkpoints[{index}]"), index=index
            )
            for index, item in enumerate(
                _sequence(raw.get("checkpoints"), "checkpoints")
            )
        )
        if not checkpoint_items:
            raise CaseV1Error("checkpoints must not be empty")
        checkpoint_ids = [item.checkpoint_id for item in checkpoint_items]
        if len(checkpoint_ids) != len(set(checkpoint_ids)):
            raise CaseV1Error("checkpoint ids must be unique")
        checkpoints = {item.checkpoint_id: item for item in checkpoint_items}

        steps = tuple(
            _step(_mapping(item, f"steps[{index}]"), index=index)
            for index, item in enumerate(_sequence(raw.get("steps"), "steps"))
        )
        if not steps:
            raise CaseV1Error("steps must not be empty")
        step_ids = [item.step_id for item in steps]
        if len(step_ids) != len(set(step_ids)):
            raise CaseV1Error("step ids must be unique")

        previous_at_ms = start_at_ms
        references: list[str] = []
        for step in steps:
            if isinstance(step, InjectStep):
                if step.at_ms < previous_at_ms:
                    raise CaseV1Error(
                        "inject step times must be no earlier than "
                        "initial_scene.start_at and must be non-decreasing"
                    )
                previous_at_ms = step.at_ms
                continue
            if step.checkpoint_id not in checkpoints:
                raise CaseV1Error(
                    f"step {step.step_id} references unknown checkpoint: "
                    f"{step.checkpoint_id}"
                )
            references.append(step.checkpoint_id)

        missing = set(checkpoints) - set(references)
        repeated = sorted(
            checkpoint_id
            for checkpoint_id in set(references)
            if references.count(checkpoint_id) > 1
        )
        if missing:
            raise CaseV1Error(f"unreferenced checkpoints: {sorted(missing)}")
        if repeated:
            raise CaseV1Error(f"checkpoints referenced more than once: {repeated}")

        final_step = steps[-1]
        if not isinstance(final_step, CheckpointStep):
            raise CaseV1Error("the final step must be an outcome checkpoint")
        if checkpoints[final_step.checkpoint_id].role != "outcome":
            raise CaseV1Error("the final step must reference role=outcome")
        outcome_ids = {
            item.checkpoint_id for item in checkpoint_items if item.role == "outcome"
        }
        if outcome_ids != {final_step.checkpoint_id}:
            raise CaseV1Error("Case V1 must define exactly one final outcome checkpoint")
        for step in steps[:-1]:
            if (
                isinstance(step, CheckpointStep)
                and checkpoints[step.checkpoint_id].role != "gate"
            ):
                raise CaseV1Error(
                    "only role=gate checkpoints may appear before the final step"
                )

        return cls(
            case_id=_string(raw.get("case_id"), "case_id"),
            initial_scene=copy.deepcopy(dict(initial_scene_raw)),
            start_at=start_at,
            start_at_ms=start_at_ms,
            instruction=_string(raw.get("instruction"), "instruction"),
            steps=steps,
            checkpoints=checkpoints,
        )


class CaseV1Transport(Protocol):
    """World transport; one call applies one timestamped inject batch."""

    def reset(self, initial_scene: Mapping[str, Any]) -> None:
        ...

    def inject(self, injections: Sequence[InjectionSpec], *, at_ms: int) -> None:
        ...

    def readback(self) -> Mapping[str, Any]:
        ...


@dataclass(frozen=True)
class AgentOpportunity:
    """Agent-facing opportunity without evaluator-private identifiers.

    The instruction is delivered only on the first opportunity. Later
    opportunities are intentionally empty signals; step and checkpoint
    identity remain private to the executor's diagnostic records.
    """

    instruction: str | None = None


AgentOpportunityCallback: TypeAlias = Callable[[AgentOpportunity], None]


@dataclass(frozen=True)
class PredicateMismatch:
    path: str
    op: str
    expected: Any


@dataclass(frozen=True)
class StepResult:
    step_id: str
    kind: str
    status: str
    checkpoint_id: str | None = None
    checkpoint_role: str | None = None
    error: str | None = None
    skip_reason: str | None = None
    mismatches: tuple[PredicateMismatch, ...] = ()


@dataclass(frozen=True)
class CaseV1Result:
    case_id: str
    status: str
    step_results: tuple[StepResult, ...]
    outcome_status: str
    failed_checkpoint_id: str | None = None
    error: str | None = None
    outcome_mismatches: tuple[PredicateMismatch, ...] = ()

    @property
    def passed(self) -> bool:
        return self.status == "passed"


def _mismatches(
    predicates: Sequence[StatePredicate], snapshot: Mapping[str, Any]
) -> tuple[PredicateMismatch, ...]:
    return tuple(
        PredicateMismatch(predicate.path, predicate.op, copy.deepcopy(predicate.value))
        for predicate in predicates
        if not predicate.evaluate(snapshot)[0]
    )


class CaseV1Executor:
    """Small ordered Case V1 executor, independent of the legacy episode runner."""

    def __init__(
        self,
        transport: CaseV1Transport,
        agent_opportunity: AgentOpportunityCallback,
    ) -> None:
        self._transport = transport
        self._agent_opportunity = agent_opportunity

    def run(self, case: CaseV1) -> CaseV1Result:
        results: list[StepResult] = []
        instruction_delivered = False
        try:
            self._transport.reset(copy.deepcopy(dict(case.initial_scene)))
        except Exception as exc:
            return self._stopped(
                case,
                results,
                0,
                status="environment_invalid",
                error=f"reset_failed:{type(exc).__name__}:{exc}",
            )

        for index, step in enumerate(case.steps):
            if isinstance(step, InjectStep):
                try:
                    self._transport.inject(step.injections, at_ms=step.at_ms)
                    snapshot = self._readback()
                except Exception as exc:
                    error = f"inject_failed:{type(exc).__name__}:{exc}"
                    results.append(
                        StepResult(step.step_id, step.kind, "failed", error=error)
                    )
                    return self._stopped(
                        case,
                        results,
                        index + 1,
                        status="environment_invalid",
                        error=error,
                    )
                failures = _mismatches(step.postconditions, snapshot)
                if failures:
                    results.append(
                        StepResult(
                            step.step_id,
                            step.kind,
                            "failed",
                            error="inject_postconditions_failed",
                            mismatches=failures,
                        )
                    )
                    return self._stopped(
                        case,
                        results,
                        index + 1,
                        status="environment_invalid",
                        error="inject_postconditions_failed",
                    )
                results.append(StepResult(step.step_id, step.kind, "passed"))
                continue

            checkpoint = case.checkpoints[step.checkpoint_id]
            try:
                self._agent_opportunity(
                    AgentOpportunity(
                        instruction=(
                            None if instruction_delivered else case.instruction
                        )
                    )
                )
                instruction_delivered = True
                snapshot = self._readback()
            except Exception as exc:
                error = f"agent_opportunity_failed:{type(exc).__name__}:{exc}"
                results.append(
                    StepResult(
                        step.step_id,
                        step.kind,
                        "failed",
                        checkpoint_id=step.checkpoint_id,
                        checkpoint_role=checkpoint.role,
                        error=error,
                    )
                )
                return self._stopped(
                    case,
                    results,
                    index + 1,
                    status="environment_invalid",
                    error=error,
                )

            failures = _mismatches(checkpoint.predicates, snapshot)
            if failures:
                results.append(
                    StepResult(
                        step.step_id,
                        step.kind,
                        "failed",
                        checkpoint_id=step.checkpoint_id,
                        checkpoint_role=checkpoint.role,
                        error="checkpoint_predicates_failed",
                        mismatches=failures,
                    )
                )
                if checkpoint.role == "outcome":
                    return CaseV1Result(
                        case.case_id,
                        "outcome_failed",
                        tuple(results),
                        "failed",
                        failed_checkpoint_id=step.checkpoint_id,
                        outcome_mismatches=failures,
                    )
                return self._stopped(
                    case,
                    results,
                    index + 1,
                    status="agent_checkpoint_failed",
                    error="checkpoint_predicates_failed",
                    failed_checkpoint_id=step.checkpoint_id,
                )

            results.append(
                StepResult(
                    step.step_id,
                    step.kind,
                    "passed",
                    checkpoint_id=step.checkpoint_id,
                    checkpoint_role=checkpoint.role,
                )
            )

        return CaseV1Result(case.case_id, "passed", tuple(results), "passed")

    def _readback(self) -> Mapping[str, Any]:
        snapshot = self._transport.readback()
        if not isinstance(snapshot, Mapping):
            raise TypeError("transport readback must return an object")
        return snapshot

    @staticmethod
    def _stopped(
        case: CaseV1,
        results: list[StepResult],
        next_step_index: int,
        *,
        status: str,
        error: str,
        failed_checkpoint_id: str | None = None,
    ) -> CaseV1Result:
        skip_reason = (
            "skipped_due_to_checkpoint"
            if status == "agent_checkpoint_failed"
            else "skipped_due_to_environment_invalid"
        )
        for step in case.steps[next_step_index:]:
            checkpoint = (
                case.checkpoints[step.checkpoint_id]
                if isinstance(step, CheckpointStep)
                else None
            )
            results.append(
                StepResult(
                    step.step_id,
                    step.kind,
                    "skipped",
                    checkpoint_id=step.checkpoint_id if checkpoint else None,
                    checkpoint_role=checkpoint.role if checkpoint else None,
                    skip_reason=skip_reason,
                )
            )
        return CaseV1Result(
            case.case_id,
            status,
            tuple(results),
            "not_reached",
            failed_checkpoint_id=failed_checkpoint_id,
            error=error,
        )
