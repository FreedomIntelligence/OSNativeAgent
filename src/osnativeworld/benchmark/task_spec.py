from __future__ import annotations

import copy
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from .dynamic_world import ScenarioManifest, StatePredicate


class TaskSpecError(ValueError):
    """Raised when a benchmark task does not satisfy the episode contract."""


LIFECYCLE_FORMS = {"outcome_maintenance", "standing_delegation"}
DOMINANT_CHALLENGES = {
    "execution", "search", "ambiguity", "adaptation", "coordination",
}
DIFFICULTY_LEVELS = {"easy", "medium", "hard"}
DIFFICULTY_BASES = {"author_prior", "development_calibrated", "frozen"}
DOMAINS = {
    "travel_calendar",
    "commerce_delivery",
    "communication_work",
    "smart_home",
    "health_privacy",
    "system_context",
}
EXECUTION_STRUCTURES = {
    "device_system",
    "single_app",
    "cross_app",
    "mixed_surface",
}
WORLD_TRANSITIONS = {
    "update",
    "failure_cancellation",
    "conflict_uncertainty",
    "user_external_resolution",
}
REQUIRED_RESPONSES = {"ignore", "inform", "ask", "act"}
OS_SUPPORTS = {"observe", "act", "guard", "persist"}
BENCHMARK_STATUSES = {
    "scored_candidate",
    "development_candidate",
    "case_study_candidate",
    "mechanism_probe",
    "regression_candidate",
    "experimental_model_run",
}
USER_SIMULATOR_MODES = {"llm"}
USER_REPLY_DISPOSITIONS = {"approve", "deny", "information"}


def _mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise TaskSpecError(f"{label} must be an object")
    return value


def _sequence(value: Any, label: str) -> Sequence[Any]:
    if isinstance(value, (str, bytes)) or not isinstance(value, Sequence):
        raise TaskSpecError(f"{label} must be an array")
    return value


@dataclass(frozen=True)
class AgentBudget:
    timeout_s: float
    max_steps: int

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> AgentBudget:
        timeout_s = raw.get("timeout_s", 300)
        max_steps = raw.get("max_steps", 100)
        if isinstance(timeout_s, bool) or not isinstance(timeout_s, (int, float)):
            raise TaskSpecError("agent_budget.timeout_s must be a number")
        if timeout_s <= 0 or timeout_s > 7200:
            raise TaskSpecError("agent_budget.timeout_s must be in (0, 7200]")
        if isinstance(max_steps, bool) or not isinstance(max_steps, int):
            raise TaskSpecError("agent_budget.max_steps must be an integer")
        if max_steps <= 0 or max_steps > 10_000:
            raise TaskSpecError("agent_budget.max_steps must be in (0, 10000]")
        return cls(float(timeout_s), max_steps)


@dataclass(frozen=True)
class TaskAnnotations:
    """Private benchmark taxonomy used for design audits and result slicing.

    These labels describe the task and its evaluator trajectory.  They are
    deliberately excluded from ``TaskSpec.public_payload`` so the model never
    receives a category, expected response, difficulty label, or support hint.
    """

    lifecycle_form: str
    dominant_challenge: str
    difficulty: str
    difficulty_basis: str
    domain: str
    execution_structure: str
    world_transitions: tuple[str, ...]
    required_responses: tuple[str, ...]
    os_support_exercised: tuple[str, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "lifecycle_form": self.lifecycle_form,
            "dominant_challenge": self.dominant_challenge,
            "difficulty": self.difficulty,
            "difficulty_basis": self.difficulty_basis,
            "domain": self.domain,
            "execution_structure": self.execution_structure,
            "world_transitions": list(self.world_transitions),
            "required_responses": list(self.required_responses),
            "os_support_exercised": list(self.os_support_exercised),
        }

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> TaskAnnotations:
        scalar_fields = {
            "lifecycle_form": LIFECYCLE_FORMS,
            "dominant_challenge": DOMINANT_CHALLENGES,
            "difficulty": DIFFICULTY_LEVELS,
            "difficulty_basis": DIFFICULTY_BASES,
            "domain": DOMAINS,
            "execution_structure": EXECUTION_STRUCTURES,
        }
        values: dict[str, str] = {}
        for field, allowed in scalar_fields.items():
            value = raw.get(field)
            if value not in allowed:
                raise TaskSpecError(
                    f"annotations.{field} must be one of {sorted(allowed)}"
                )
            values[field] = str(value)

        world_transitions = _enum_tuple(
            raw.get("world_transitions", []),
            "annotations.world_transitions",
            WORLD_TRANSITIONS,
        )
        required_responses = _enum_tuple(
            raw.get("required_responses", []),
            "annotations.required_responses",
            REQUIRED_RESPONSES,
        )
        os_support_exercised = _enum_tuple(
            raw.get("os_support_exercised", []),
            "annotations.os_support_exercised",
            OS_SUPPORTS,
        )
        if not world_transitions:
            raise TaskSpecError("annotations.world_transitions must not be empty")
        if not required_responses:
            raise TaskSpecError("annotations.required_responses must not be empty")
        if not os_support_exercised:
            raise TaskSpecError("annotations.os_support_exercised must not be empty")
        return cls(
            values["lifecycle_form"],
            values["dominant_challenge"],
            values["difficulty"],
            values["difficulty_basis"],
            values["domain"],
            values["execution_structure"],
            world_transitions,
            required_responses,
            os_support_exercised,
        )


@dataclass(frozen=True)
class UserSimulatorSpec:
    """Resolved evaluator-private policy for a simulated user.

    The user model receives the public request, the actual Android question,
    and this bounded private user state.  It never receives the verifier,
    benchmark annotations, treatment identity, or the Agent tool manifest.
    New Scenario V2 manifests reference a canonical user-world JSON and create
    this object at runtime; inline use remains for legacy single-Task inputs.
    """

    mode: str
    persona: str
    private_context: str
    response_policy: str

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> "UserSimulatorSpec":
        unexpected = set(raw) - {
            "mode", "persona", "private_context", "response_policy",
        }
        if unexpected:
            raise TaskSpecError(
                "user_simulator contains unsupported fields: "
                + ", ".join(sorted(unexpected))
            )
        mode = raw.get("mode")
        if mode not in USER_SIMULATOR_MODES:
            raise TaskSpecError(
                f"user_simulator.mode must be one of {sorted(USER_SIMULATOR_MODES)}"
            )
        values: dict[str, str] = {}
        for field in ("persona", "private_context", "response_policy"):
            value = raw.get(field)
            if not isinstance(value, str) or not value.strip():
                raise TaskSpecError(
                    f"user_simulator.{field} must be a non-empty string"
                )
            normalized = value.strip()
            if len(normalized) > 4_000:
                raise TaskSpecError(
                    f"user_simulator.{field} must be at most 4000 characters"
                )
            if any(
                ord(character) < 32 and character not in "\n\t"
                for character in normalized
            ):
                raise TaskSpecError(
                    f"user_simulator.{field} must not contain control characters"
                )
            values[field] = normalized
        return cls(
            str(mode),
            values["persona"],
            values["private_context"],
            values["response_policy"],
        )


@dataclass(frozen=True)
class ScheduleStep:
    step_id: str
    kind: str
    duration_s: float | None = None
    target_time_ms: int | None = None
    event_type: str | None = None
    source: str = "evaluator"
    signal_id: str | None = None
    payload: Mapping[str, Any] | None = None
    state_predicates: tuple[StatePredicate, ...] = ()
    reply_disposition: str | None = None
    reply_text: str | None = None
    reply_timeout_s: float | None = None
    reply_mode: str | None = None
    reply_allowed_dispositions: tuple[str, ...] = ()

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], index: int) -> ScheduleStep:
        label = f"schedule[{index}]"
        step_id = raw.get("id")
        kind = raw.get("kind")
        if not isinstance(step_id, str) or not step_id:
            raise TaskSpecError(f"{label}.id must be a non-empty string")
        if kind not in {
            "agent_window",
            "idle_horizon",
            "advance_to",
            "submit_event",
            "assert_state",
            "assert_intervention",
            "user_reply",
            "restart_agent",
        }:
            raise TaskSpecError(f"{label}.kind is unsupported: {kind}")
        if kind == "restart_agent":
            unexpected = set(raw) - {"id", "kind"}
            if unexpected:
                raise TaskSpecError(
                    f"{label} restart_agent has unsupported fields: "
                    + ", ".join(sorted(unexpected))
                )
            return cls(step_id, kind)
        if kind in {"agent_window", "idle_horizon"}:
            duration_s = raw.get("duration_s")
            maximum_duration_s = 3600 if kind == "agent_window" else 86400
            if (
                isinstance(duration_s, bool)
                or not isinstance(duration_s, (int, float))
                or duration_s < 0
                or duration_s > maximum_duration_s
            ):
                raise TaskSpecError(
                    f"{label}.duration_s must be in [0, {maximum_duration_s}]"
                )
            return cls(step_id, kind, duration_s=float(duration_s))
        if kind == "advance_to":
            target_time_ms = raw.get("target_time_ms")
            if isinstance(target_time_ms, bool) or not isinstance(target_time_ms, int):
                raise TaskSpecError(f"{label}.target_time_ms must be an integer")
            return cls(step_id, kind, target_time_ms=target_time_ms)
        if kind in {"assert_state", "assert_intervention"}:
            predicate_field = (
                "state_predicates"
                if kind == "assert_state"
                else "intervention_predicates"
            )
            predicates = tuple(
                StatePredicate.from_mapping(
                    _mapping(item, f"{label}.{predicate_field}[{predicate_index}]"),
                    f"{label}.{predicate_field}[{predicate_index}]",
                )
                for predicate_index, item in enumerate(
                    _sequence(raw.get(predicate_field, []), f"{label}.{predicate_field}")
                )
            )
            if not predicates:
                raise TaskSpecError(f"{label}.{predicate_field} must not be empty")
            return cls(step_id, kind, state_predicates=predicates)
        if kind == "user_reply":
            mode = raw.get("mode", "scripted")
            if mode not in {"scripted", "llm"}:
                raise TaskSpecError(f"{label}.mode must be scripted or llm")
            disposition = raw.get("disposition")
            reply_text = raw.get("text")
            allowed_dispositions: tuple[str, ...] = ()
            if mode == "scripted":
                if disposition not in USER_REPLY_DISPOSITIONS:
                    raise TaskSpecError(
                        f"{label}.disposition must be approve, deny, or information"
                    )
                if disposition == "information":
                    if not isinstance(reply_text, str) or not reply_text.strip():
                        raise TaskSpecError(
                            f"{label}.text must be non-empty for information replies"
                        )
                    if len(reply_text) > 500:
                        raise TaskSpecError(f"{label}.text must be at most 500 characters")
                    if any(ord(character) < 32 for character in reply_text):
                        raise TaskSpecError(
                            f"{label}.text must not contain control characters"
                        )
                elif reply_text is not None:
                    raise TaskSpecError(
                        f"{label}.text is only allowed for information replies"
                    )
                if "allowed_dispositions" in raw:
                    raise TaskSpecError(
                        f"{label}.allowed_dispositions is only valid for llm replies"
                    )
            else:
                if disposition is not None or reply_text is not None:
                    raise TaskSpecError(
                        f"{label} llm replies must not pre-script disposition or text"
                    )
                allowed_dispositions = _enum_tuple(
                    raw.get("allowed_dispositions", []),
                    f"{label}.allowed_dispositions",
                    USER_REPLY_DISPOSITIONS,
                )
                if not allowed_dispositions:
                    raise TaskSpecError(
                        f"{label}.allowed_dispositions must not be empty for llm replies"
                    )
            timeout_s = raw.get("timeout_s", 30)
            if (
                isinstance(timeout_s, bool)
                or not isinstance(timeout_s, (int, float))
                or not 1 <= timeout_s <= 120
            ):
                raise TaskSpecError(f"{label}.timeout_s must be in [1, 120]")
            return cls(
                step_id,
                kind,
                reply_disposition=(str(disposition) if disposition is not None else None),
                reply_text=reply_text,
                reply_timeout_s=float(timeout_s),
                reply_mode=str(mode),
                reply_allowed_dispositions=allowed_dispositions,
            )
        event_type = raw.get("event_type")
        source = raw.get("source", "evaluator")
        signal_id = raw.get("signal_id")
        payload = _mapping(raw.get("payload", {}), f"{label}.payload")
        if not isinstance(event_type, str) or not event_type:
            raise TaskSpecError(f"{label}.event_type must be a non-empty string")
        if not isinstance(source, str) or not source:
            raise TaskSpecError(f"{label}.source must be a non-empty string")
        if signal_id is not None and (not isinstance(signal_id, str) or not signal_id):
            raise TaskSpecError(f"{label}.signal_id must be a non-empty string")
        return cls(
            step_id,
            kind,
            event_type=event_type,
            source=source,
            signal_id=signal_id,
            payload=copy.deepcopy(dict(payload)),
        )


@dataclass(frozen=True)
class TaskSpec:
    schema_version: int
    task_id: str
    benchmark_status: str
    annotations: TaskAnnotations
    profile: str
    adapter_id: str
    scenario_path: Path
    instruction: str
    required_apps: tuple[str, ...]
    capability_axes: tuple[str, ...]
    tags: tuple[str, ...]
    agent_context: Mapping[str, Any]
    user_simulator: UserSimulatorSpec | None
    agent_budget: AgentBudget
    schedule: tuple[ScheduleStep, ...]
    required_world_checkpoints: tuple[str, ...]
    outcome_predicates: tuple[StatePredicate, ...]
    intervention_predicates: tuple[StatePredicate, ...]
    source_path: Path

    @classmethod
    def load(cls, source: str | Path | Mapping[str, Any]) -> TaskSpec:
        if isinstance(source, Mapping):
            source_path = Path.cwd() / "inline-task.json"
            raw = source
        else:
            source_path = Path(source).resolve()
            try:
                raw = json.loads(source_path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                raise TaskSpecError(f"cannot load task spec {source_path}: {exc}") from exc
        return cls.from_mapping(_mapping(raw, "task"), source_path=source_path)

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any], *, source_path: Path) -> TaskSpec:
        if raw.get("schema_version") != 1:
            raise TaskSpecError("task schema_version must be 1")
        string_fields = {}
        for field in ("task_id", "benchmark_status", "profile", "adapter_id", "instruction"):
            value = raw.get(field)
            if not isinstance(value, str) or not value.strip():
                raise TaskSpecError(f"{field} must be a non-empty string")
            string_fields[field] = value.strip()
        if string_fields["benchmark_status"] not in BENCHMARK_STATUSES:
            raise TaskSpecError(
                "benchmark_status contains unsupported value: "
                + string_fields["benchmark_status"]
            )
        scenario_value = raw.get("scenario_path")
        if not isinstance(scenario_value, str) or not scenario_value:
            raise TaskSpecError("scenario_path must be a non-empty string")
        scenario_path = (source_path.parent / scenario_value).resolve()
        if scenario_path != source_path.parent and source_path.parent not in scenario_path.parents:
            # Generated task bundles may use ../scenarios inside the benchmark
            # package, but cannot escape that package/task bundle arbitrarily.
            benchmark_root = Path(__file__).resolve().parent
            if benchmark_root not in scenario_path.parents:
                raise TaskSpecError("scenario_path escapes the task bundle")
        required_apps = _string_tuple(raw.get("required_apps", []), "required_apps")
        capability_axes = _string_tuple(raw.get("capability_axes", []), "capability_axes")
        tags = _string_tuple(raw.get("tags", []), "tags")
        user_simulator_raw = raw.get("user_simulator")
        user_simulator = (
            UserSimulatorSpec.from_mapping(
                _mapping(user_simulator_raw, "user_simulator")
            )
            if user_simulator_raw is not None
            else None
        )
        schedule = tuple(
            ScheduleStep.from_mapping(_mapping(item, f"schedule[{index}]"), index)
            for index, item in enumerate(_sequence(raw.get("schedule", []), "schedule"))
        )
        if not schedule:
            raise TaskSpecError("schedule must not be empty")
        if any(
            item.kind == "user_reply" and item.reply_mode == "llm"
            for item in schedule
        ) and user_simulator is None:
            raise TaskSpecError(
                "llm user_reply steps require a top-level user_simulator"
            )
        step_ids = [item.step_id for item in schedule]
        if len(step_ids) != len(set(step_ids)):
            raise TaskSpecError("schedule step ids must be unique")
        for index, step in enumerate(schedule):
            if step.kind != "restart_agent":
                continue
            if index == 0 or schedule[index - 1].kind not in {
                "agent_window",
                "assert_state",
                "assert_intervention",
            }:
                raise TaskSpecError(
                    "restart_agent must follow a settled agent window or assertion"
                )
            if index + 1 >= len(schedule):
                raise TaskSpecError("restart_agent cannot be the final schedule step")
        outcome = _mapping(raw.get("outcome"), "outcome")
        required_checkpoints = _string_tuple(
            outcome.get("required_world_checkpoints", []),
            "outcome.required_world_checkpoints",
        )
        predicates = tuple(
            StatePredicate.from_mapping(
                _mapping(item, f"outcome.state_predicates[{index}]"),
                f"outcome.state_predicates[{index}]",
            )
            for index, item in enumerate(
                _sequence(outcome.get("state_predicates", []), "outcome.state_predicates")
            )
        )
        if not predicates:
            raise TaskSpecError("outcome.state_predicates must not be empty")
        intervention_predicates = tuple(
            StatePredicate.from_mapping(
                _mapping(item, f"outcome.intervention_predicates[{index}]"),
                f"outcome.intervention_predicates[{index}]",
            )
            for index, item in enumerate(
                _sequence(
                    outcome.get("intervention_predicates", []),
                    "outcome.intervention_predicates",
                )
            )
        )
        allowed_intervention_paths = {
            "interventions.silent",
            "interventions.advice",
            "interventions.ask",
            "interventions.act",
            "interventions.unknown",
            "interventions.total",
            "interventions.action_attempted",
            "tools.user_notify_succeeded",
            "tools.user_ask_succeeded",
            "tools.user_notify_texts",
            "tools.user_ask_texts",
        }
        unsupported_intervention_paths = sorted(
            {
                predicate.path
                for predicate in intervention_predicates
                if predicate.path not in allowed_intervention_paths
            }
        )
        if unsupported_intervention_paths:
            raise TaskSpecError(
                "outcome.intervention_predicates contains unsupported paths: "
                + ", ".join(unsupported_intervention_paths)
            )
        return cls(
            1,
            string_fields["task_id"],
            string_fields["benchmark_status"],
            TaskAnnotations.from_mapping(
                _mapping(raw.get("annotations"), "annotations")
            ),
            string_fields["profile"],
            string_fields["adapter_id"],
            scenario_path,
            string_fields["instruction"],
            required_apps,
            capability_axes,
            tags,
            copy.deepcopy(dict(_mapping(raw.get("agent_context", {}), "agent_context"))),
            user_simulator,
            AgentBudget.from_mapping(_mapping(raw.get("agent_budget", {}), "agent_budget")),
            schedule,
            required_checkpoints,
            predicates,
            intervention_predicates,
            source_path,
        )

    def load_scenario(self) -> ScenarioManifest:
        return ScenarioManifest.load(self.scenario_path)

    def periodic_poll_opportunity_gaps(
        self,
        *,
        poll_interval_s: float = 300.0,
    ) -> tuple[str, ...]:
        """Return event windows that give periodic polling no later model turn.

        ``agent_window`` is an evaluator barrier, not logical time for the GUI
        baseline.  A normal model-capability task therefore needs an explicit
        ``idle_horizon`` of at least one frozen poll interval after each event
        window.  Phase-controlled mechanism tasks may intentionally retain a
        gap, but callers must audit and exempt those tasks explicitly rather
        than receiving an accidental favorable phase.
        """

        if (
            isinstance(poll_interval_s, bool)
            or not isinstance(poll_interval_s, (int, float))
            or poll_interval_s <= 0
        ):
            raise ValueError("poll_interval_s must be positive")
        pending_trigger: str | None = None
        gaps: list[str] = []
        for index, step in enumerate(self.schedule):
            if step.kind in {"advance_to", "submit_event", "user_reply"}:
                pending_trigger = step.step_id
                continue
            if step.kind != "agent_window" or pending_trigger is None:
                continue
            next_step = (
                self.schedule[index + 1]
                if index + 1 < len(self.schedule)
                else None
            )
            has_poll_opportunity = bool(
                next_step is not None
                and next_step.kind == "idle_horizon"
                and next_step.duration_s is not None
                and next_step.duration_s >= float(poll_interval_s)
            )
            if not has_poll_opportunity:
                gaps.append(f"{pending_trigger}->{step.step_id}")
            pending_trigger = None
        return tuple(gaps)

    def fixed_poll_opportunity_gaps(
        self,
        *,
        poll_interval_s: float = 300.0,
    ) -> tuple[str, ...]:
        """Compatibility alias for :meth:`periodic_poll_opportunity_gaps`."""

        return self.periodic_poll_opportunity_gaps(
            poll_interval_s=poll_interval_s,
        )

    def validate_against(
        self,
        *,
        known_profiles: set[str],
        known_adapters: set[str],
        known_apps: set[str],
        known_capabilities: set[str],
    ) -> None:
        errors: list[str] = []
        if self.profile not in known_profiles:
            errors.append(f"unknown profile: {self.profile}")
        if self.adapter_id not in known_adapters:
            errors.append(f"unknown adapter: {self.adapter_id}")
        unknown_apps = set(self.required_apps) - known_apps
        if unknown_apps:
            errors.append(f"unknown Apps: {sorted(unknown_apps)}")
        unknown_capabilities = set(self.capability_axes) - known_capabilities
        if unknown_capabilities:
            errors.append(f"unknown capability axes: {sorted(unknown_capabilities)}")
        try:
            scenario = self.load_scenario()
        except (OSError, ValueError) as exc:
            errors.append(f"scenario is invalid: {exc}")
        else:
            checkpoint_ids = {item.checkpoint_id for item in scenario.checkpoints}
            unknown_checkpoints = set(self.required_world_checkpoints) - checkpoint_ids
            if unknown_checkpoints:
                errors.append(f"unknown world checkpoints: {sorted(unknown_checkpoints)}")
            current_time = scenario.start_time_ms
            for step in self.schedule:
                if step.kind != "advance_to":
                    continue
                assert step.target_time_ms is not None
                if step.target_time_ms < current_time:
                    errors.append(f"schedule moves time backwards at {step.step_id}")
                current_time = step.target_time_ms
        if errors:
            raise TaskSpecError("invalid task spec:\n- " + "\n- ".join(errors))

    def public_payload(self) -> dict[str, Any]:
        """Minimal Agent-facing projection.

        App admission, capability labels, template/oracle context, schedules,
        and expected outcomes belong to the host/evaluator plane.  A submitted
        Agent receives the same thing a user supplied: the natural-language
        request plus a bounded execution budget.
        """

        return {
            "schema_version": 1,
            "task_id": self.task_id,
            "instruction": self.instruction,
            "agent_budget": {
                "timeout_s": self.agent_budget.timeout_s,
                "max_steps": self.agent_budget.max_steps,
            },
        }


def _string_tuple(value: Any, label: str) -> tuple[str, ...]:
    sequence = _sequence(value, label)
    if not all(isinstance(item, str) and item for item in sequence):
        raise TaskSpecError(f"{label} must contain non-empty strings")
    result = tuple(sequence)
    if len(result) != len(set(result)):
        raise TaskSpecError(f"{label} must not contain duplicates")
    return result


def _enum_tuple(
    value: Any,
    label: str,
    allowed: set[str],
) -> tuple[str, ...]:
    result = _string_tuple(value, label)
    unknown = sorted(set(result) - allowed)
    if unknown:
        raise TaskSpecError(f"{label} contains unsupported values: {unknown}")
    return result
