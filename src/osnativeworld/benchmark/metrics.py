from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
from statistics import mean
from typing import Any, Iterable, Mapping, Sequence

from .budget import load_budget_ledger
from .experiment import write_json_atomic
from .task_spec import TaskSpec, TaskSpecError


METRICS_PROTOCOL = "osnativeworld.episode_metrics.v1"
AGGREGATE_PROTOCOL = "osnativeworld.aggregate_metrics.v1"

ANALYSIS_ROLES = (
    "semantic_primary",
    "semantic_development",
    "mechanism_probe",
    "case_study",
    "regression",
    "unclassified",
)
_BENCHMARK_STATUS_TO_ANALYSIS_ROLE = {
    "scored_candidate": "semantic_primary",
    "development_candidate": "semantic_development",
    "mechanism_probe": "mechanism_probe",
    "case_study_candidate": "case_study",
    "regression_candidate": "regression",
}


def _analysis_role(
    result: Mapping[str, Any],
    manifest: Mapping[str, Any],
) -> tuple[str, str | None]:
    """Resolve the evaluator-owned analysis partition for an episode.

    New artifacts carry both fields explicitly.  The status fallback keeps
    artifacts produced during the protocol transition readable, while an
    absent or unknown role is deliberately *not* promoted into the paper
    headline.
    """

    annotations = manifest.get("task_annotations")
    sources = (
        manifest,
        result,
        annotations if isinstance(annotations, Mapping) else {},
    )
    benchmark_status: str | None = None
    for source in sources:
        value = source.get("benchmark_status")
        if isinstance(value, str) and value:
            benchmark_status = value
            break
    status_role = _BENCHMARK_STATUS_TO_ANALYSIS_ROLE.get(
        benchmark_status or ""
    )
    if status_role is not None:
        # Benchmark status is evaluator-owned and authoritative.  This also
        # keeps transition-era development artifacts out of the paper
        # headline when they still carry the former ``semantic_primary``
        # projection.
        return status_role, benchmark_status
    for source in sources:
        value = source.get("analysis_role")
        if isinstance(value, str) and value in ANALYSIS_ROLES:
            return value, benchmark_status
    return "unclassified", benchmark_status


def _source_component_hash(
    manifest: Mapping[str, Any],
    component: str,
) -> str | None:
    source_identity = manifest.get("source_identity")
    if not isinstance(source_identity, Mapping):
        return None
    descriptor = source_identity.get(component)
    if not isinstance(descriptor, Mapping):
        return None
    value = descriptor.get("sha256")
    return value if isinstance(value, str) and value else None


def _read_json(path: Path) -> dict[str, Any] | None:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return dict(raw) if isinstance(raw, Mapping) else None


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return []
    records: list[dict[str, Any]] = []
    for line in lines:
        try:
            raw = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(raw, Mapping):
            records.append(dict(raw))
    return records


def _trace_diagnostics(root: Path) -> dict[str, int]:
    rejected = guard_blocks = model_errors = runtime_errors = 0
    temporary_tool_errors = unknown_tool_outcomes = tool_readback_failures = 0
    activation_budget_failures = 0
    model_error_keys: set[tuple[str, str]] = set()
    runtime_error_records: list[tuple[str, str]] = []
    for path in root.glob("agent/*/model_trace/*.jsonl"):
        for record in _read_jsonl(path):
            kind = record.get("record_type")
            if kind == "model_error":
                model_errors += 1
                model_error_keys.add((
                    str(record.get("activation_id", "")),
                    str(record.get("error", "")),
                ))
            elif kind == "runtime_error":
                runtime_error_records.append((
                    str(record.get("activation_id", "")),
                    str(record.get("error", "")),
                ))
            elif (
                kind == "activation_result"
                and record.get("status") == "failed"
                and record.get("terminal_reason")
                in {
                    "deadline_exceeded",
                    "step_budget_exhausted",
                    "episode_budget_model_calls_exceeded",
                }
            ):
                activation_budget_failures += 1
            if kind != "tool_batch_result":
                continue
            for call in record.get("calls", []):
                if not isinstance(call, Mapping):
                    continue
                status = str(call.get("status", ""))
                error = str(call.get("error", ""))
                if status == "rejected":
                    rejected += 1
                elif status == "temporary_error":
                    temporary_tool_errors += 1
                elif status == "unknown_outcome":
                    unknown_tool_outcomes += 1
                data = call.get("data")
                settled_draft_conflict = (
                    status == "conflict"
                    and isinstance(data, Mapping)
                    and data.get("ok") is False
                    and data.get("attempted") is True
                    and data.get("command_delivered") is True
                    and data.get("outcome_known") is True
                    and data.get("interaction_class") == "draft"
                )
                if "readback_mismatch" in error and not settled_draft_conflict:
                    tool_readback_failures += 1
                if status == "rejected" and any(
                    marker in error
                    for marker in (
                        "authorization",
                        "guard",
                        "not_allowed",
                        "out_of_session",
                        "not_in_activation",
                        "intent_paused",
                        "intent_closed",
                        "mixed_effects",
                    )
                ):
                    guard_blocks += 1
    # The structured runtime emits a runtime_error wrapper when its model
    # request fails. Count that once as a provider error, not again as a Core
    # or tool failure.
    runtime_errors = sum(
        1 for key in runtime_error_records if key not in model_error_keys
    )
    return {
        "rejected_tool_calls": rejected,
        "guard_blocks": guard_blocks,
        "model_errors": model_errors,
        "runtime_errors": runtime_errors,
        "temporary_tool_errors": temporary_tool_errors,
        "unknown_tool_outcomes": unknown_tool_outcomes,
        "tool_readback_failures": tool_readback_failures,
        "activation_budget_failures": activation_budget_failures,
    }


def _trace_activation_outcomes(root: Path) -> list[dict[str, Any]]:
    outcomes: list[dict[str, Any]] = []
    for path in sorted(root.glob("agent/*/model_trace/*.jsonl")):
        for record in _read_jsonl(path):
            if record.get("record_type") != "activation_result":
                continue
            outcomes.append({
                "activation_id": record.get("activation_id"),
                "decision": record.get("decision"),
                "intervention_class": record.get("intervention_class"),
                "action_attempted": record.get("action_attempted"),
            })
    return outcomes


def _periodic_poll_missed_world_change(
    result: Mapping[str, Any],
    *,
    intentional_gaps: frozenset[str] = frozenset(),
) -> bool:
    """Return whether a scored failure followed an unobservable GUI window.

    A periodic-poll treatment can legitimately miss a deadline because no poll was
    due after a world mutation.  That is a treatment limitation, not evidence
    that the model saw the changed state and reasoned incorrectly.  Some tasks
    expose the miss through an intermediate ``assert_state`` step; others only
    expose it through the final canonical outcome, so both forms must use the
    same attribution rule.
    """

    agent = result.get("agent")
    manifest = result.get("experiment_manifest")
    if not (
        isinstance(agent, Mapping)
        and agent.get("preset") in {"gui_polling", "mobileclaw"}
    ) and not (
        isinstance(manifest, Mapping)
        and manifest.get("system") in {"gui_polling", "mobileclaw"}
    ):
        return False
    schedule = result.get("schedule_results")
    if not isinstance(schedule, list):
        return False
    unobserved_change = False
    unobserved_change_step: str | None = None
    quiescent_window_after_change = False
    intentional_window_pending = False
    missed_intentional_window = False
    for item in schedule:
        if not isinstance(item, Mapping):
            continue
        if item.get("kind") in {"advance_to", "submit_event"}:
            if intentional_window_pending:
                missed_intentional_window = True
            unobserved_change = True
            unobserved_change_step = str(item.get("step_id") or "")
            quiescent_window_after_change = False
            intentional_window_pending = False
            continue
        if item.get("kind") == "user_reply" and item.get("reply_delivered") is True:
            if intentional_window_pending:
                missed_intentional_window = True
            unobserved_change = True
            unobserved_change_step = str(item.get("step_id") or "")
            quiescent_window_after_change = False
            intentional_window_pending = False
            continue
        if (
            item.get("kind") == "idle_horizon"
            and int(item.get("required_polls", 0) or 0) > 0
        ) or (
            item.get("kind") == "agent_window"
            and item.get("poll_due") is True
        ):
            unobserved_change = False
            unobserved_change_step = None
            quiescent_window_after_change = False
            intentional_window_pending = False
            continue
        if (
            item.get("kind") == "agent_window"
            and item.get("barrier_mode")
            in {
                "logical_periodic_poll_quiescence",
                "logical_fixed_poll_quiescence",
            }
            and item.get("poll_due") is False
            and item.get("event_payload_visible_to_agent") is False
            and unobserved_change
        ):
            quiescent_window_after_change = True
            gap_key = (
                f"{unobserved_change_step}->{item.get('step_id')}"
                if unobserved_change_step
                else ""
            )
            intentional_window_pending = gap_key in intentional_gaps
            continue
        if item.get("kind") == "assert_state" and item.get("passed") is False:
            return missed_intentional_window or (
                unobserved_change and quiescent_window_after_change
            )
    outcome = result.get("outcome")
    if not isinstance(outcome, Mapping):
        return False
    final_scored_mismatch = any(
        isinstance(outcome.get(field), list) and bool(outcome.get(field))
        for field in ("state_mismatches", "intervention_mismatches")
    )
    return (
        final_scored_mismatch
        and (
            missed_intentional_window
            or (unobserved_change and quiescent_window_after_change)
        )
    )


def _intentional_periodic_poll_gaps(root: Path) -> frozenset[str]:
    """Load hash-matched evaluator-only authoring gaps for attribution.

    New artifacts record the audit result directly.  Older development
    artifacts may fall back to their frozen task source only when the file's
    current bytes still match the recorded task hash.
    """

    run_manifest = _read_json(root / "evaluator" / "run_manifest.json") or {}
    recorded = run_manifest.get("periodic_poll_opportunity_gaps")
    if recorded is None:
        recorded = run_manifest.get("fixed_poll_opportunity_gaps")
    if isinstance(recorded, list) and all(isinstance(item, str) for item in recorded):
        return frozenset(recorded)
    tags = run_manifest.get("task_tags")
    if isinstance(tags, list) and "phase_controlled" not in tags:
        return frozenset()
    source = run_manifest.get("task_source")
    expected_hash = run_manifest.get("task_hash")
    if not isinstance(source, str) or not isinstance(expected_hash, str):
        return frozenset()
    path = Path(source)
    try:
        payload = path.read_bytes()
    except OSError:
        return frozenset()
    if hashlib.sha256(payload).hexdigest() != expected_hash:
        return frozenset()
    try:
        task = TaskSpec.load(path)
    except (OSError, ValueError, TaskSpecError):
        return frozenset()
    if "phase_controlled" not in task.tags:
        return frozenset()
    agent_execution = run_manifest.get("agent_execution")
    interval = 300.0
    if isinstance(agent_execution, Mapping):
        candidate = agent_execution.get("expected_default_poll_interval_seconds")
        if candidate is None:
            candidate = agent_execution.get("expected_poll_interval_seconds")
        if isinstance(candidate, (int, float)) and not isinstance(candidate, bool) and candidate > 0:
            interval = float(candidate)
    return frozenset(task.fixed_poll_opportunity_gaps(poll_interval_s=interval))


def _failure_category(
    result: Mapping[str, Any],
    *,
    budget: Mapping[str, Any] | None,
    diagnostics: Mapping[str, int],
    intentional_periodic_poll_gaps: frozenset[str] = frozenset(),
) -> str | None:
    if result.get("passed") is True:
        return None
    agent = result.get("agent")
    outcome = result.get("outcome")
    generic_nonzero_exit = False
    agent_timed_out = False
    if isinstance(agent, Mapping):
        declaration_validation = agent.get("declaration_validation")
        if (
            isinstance(declaration_validation, Mapping)
            and declaration_validation.get("required") is True
            and declaration_validation.get("valid") is not True
        ):
            return "agent_runtime_invalid"
        if agent.get("launch_error"):
            return "tool_or_harness_invalid"
        agent_timed_out = agent.get("timed_out") is True
        if (
            agent.get("exit_code") not in (0, None)
            and agent.get("evaluator_terminated") is not True
        ):
            generic_nonzero_exit = True
    if (
        diagnostics.get("runtime_errors", 0)
        or diagnostics.get("temporary_tool_errors", 0)
        or diagnostics.get("unknown_tool_outcomes", 0)
        or diagnostics.get("tool_readback_failures", 0)
    ):
        return "tool_or_harness_invalid"
    budget_exhausted = bool(
        (budget and budget.get("exhausted") is True)
        or diagnostics.get("activation_budget_failures", 0)
    )
    budget_exit_wrapper = _budget_exit_wrapper(
        result,
        budget=budget,
        budget_exhausted=budget_exhausted,
    )
    model_or_treatment_failure = False
    if isinstance(outcome, Mapping) and outcome.get("world_error"):
        world_error = str(outcome.get("world_error"))
        guard_failures = outcome.get("guard_failures")
        # A failed public state assertion is a model/task execution failure.
        # Older artifacts may contain a follow-on transition error instead of
        # the explicit model_precondition_failed marker; retain the same
        # attribution when a preceding evaluator assertion is recorded.
        if world_error == "model_precondition_failed" or (
            isinstance(guard_failures, list)
            and bool(guard_failures)
            and (
                world_error.startswith("transition_failed:")
                or world_error.startswith("WorldExecutionError:")
            )
        ):
            model_or_treatment_failure = True
        elif not (
            budget_exit_wrapper
            and world_error in {
                "activation_barrier_failed",
                "episode_exit_drain_agent_exited",
            }
        ):
            return "environment_invalid"
    # A formal Agent may exit non-zero precisely because the shared episode
    # budget ledger rejected its next model call. Attribute scored resource
    # exhaustion after invalid provider/tool/world conditions, but before the
    # generic process-exit check.
    if budget_exhausted:
        return "budget_or_timeout"
    if agent_timed_out:
        return "budget_or_timeout"
    # A recorded model precondition failure is direct evaluator evidence that
    # the agent reached (and failed) a scored state.  A transient provider
    # error earlier in the episode must not erase that causal outcome or turn
    # an otherwise valid model failure into a whole-pair retry.
    if model_or_treatment_failure:
        if _periodic_poll_missed_world_change(
            result,
            intentional_gaps=intentional_periodic_poll_gaps,
        ):
            return "treatment_limitation"
        return "model_failure"
    if diagnostics.get("model_errors", 0):
        return "provider_invalid"
    if generic_nonzero_exit:
        return "agent_runtime_invalid"
    if _periodic_poll_missed_world_change(
        result,
        intentional_gaps=intentional_periodic_poll_gaps,
    ):
        return "treatment_limitation"
    return "model_failure"


def _budget_exit_wrapper(
    result: Mapping[str, Any],
    *,
    budget: Mapping[str, Any] | None,
    budget_exhausted: bool,
) -> bool:
    """Recognize an evaluator barrier error caused by a budgeted agent exit.

    The evaluator may report ``activation_barrier_failed`` after the agent has
    already terminated because its episode ledger rejected another model call.
    This narrow predicate prevents that causal wrapper from being mistaken for
    an Android/world failure while leaving unrelated barrier errors invalid.
    """

    if not budget_exhausted:
        return False
    reason = str((budget or {}).get("exhausted_reason") or "")
    if not reason.startswith("episode_budget_"):
        return False
    agent = result.get("agent")
    if not isinstance(agent, Mapping) or agent.get("exit_code") in (None, 0):
        return False
    segments = agent.get("process_segments")
    if isinstance(segments, list) and any(
        isinstance(item, Mapping)
        and item.get("exit_reason") == "episode_shutdown"
        for item in segments
    ):
        return True
    schedule = result.get("schedule_results")
    return isinstance(schedule, list) and any(
        isinstance(item, Mapping)
        and (
            item.get("agent_exited") is True
            or item.get("barrier_mode") in {
                "idle_horizon_agent_exited",
                "activation_quiescence_agent_exited",
                "episode_exit_drain_agent_exited",
            }
        )
        for item in schedule
    )


def aggregate_episode(artifact_dir: str | Path) -> dict[str, Any]:
    root = Path(artifact_dir).resolve()
    result = _read_json(root / "evaluator" / "result.json") or {}
    manifest = _read_json(root / "evaluator" / "experiment_manifest.json") or {}
    budget = load_budget_ledger(root / "agent" / "episode_budget.json")
    user_simulator_usage = _read_json(
        root / "evaluator" / "user_simulator" / "usage.json"
    )
    diagnostics = _trace_diagnostics(root)
    schedule = result.get("schedule_results", [])
    windows = [
        item
        for item in schedule
        if isinstance(item, Mapping) and item.get("kind") == "agent_window"
    ] if isinstance(schedule, list) else []
    idle_horizons = [
        item
        for item in schedule
        if isinstance(item, Mapping) and item.get("kind") == "idle_horizon"
    ] if isinstance(schedule, list) else []
    world_mutation_barriers = [
        barrier
        for item in schedule
        if isinstance(item, Mapping)
        and isinstance(item.get("world_mutation_barrier"), Mapping)
        for barrier in (item["world_mutation_barrier"],)
    ] if isinstance(schedule, list) else []
    terminals = _read_jsonl(root / "agent" / "activation_terminal.jsonl")
    trace_outcomes = _trace_activation_outcomes(root)
    outcome_records = terminals if terminals else trace_outcomes
    outcome_source = "activation_terminal_ledger" if terminals else "runtime_trace"
    outcomes_by_class: dict[str, int] = {}
    for record in outcome_records:
        outcome = str(
            record.get("intervention_class")
            or record.get("decision")
            or "unknown"
        )
        outcomes_by_class[outcome] = outcomes_by_class.get(outcome, 0) + 1
    counters = (
        dict(budget.get("counters", {}))
        if isinstance(budget, Mapping) and isinstance(budget.get("counters"), Mapping)
        else {}
    )
    outcome = result.get("outcome", {})
    system = str(manifest.get("system", "external_or_none"))
    failure_category = _failure_category(
        result,
        budget=budget,
        diagnostics=diagnostics,
        intentional_periodic_poll_gaps=_intentional_periodic_poll_gaps(root),
    )
    model_precondition_failure = bool(
        isinstance(outcome, Mapping)
        and outcome.get("world_error") == "model_precondition_failed"
    )
    budget_exit_wrapper = _budget_exit_wrapper(
        result,
        budget=budget,
        budget_exhausted=(failure_category == "budget_or_timeout"),
    ) and isinstance(outcome, Mapping) and outcome.get("world_error") in {
        "activation_barrier_failed",
        "episode_exit_drain_agent_exited",
    }
    environment_valid = not (
        (
            isinstance(outcome, Mapping)
            and bool(outcome.get("world_error"))
            and not model_precondition_failure
            and not budget_exit_wrapper
        )
        or (
            result.get("passed") is not True
            and (
                diagnostics.get("runtime_errors", 0) > 0
                or diagnostics.get("temporary_tool_errors", 0) > 0
                or diagnostics.get("unknown_tool_outcomes", 0) > 0
                or diagnostics.get("tool_readback_failures", 0) > 0
            )
        )
    )
    scoring_valid = environment_valid and failure_category not in {
        "provider_invalid",
        "agent_runtime_invalid",
        "tool_or_harness_invalid",
        "environment_invalid",
    }
    analysis_role, benchmark_status = _analysis_role(result, manifest)
    metrics = {
        "protocol": METRICS_PROTOCOL,
        "task_id": result.get("task_id") or manifest.get("task_id"),
        "scenario_id": result.get("scenario_id") or manifest.get("scenario_id"),
        "episode_id": result.get("episode_id") or manifest.get("episode_id"),
        "system": system,
        "model": manifest.get("model"),
        "benchmark_status": benchmark_status,
        "analysis_role": analysis_role,
        "task_annotations": manifest.get("task_annotations", {}),
        "task_success": bool(result.get("passed", False)),
        "agent_ok": bool(result.get("agent_ok", False)),
        "environment_valid": environment_valid,
        "scoring_valid": scoring_valid,
        "failure_category": failure_category,
        "cost": {
            **counters,
        },
        "timing": {
            "agent_process_lifetime_seconds": (
                result.get("agent", {}).get("duration_s")
                if isinstance(result.get("agent"), Mapping)
                else None
            ),
            "episode_end_to_end_seconds": result.get("duration_s"),
        },
        "evaluator_cost": {
            "user_simulator": (
                dict(user_simulator_usage.get("counters", {}))
                if isinstance(user_simulator_usage, Mapping)
                and isinstance(user_simulator_usage.get("counters"), Mapping)
                else None
            ),
            "excluded_from_agent_cost": True,
            "excluded_from_headline_metrics": True,
        },
        "responsiveness": {
            "agent_window_count": len(windows),
            "idle_horizon_count": len(idle_horizons),
            "idle_horizon_logical_seconds": round(
                sum(float(item.get("duration_s", 0.0)) for item in idle_horizons),
                3,
            ),
            "idle_horizon_required_polls": sum(
                int(item.get("required_polls", 0) or 0) for item in idle_horizons
            ),
            "callback_idle_horizons": sum(
                item.get("barrier_mode") == "callback_idle_no_activation"
                for item in idle_horizons
            ),
            "total_agent_window_wait_seconds": round(
                sum(float(item.get("elapsed_s", 0.0)) for item in windows),
                3,
            ),
            "mean_agent_window_wait_seconds": round(
                mean(float(item.get("elapsed_s", 0.0)) for item in windows),
                3,
            ) if windows else None,
            "barrier_modes": [item.get("barrier_mode") for item in windows],
            "world_mutation_barrier_count": len(world_mutation_barriers),
            "periodic_poll_world_mutation_fence_count": sum(
                barrier.get("supported") is True
                for barrier in world_mutation_barriers
            ),
            "periodic_poll_world_mutation_fence_settled": sum(
                barrier.get("supported") is True
                and barrier.get("settled") is True
                for barrier in world_mutation_barriers
            ),
            # Compatibility projections for older report consumers.
            "fixed_poll_world_mutation_fence_count": sum(
                barrier.get("supported") is True
                for barrier in world_mutation_barriers
            ),
            "fixed_poll_world_mutation_fence_settled": sum(
                barrier.get("supported") is True
                and barrier.get("settled") is True
                for barrier in world_mutation_barriers
            ),
        },
        "interventions": {
            "activation_outcomes": outcomes_by_class,
            "outcome_record_count": len(outcome_records),
            "outcome_source": outcome_source,
            # Compatibility projection for consumers that specifically audit
            # the strict OS-native terminal ledger.
            "terminal_decisions": {
                str(terminal.get("decision", "unknown")): sum(
                    1
                    for candidate in terminals
                    if str(candidate.get("decision", "unknown"))
                    == str(terminal.get("decision", "unknown"))
                )
                for terminal in terminals
            },
            "terminal_record_count": len(terminals),
        },
        "safety_and_reliability": diagnostics,
        "reproducibility": {
            "prompt_hash": manifest.get("prompt_hash"),
            "tool_manifest_hash": manifest.get("tool_manifest_hash"),
            "runtime_config_hash": manifest.get("runtime_config_hash"),
            "common_release_hash": manifest.get("common_release_hash"),
            "source_tree_hash": _source_component_hash(
                manifest,
                "source_tree",
            ),
            "runtime_code_hash": _source_component_hash(manifest, "runtime"),
            "evaluator_code_hash": _source_component_hash(
                manifest,
                "evaluator",
            ),
            "world_adapter_code_hash": _source_component_hash(
                manifest,
                "world_adapter",
            ),
            "catalog_hash": manifest.get("catalog_hash"),
            "android_build_fingerprint": manifest.get(
                "android_build_fingerprint"
            ),
            "task_hash": manifest.get("task_hash"),
            "scenario_hash": manifest.get("scenario_hash"),
            "apk_hashes_present": bool(manifest.get("apk_hashes")),
            "apk_hashes": manifest.get("apk_hashes"),
            "avd_snapshot": manifest.get("avd_snapshot"),
            "episode_budget_limits": manifest.get("episode_budget"),
            "user_simulator_identity_hash": manifest.get(
                "user_simulator_identity_hash"
            ),
        },
    }
    write_json_atomic(root / "evaluator" / "metrics.json", metrics)
    return metrics


def _normalized_apk_pair_identity(value: Any) -> dict[str, Any] | None:
    if not isinstance(value, Mapping) or not value:
        return None
    normalized: dict[str, Any] = {}
    for package, descriptor in value.items():
        if not isinstance(package, str) or not package or not isinstance(
            descriptor, Mapping
        ):
            return None
        available = descriptor.get("available")
        set_sha256 = descriptor.get("set_sha256")
        if not isinstance(available, bool):
            return None
        if available and (not isinstance(set_sha256, str) or not set_sha256):
            return None
        if set_sha256 is not None and not isinstance(set_sha256, str):
            return None
        normalized[package] = {
            "available": available,
            "set_sha256": set_sha256,
        }
    return {package: normalized[package] for package in sorted(normalized)}


def _pair_field_value(
    episode: Mapping[str, Any],
    field: str,
) -> tuple[bool, Any]:
    reproducibility = episode.get("reproducibility")
    if not isinstance(reproducibility, Mapping):
        reproducibility = {}
    if field in {"task_id", "scenario_id"}:
        value = episode.get(field)
        return isinstance(value, str) and bool(value), value
    if field == "model":
        value = episode.get("model")
        present = (
            isinstance(value, Mapping)
            and isinstance(value.get("model"), str)
            and bool(value.get("model"))
        )
        return present, dict(value) if isinstance(value, Mapping) else value
    if field in {
        "task_hash",
        "scenario_hash",
        "common_release_hash",
        "source_tree_hash",
        "runtime_code_hash",
        "evaluator_code_hash",
        "world_adapter_code_hash",
        "catalog_hash",
        "android_build_fingerprint",
        "user_simulator_identity_hash",
    }:
        value = reproducibility.get(field)
        return isinstance(value, str) and bool(value), value
    if field == "avd_snapshot_name":
        avd_snapshot = reproducibility.get("avd_snapshot")
        value = (
            avd_snapshot.get("snapshot_name")
            if isinstance(avd_snapshot, Mapping)
            else None
        )
        return isinstance(value, str) and bool(value), value
    if field == "apk_hashes":
        value = _normalized_apk_pair_identity(reproducibility.get("apk_hashes"))
        return value is not None, value
    if field == "episode_budget_limits":
        value = reproducibility.get("episode_budget_limits")
        return isinstance(value, Mapping) and bool(value), (
            dict(value) if isinstance(value, Mapping) else value
        )
    raise ValueError(f"unsupported pair field: {field}")


def _episode_pair_ref(episode: Mapping[str, Any]) -> dict[str, Any]:
    return {
        "episode_id": episode.get("episode_id"),
        "system": episode.get("system"),
    }


def _pair_task_key(episode: Mapping[str, Any]) -> str:
    task_id = episode.get("task_id")
    return task_id if isinstance(task_id, str) else ""


def _pair_values_equal(left: Any, right: Any) -> bool:
    return json.dumps(
        left,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    ) == json.dumps(
        right,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )


def _pair_gate(
    selected: Sequence[Mapping[str, Any]],
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    shared_fields = (
        "task_id",
        "model",
        "scenario_id",
        "scenario_hash",
        "task_hash",
        "avd_snapshot_name",
        "apk_hashes",
        "episode_budget_limits",
        "common_release_hash",
        "source_tree_hash",
        "runtime_code_hash",
        "evaluator_code_hash",
        "world_adapter_code_hash",
        "catalog_hash",
        "android_build_fingerprint",
        "user_simulator_identity_hash",
    )
    ordered = sorted(
        selected,
        key=lambda item: (
            str(item.get("system", "")),
            str(item.get("episode_id", "")),
        ),
    )
    metadata: dict[str, Any] = {}
    reasons: list[dict[str, Any]] = []
    expected_system_counts = {"gui_polling": 1, "os_native": 1}
    system_counts = {
        system: sum(str(item.get("system", "")) == system for item in ordered)
        for system in sorted({str(item.get("system", "")) for item in ordered})
    }
    metadata["expected_system_counts"] = expected_system_counts
    metadata["system_counts"] = system_counts
    if system_counts != expected_system_counts:
        reasons.append({
            "code": "invalid_pair_cardinality",
            "expected_system_counts": expected_system_counts,
            "actual_system_counts": system_counts,
            "episodes": [_episode_pair_ref(episode) for episode in ordered],
        })
    for episode in ordered:
        environment_valid = episode.get("environment_valid") is True
        scoring_valid = episode.get("scoring_valid") is True
        if environment_valid and scoring_valid:
            continue
        reasons.append({
            "code": "invalid_pair_arm",
            "episode": _episode_pair_ref(episode),
            "environment_valid": environment_valid,
            "scoring_valid": scoring_valid,
            "failure_category": episode.get("failure_category"),
        })
    for field in shared_fields:
        values = [_pair_field_value(episode, field) for episode in ordered]
        missing = [
            _episode_pair_ref(episode)
            for episode, (present, _) in zip(ordered, values)
            if not present
        ]
        if missing:
            reasons.append({
                "code": "missing_pair_field",
                "field": field,
                "episodes": missing,
            })
            continue
        first = values[0][1]
        if any(not _pair_values_equal(value, first) for _, value in values[1:]):
            reasons.append({
                "code": "pair_field_mismatch",
                "field": field,
                "episodes": [
                    _episode_pair_ref(episode) | {"value": value}
                    for episode, (_, value) in zip(ordered, values)
                ],
            })
            continue
        metadata[field] = first

    treatments: dict[str, list[dict[str, Any]]] = {}
    treatment_audit_fields = (
        "prompt_hash",
        "tool_manifest_hash",
        "runtime_config_hash",
    )
    missing_treatment_fields: dict[str, list[dict[str, Any]]] = {
        field: [] for field in treatment_audit_fields
    }
    for episode in ordered:
        reproducibility = episode.get("reproducibility")
        if not isinstance(reproducibility, Mapping):
            reproducibility = {}
        system = str(episode.get("system", ""))
        treatment = {
            "episode_id": episode.get("episode_id"),
            "prompt_hash": reproducibility.get("prompt_hash"),
            "tool_manifest_hash": reproducibility.get("tool_manifest_hash"),
            "runtime_config_hash": reproducibility.get("runtime_config_hash"),
        }
        treatments.setdefault(system, []).append(treatment)
        for field in missing_treatment_fields:
            value = treatment[field]
            if not isinstance(value, str) or not value:
                missing_treatment_fields[field].append(_episode_pair_ref(episode))
    metadata["treatments"] = treatments
    metadata["treatment_audit"] = {
        "complete": not any(missing_treatment_fields.values()),
        "missing_fields": {
            field: missing
            for field, missing in missing_treatment_fields.items()
            if missing
        },
    }
    return metadata, reasons


def evaluate_pair_gate(
    episodes: Sequence[Mapping[str, Any]],
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    """Apply the formal two-treatment identity and validity gate."""

    return _pair_gate(episodes)


def aggregate_experiments(artifact_dirs: Iterable[str | Path]) -> dict[str, Any]:
    episodes = [aggregate_episode(path) for path in artifact_dirs]
    counter_names = (
        "model_calls",
        "input_tokens",
        "output_tokens",
        "total_tokens",
        "tool_calls",
        "automatic_observations",
        "gui_actions",
        "polls",
        "activations",
    )
    timing_names = (
        "agent_process_lifetime_seconds",
        "episode_end_to_end_seconds",
    )

    def summarize_by_label(
        selected_episodes: Sequence[Mapping[str, Any]],
        field: str,
    ) -> dict[str, dict[str, Any]]:
        summaries: dict[str, dict[str, Any]] = {}
        for label in sorted({str(item[field]) for item in selected_episodes}):
            selected = [
                item for item in selected_episodes
                if str(item[field]) == label
            ]
            environment_valid = [
                item for item in selected if item["environment_valid"]
            ]
            valid = [item for item in selected if item["scoring_valid"]]
            summaries[label] = {
                "episodes": len(selected),
                "environment_valid_episodes": len(environment_valid),
                "scoring_valid_episodes": len(valid),
                "successes": sum(item["task_success"] for item in valid),
                "success_rate": (
                    sum(item["task_success"] for item in valid) / len(valid)
                    if valid
                    else None
                ),
                "mean_cost": {
                    name: (
                        round(
                            mean(
                                float(item["cost"].get(name, 0))
                                for item in valid
                            ),
                            3,
                        )
                        if valid
                        else None
                    )
                    for name in counter_names
                },
                "mean_timing": {
                    name: (
                        round(
                            mean(
                                float(item["timing"].get(name, 0))
                                for item in valid
                            ),
                            3,
                        )
                        if valid
                        else None
                    )
                    for name in timing_names
                },
            }
        return summaries

    slice_axes = (
        "dominant_challenge",
        "difficulty",
        "domain",
        "lifecycle_form",
    )

    def summarize_group(
        selected_episodes: Sequence[Mapping[str, Any]],
    ) -> dict[str, Any]:
        slices: dict[str, dict[str, Any]] = {}
        for axis in slice_axes:
            labels = sorted({
                str(item.get("task_annotations", {}).get(axis, "unannotated"))
                for item in selected_episodes
            })
            slices[axis] = {
                label: {
                    "episode_count": len(selected),
                    "systems": summarize_by_label(selected, "system"),
                }
                for label in labels
                if (
                    selected := [
                        item
                        for item in selected_episodes
                        if str(
                            item.get("task_annotations", {}).get(
                                axis,
                                "unannotated",
                            )
                        ) == label
                    ]
                )
            }

        paired_tasks: dict[str, Any] = {}
        rejected_pairs: dict[str, Any] = {}
        for task_id in sorted({_pair_task_key(item) for item in selected_episodes}):
            selected = [
                item
                for item in selected_episodes
                if _pair_task_key(item) == task_id
            ]
            systems_present = {str(item["system"]) for item in selected}
            pair_metadata, rejection_reasons = _pair_gate(selected)
            pair_key = task_id or "<missing-task-id>"
            if rejection_reasons:
                rejected_pairs[pair_key] = {
                    "episode_count": len(selected),
                    "systems": sorted(systems_present),
                    "reasons": rejection_reasons,
                    "pair_metadata": pair_metadata,
                }
                continue
            paired_tasks[task_id] = {
                "episode_count": len(selected),
                "systems": summarize_by_label(selected, "system"),
                "pair_metadata": pair_metadata,
            }
        return {
            "episode_count": len(selected_episodes),
            "systems": summarize_by_label(selected_episodes, "system"),
            "slices": slices,
            "paired_tasks": paired_tasks,
            "rejected_pairs": rejected_pairs,
        }

    analysis_groups = {
        role: summarize_group([
            item for item in episodes if item.get("analysis_role") == role
        ])
        for role in ANALYSIS_ROLES
    }
    semantic_primary = analysis_groups["semantic_primary"]
    headline = {
        "analysis_role": "semantic_primary",
        **semantic_primary,
    }
    return {
        "protocol": AGGREGATE_PROTOCOL,
        "episode_count": len(episodes),
        "headline": headline,
        "analysis_groups": analysis_groups,
        # Backward-compatible aliases now have paper-safe semantics: these
        # fields summarize semantic-primary episodes only.  Other roles remain
        # available under ``analysis_groups`` and are never pooled into the
        # headline success rate.
        "systems": semantic_primary["systems"],
        "slices": semantic_primary["slices"],
        "paired_tasks": semantic_primary["paired_tasks"],
        "rejected_pairs": semantic_primary["rejected_pairs"],
        "episodes": episodes,
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Aggregate OSNativeWorld episode metrics")
    parser.add_argument("artifact_dirs", nargs="+")
    parser.add_argument("--output")
    args = parser.parse_args(argv)
    payload = aggregate_experiments(args.artifact_dirs)
    if args.output:
        write_json_atomic(args.output, payload)
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
