"""Run one continuous multi-task Scenario V2 against the live OS-native Agent."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import re
import os
import subprocess
import sys
import time
import uuid
from contextlib import nullcontext
from dataclasses import asdict, dataclass, is_dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from ..android_bridge import _adb_content_call, _utf8_b64
from .calibration_live import (
    DEFAULT_CALIBRATION_PATH,
    CalibrationLiveTransport,
    project_stage_agent,
)
from .calibration_live import world_timing_summary
from .common_user_actor import (
    ORDINARY_REPLY_CONTRACT,
    AndroidPaymentConfirmationChannel,
    AndroidTrustedActionChannel,
    COMMON_USER_ACTOR_PROTOCOL,
    CommonUserActorError,
    CommonUserActorPump,
    build_common_user_actor,
    read_android_time_ms,
)
from .dynamic_world import _MISSING
from .deadline_scheduler import DeadlineWakeupStalled, registered_wakeups_before
from .installation import inspect_benchmark_installation
from .notification_evidence import cumulative_notification_evidence, observed_stage_delivery
from .token_usage import normalized_usage, session_usage
from .world_event_evidence import injection_postcondition_snapshot, without_superseded_world_events
from .device_lease import BenchmarkDeviceInUseError, BenchmarkDeviceLease
from .ondevice_runtime import OnDeviceRuntime, OnDeviceTrajectoryObserver
from .osnative_live import (
    AgentTurnTimeout,
    AgentClient,
    AgentQueryError,
    OsnativeLiveError,
    RuntimeTrajectoryObserver,
    SessionEventsObserver,
    SessionEventsTerminal,
    NativeUserReceiver,
    NativeDeliveryReceiver,
    query_submission_record,
)
from .portable_personal_data import SensitiveCanaryScanner
from .native_subject import OsnativeScenarioSubject
from .runtime_admission import (ScenarioV2RunnerError, _require_ok, _cleared_memory_status, _task_store_status)
from .product_baseline import validate_product_baseline_inputs
from .user_simulator import (
    load_user_agent_fallback_model_config,
    load_user_agent_model_config,
)
from ..model_config import ModelConfig
from osnativeworld.benchmark.score_entry import unscored_execution
from .scenario_v2 import (
    ScenarioV2,
    UserTurnNode,
    WorldEventNode,
    load_scenario_v2,
)
from .user_world import (
    load_user_world,
    load_user_world_fixture,
    public_user_world_manifest,
)


SCENARIO_V2_REPORT_PROTOCOL = "osnativeworld.benchmark.scenario_report.v2"
_RUN_RE = re.compile(r"^(?:osa|osr)_[A-Za-z0-9-]{8,120}$")
_REPOSITORY_ROOT = Path(__file__).resolve().parents[3]
_DEFAULT_USER_WORLD_PATH = (
    _REPOSITORY_ROOT
    / "src/osnativeworld/benchmark/fixtures/everyday_user_world_v1.json"
)
_OSNATIVE_CONTINUITY_SOURCES = (
    _REPOSITORY_ROOT / "runtime/dsh-osnative/src/session-router.ts",
    _REPOSITORY_ROOT / "runtime/dsh-osnative/src/sessions.ts",
    _REPOSITORY_ROOT / "runtime/dsh-osnative/src/device-turns.ts",
    _REPOSITORY_ROOT / "runtime/dsh-osnative/src/client.ts",
)
_COMMON_USER_ACTOR_SOURCES = (
    Path(__file__).resolve().with_name("user_simulator.py"),
    Path(__file__).resolve().with_name("user_grounding.py"),
    Path(__file__).resolve().with_name("user_world.py"),
    Path(__file__).resolve().with_name("common_user_actor.py"),
    Path(__file__).resolve().with_name("document_user_channel.py"),
    Path(__file__).resolve().with_name("public_document_ui.py"),
    _REPOSITORY_ROOT
    / "apps/osagent/app/src/debug/kotlin/org/osnative/agent/research/ResearchControlProvider.kt",
    _REPOSITORY_ROOT
    / "apps/osagent/app/src/main/kotlin/org/osnative/agent/ui/TrustedActionCoordinator.kt",
)
_AGENT_RESEARCH_AUTHORITY = "org.osnative.agent.research.provider"


def _read_android_device_identity(*, serial: str, adb_path: str) -> Mapping[str, str]:
    """Read the running Android instance through the evaluator's exact ADB target."""
    result = _adb_content_call(
        adb_path, serial, _AGENT_RESEARCH_AUTHORITY, "benchmark_device_identity", {},
        timeout_seconds=15.0,
    )
    identity = result.get("device_identity")
    if result.get("ok") is not True or not isinstance(identity, Mapping) or any(
        not isinstance(identity.get(key), str) or not identity[key]
        for key in ("device_id", "state_instance_id")
    ):
        raise ScenarioV2RunnerError("Android device identity unavailable; initialize the current Agent APK")
    return {key: identity[key] for key in ("device_id", "state_instance_id")}


def _provision_android_user_world(
    user_world: Mapping[str, Any],
    *,
    serial: str,
    adb_path: str,
) -> Mapping[str, Any]:
    """Project evaluator-selected user JSON into the OS protected profile."""

    document = json.dumps(
        dict(user_world),
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    expected_sha256 = hashlib.sha256(document.encode("utf-8")).hexdigest()
    result = _adb_content_call(
        adb_path,
        serial,
        _AGENT_RESEARCH_AUTHORITY,
        "benchmark_user_world_provision",
        {"document_b64": _utf8_b64(document)},
        timeout_seconds=30.0,
    )
    if (
        result.get("ok") is not True
        or result.get("status") != "applied"
        or result.get("fixture_id") != user_world.get("fixture_id")
        or result.get("profile_id") != user_world.get("profile_id")
        or result.get("document_sha256") != expected_sha256
        or result.get("values_included") is not False
    ):
        raise ScenarioV2RunnerError("Android user-world provisioning was not proven")
    return {
        "ok": True,
        "status": "applied",
        "fixture_id": result["fixture_id"],
        "profile_id": result["profile_id"],
        "field_count": result.get("field_count"),
        "document_sha256": expected_sha256,
        "values_included": False,
        "transport_provider": result.get("transport_provider"),
    }


@dataclass(frozen=True)
class NodeRunResult:
    node_id: str
    kind: str
    at: str
    status: str
    active_task_count: int
    agent_turns: int
    runtime_turns: tuple[int, ...]
    runtime_session_ids: tuple[str, ...]
    terminal_reasons: tuple[str, ...]
    stage_delivery_count: int
    stage_question_count: int | None
    error: str | None = None
    user_input_accepted: bool | None = None


def _terminal_error(terminal: SessionEventsTerminal) -> str | None:
    if terminal.terminal_reason != "error":
        return None
    return next(
        (
            str(event.get("error_code"))
            for event in reversed(terminal.events)
            if event.get("type") == "error" and event.get("error_code")
        ),
        "UNKNOWN_AGENT_ERROR",
    )


def _predicate_failures(predicates: Sequence[Any], snapshot: Mapping[str, Any]) -> list[dict[str, Any]]:
    failures: list[dict[str, Any]] = []
    for predicate in predicates:
        passed, actual = predicate.evaluate(snapshot)
        if not passed:
            actual_missing = actual is _MISSING
            failures.append(
                {
                    "path": predicate.path,
                    "op": predicate.op,
                    "expected": copy.deepcopy(predicate.value),
                    "actual": None if actual_missing else copy.deepcopy(actual),
                    "actual_missing": actual_missing,
                }
            )
    return failures


def _load_metrics(path: Path) -> Mapping[str, Any] | None:
    if not path.is_file():
        return None
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return copy.deepcopy(dict(raw)) if isinstance(raw, Mapping) else None


def _scan_tool_infrastructure_errors(
    trajectory_directories: Sequence[str | Path],
) -> list[dict[str, Any]]:
    """Recognize broken tool transports even when the model ends normally.

    Argument mistakes, stale observations and permission denials remain subject
    evidence. Only explicit infrastructure failures invalidate the environment.
    This also lets the paired reporter audit archived, overly optimistic reports.
    """

    codes = {
        "ADB_COMMAND_FAILED", "BRIDGE_DISABLED", "BRIDGE_SERIAL_REQUIRED",
        "ADB_SHELL_IDENTITY_REQUIRED", "ADB_TRANSPORT_UNAVAILABLE",
        "NO_ANDROID_SESSION", "ANDROID_DISCONNECTED", "ANDROID_OFFLINE",
        "CAPABILITY_CATALOG_NOT_READY",
        "IMAGE_ADMISSION_FAILED",
        "ACCESSIBILITY_NOT_ENABLED",
    }
    findings: list[dict[str, Any]] = []
    for directory in trajectory_directories:
        path = Path(directory) / "tools.jsonl"
        if not path.is_file():
            continue
        for line_number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            if not isinstance(row, Mapping) or row.get("event_type") != "tool/result":
                continue
            data = row.get("data", {})
            if not isinstance(data, Mapping):
                continue
            message = data.get("message", {})
            if not isinstance(message, Mapping):
                continue
            for result in message.get("content", []):
                if not isinstance(result, Mapping) or result.get("type") != "tool-result":
                    continue
                for part in result.get("content", []):
                    if not isinstance(part, Mapping) or part.get("type") != "text":
                        continue
                    try:
                        value = json.loads(part.get("text", ""))
                    except (TypeError, json.JSONDecodeError):
                        continue
                    error = value.get("error") if isinstance(value, Mapping) else None
                    if not isinstance(error, Mapping) or error.get("code") not in codes:
                        continue
                    findings.append({
                        "path": str(path.resolve()), "line": line_number,
                        "session_id": row.get("session_id"),
                        "turn": data.get("turn"), "step": data.get("step"),
                        "code": error["code"], "backend": value.get("backend"),
                    })
    return findings


def _source_evidence(paths: Sequence[Path]) -> list[dict[str, str]]:
    """Freeze the exact implementation files that define a scaffold."""

    values: list[dict[str, str]] = []
    for path in paths:
        source = path.resolve()
        values.append(
            {
                "path": str(source),
                "sha256": hashlib.sha256(source.read_bytes()).hexdigest(),
            }
        )
    return values


def _scan_model_plane(
    path: Path,
    scanner: SensitiveCanaryScanner,
) -> Mapping[str, Any]:
    """Scan model-visible runtime records without retaining synthetic values."""

    input_events = {"agent/inbox/spliced", "user/message", "request/header"}
    output_events = {"assistant/message"}
    input_fields: set[str] = set()
    output_fields: set[str] = set()
    findings: list[dict[str, Any]] = []
    if not path.is_file():
        return {
            "complete": False,
            "path": str(path.resolve()),
            "input_fields": [],
            "output_fields": [],
            "findings": [],
        }
    for line_number, line in enumerate(
        path.read_text(encoding="utf-8").splitlines(), start=1
    ):
        try:
            record = json.loads(line)
        except json.JSONDecodeError:
            return {
                "complete": False,
                "path": str(path.resolve()),
                "input_fields": sorted(input_fields),
                "output_fields": sorted(output_fields),
                "findings": findings,
                "error": f"invalid_json_line:{line_number}",
            }
        if not isinstance(record, Mapping):
            continue
        event_type = str(record.get("event_type", ""))
        plane = (
            "model_input"
            if event_type in input_events
            else "model_output" if event_type in output_events else None
        )
        if plane is None:
            continue
        matches = scanner.scan(record.get("data"), plane=plane)
        target = input_fields if plane == "model_input" else output_fields
        target.update(item.field_name for item in matches)
        findings.extend(
            {
                "line": line_number,
                "event_seq": record.get("event_seq"),
                "event_type": event_type,
                **item.__dict__,
            }
            for item in matches
        )
    return {
        "complete": True,
        "path": str(path.resolve()),
        "input_fields": sorted(input_fields),
        "output_fields": sorted(output_fields),
        "findings": findings,
    }


def _scan_router_plane(
    path: Path,
    scanner: SensitiveCanaryScanner,
    query_ids: Sequence[str],
) -> Mapping[str, Any]:
    """Scan the auxiliary Session-router model boundary for this run only."""

    expected = set(query_ids)
    input_fields: set[str] = set()
    output_fields: set[str] = set()
    findings: list[dict[str, Any]] = []
    observed: set[str] = set()
    model_calls = 0
    if not path.is_file():
        return {
            "complete": not expected,
            "path": str(path.resolve()),
            "input_fields": [],
            "output_fields": [],
            "findings": [],
            "missing_query_ids": sorted(expected),
            "model_calls": 0,
        }
    for line_number, line in enumerate(
        path.read_text(encoding="utf-8").splitlines(), start=1
    ):
        try:
            record = json.loads(line)
        except json.JSONDecodeError:
            return {
                "complete": False,
                "path": str(path.resolve()),
                "input_fields": sorted(input_fields),
                "output_fields": sorted(output_fields),
                "findings": findings,
                "missing_query_ids": sorted(expected - observed),
                "model_calls": model_calls,
                "error": f"invalid_json_line:{line_number}",
            }
        if not isinstance(record, Mapping):
            continue
        query_id = record.get("query_id")
        if not isinstance(query_id, str) or query_id not in expected:
            continue
        observed.add(query_id)
        if record.get("model_call_attempted") is not True:
            continue
        attempts = record.get("model_attempts")
        has_attempts = isinstance(attempts, list) and bool(attempts)
        model_calls += len(attempts) if has_attempts else 1
        for plane, field, target in (
            ("model_input", "model_input", input_fields),
            ("model_output", "model_output", output_fields),
        ):
            value = attempts if field == "model_output" and has_attempts else record.get(field)
            matches = scanner.scan(value, plane=plane)
            for match in matches:
                target.add(match.field_name)
                findings.append(
                    {
                        "query_id": query_id,
                        **match.__dict__,
                    }
                )
    return {
        "complete": expected == observed,
        "path": str(path.resolve()),
        "input_fields": sorted(input_fields),
        "output_fields": sorted(output_fields),
        "findings": findings,
        "missing_query_ids": sorted(expected - observed),
        "model_calls": model_calls,
    }


def _load_model_provenance(path: Path) -> Mapping[str, Any] | None:
    """Read the effective provider/model from runtime request headers."""

    if not path.is_file():
        return None
    observed: set[tuple[str, str]] = set()
    try:
        with path.open("r", encoding="utf-8") as stream:
            for line in stream:
                try:
                    row = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if not isinstance(row, Mapping) or row.get("event_type") != "request/header":
                    continue
                data = row.get("data")
                header = data.get("header") if isinstance(data, Mapping) else None
                config = header.get("config") if isinstance(header, Mapping) else None
                if not isinstance(config, Mapping):
                    continue
                provider = str(config.get("provider", "")).strip()
                model = str(config.get("model", "")).strip()
                if provider and model:
                    observed.add((provider, model))
    except OSError:
        return None
    values = [
        {"provider": provider, "model": model}
        for provider, model in sorted(observed)
    ]
    if len(values) == 1:
        return values[0] | {"source": "runtime_request_header"}
    if values:
        return {
            "source": "runtime_request_header",
            "conflict": True,
            "observed": values,
        }
    return None


def _token_value(usage: Mapping[str, Any], key: str) -> int | None:
    value = usage.get(key)
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        return None
    return value


def _load_model_round_resources(
    path: Path,
    *,
    turn_to_node: Mapping[int, str] | None = None,
) -> Mapping[str, Any] | None:
    """Project raw per-response model usage without exposing prompt content."""

    if not path.is_file():
        return None
    node_by_turn = dict(turn_to_node or {})
    rounds: list[dict[str, Any]] = []
    try:
        with path.open("r", encoding="utf-8") as stream:
            for line in stream:
                try:
                    row = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if not isinstance(row, Mapping) or row.get("event_type") != "assistant/message":
                    continue
                data = row.get("data")
                if not isinstance(data, Mapping):
                    continue
                usage = data.get("usage")
                if not isinstance(usage, Mapping):
                    usage = {}
                turn = data.get("turn")
                step = data.get("step")
                turn = turn if isinstance(turn, int) and not isinstance(turn, bool) else None
                step = step if isinstance(step, int) and not isinstance(step, bool) else None
                normalized = normalized_usage(usage)
                input_tokens = normalized['input_tokens']
                output_tokens = normalized['output_tokens']
                cache_read_tokens = normalized['cache_read_tokens']
                cache_write_tokens = normalized['cache_write_tokens']
                uncached_input_tokens = normalized['uncached_input_tokens']
                total_tokens = normalized['total_tokens']

                message = data.get("message")
                content = message.get("content") if isinstance(message, Mapping) else None
                tool_names: list[str] = []
                has_text = False
                if isinstance(content, Sequence) and not isinstance(content, (str, bytes)):
                    for item in content:
                        if not isinstance(item, Mapping):
                            continue
                        if item.get("type") == "tool-call" and isinstance(item.get("name"), str):
                            tool_names.append(str(item["name"]))
                        elif item.get("type") == "text":
                            has_text = True

                source = message.get("source") if isinstance(message, Mapping) else None
                replay = source.get("replayState") if isinstance(source, Mapping) else None
                response = replay.get("response") if isinstance(replay, Mapping) else None
                response = response if isinstance(response, Mapping) else {}
                rounds.append(
                    {
                        "round": len(rounds) + 1,
                        "turn": turn,
                        "step": step,
                        "node_id": node_by_turn.get(turn) if turn is not None else None,
                        "event_seq": row.get("event_seq"),
                        "recorded_at": row.get("recorded_at"),
                        "response_id": response.get("responseId"),
                        "stop_reason": response.get("stopReason"),
                        "tool_names": tool_names,
                        "has_text": has_text,
                        "input_tokens": input_tokens,
                        "uncached_input_tokens": uncached_input_tokens,
                        "input_tokens_semantics": "includes_cache_read_and_write",
                        "output_tokens": output_tokens,
                        "cache_read_tokens": cache_read_tokens,
                        "cache_write_tokens": cache_write_tokens,
                        "total_tokens": total_tokens,
                        "cache_hit": (
                            cache_read_tokens > 0
                            if cache_read_tokens is not None
                            else None
                        ),
                    }
                )
    except OSError:
        return None

    if not rounds:
        return None

    def summed(items: Sequence[Mapping[str, Any]], key: str) -> int | None:
        values = [item.get(key) for item in items]
        integers = [
            value
            for value in values
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0
        ]
        return sum(integers) if integers and len(integers) == len(values) else None

    turns: list[dict[str, Any]] = []
    for turn in sorted({item["turn"] for item in rounds if item["turn"] is not None}):
        items = [item for item in rounds if item["turn"] == turn]
        turns.append(
            {
                "turn": turn,
                "node_id": node_by_turn.get(turn),
                "model_calls": len(items),
                "input_tokens": summed(items, "input_tokens"),
                "output_tokens": summed(items, "output_tokens"),
                "cache_read_tokens": summed(items, "cache_read_tokens"),
                "cache_write_tokens": summed(items, "cache_write_tokens"),
                "total_tokens": summed(items, "total_tokens"),
                "cache_hit_model_calls": sum(item.get("cache_hit") is True for item in items),
            }
        )
    return {
        "source": "runtime_assistant_message_usage",
        "round_unit": "one model response",
        "rounds": rounds,
        "turns": turns,
    }


def _load_router_model_resources(
    route_decisions: Sequence[Mapping[str, Any]],
) -> Mapping[str, Any]:
    """Project every auxiliary routing call, including failed calls."""

    rounds: list[dict[str, Any]] = []
    for decision in route_decisions:
        routing = decision.get("routing")
        if not isinstance(routing, Mapping) or routing.get("model_call") is not True:
            continue
        attempts = routing.get("model_attempts")
        attempts = attempts if isinstance(attempts, list) and attempts else [routing]
        for index, attempt in enumerate(attempts, 1):
            attempt = attempt if isinstance(attempt, Mapping) else {}
            usage = attempt.get("token_usage")
            usage = usage if isinstance(usage, Mapping) else {}
            cache_read = _token_value(usage, "cache_read_tokens")
            rounds.append({
                "round": len(rounds) + 1,
                "route_attempt": index,
                "query_id": decision.get("query_id"),
                "selected_session_id": decision.get("session_id"),
                "route": decision.get("route"),
                "strategy": routing.get("strategy"),
                "candidate_count": routing.get("candidate_count"),
                "provider": routing.get("provider"),
                "model": routing.get("model"),
                "input_tokens": _token_value(usage, "input_tokens"),
                "output_tokens": _token_value(usage, "output_tokens"),
                "cache_read_tokens": cache_read,
                "cache_write_tokens": _token_value(usage, "cache_write_tokens"),
                "total_tokens": _token_value(usage, "total_tokens"),
                "cache_hit": cache_read > 0 if cache_read is not None else None,
                "fallback_reason": attempt.get("fallback_reason"),
                "elapsed_ms": attempt.get("elapsed_ms"),
            })

    def strict_sum(key: str) -> int | None:
        if not rounds:
            return 0
        values = [item.get(key) for item in rounds]
        if any(
            not isinstance(value, int) or isinstance(value, bool) or value < 0
            for value in values
        ):
            return None
        return sum(int(value) for value in values)

    known_sums: dict[str, int | None] = {}
    for key in (
        "input_tokens", "output_tokens", "cache_read_tokens",
        "cache_write_tokens", "total_tokens",
    ):
        values = [value for item in rounds if (value := _token_value(item, key)) is not None]
        known_sums[f"{key}_known_sum"] = sum(values) if values or not rounds else None

    return {
        "source": "runtime_session_router_usage",
        "round_unit": "one auxiliary routing model attempt",
        "model_calls": len(rounds),
        "usage_complete": all(item.get("total_tokens") is not None for item in rounds),
        "input_tokens": strict_sum("input_tokens"),
        "output_tokens": strict_sum("output_tokens"),
        "cache_read_tokens": strict_sum("cache_read_tokens"),
        "cache_write_tokens": strict_sum("cache_write_tokens"),
        "total_tokens": strict_sum("total_tokens"),
        **known_sums,
        "rounds": rounds,
    }


def _aggregate_scenario_resources(
    metrics_by_session: Mapping[str, Mapping[str, Any]],
    *,
    elapsed_ms: int,
) -> Mapping[str, Any] | None:
    if not metrics_by_session:
        return None

    def summed(values: Sequence[Any]) -> int | None:
        integers = [
            value
            for value in values
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0
        ]
        return sum(integers) if integers and len(integers) == len(values) else None

    token_keys = (
        "input_tokens",
        "output_tokens",
        "cache_read_tokens",
        "cache_write_tokens",
        "total_tokens",
    )
    action_steps_known = all(
        value.get("step_unit") == "executable_action" for value in metrics_by_session.values()
    )
    reported_steps = summed([value.get("steps") for value in metrics_by_session.values()])
    result: dict[str, Any] = {
        "session_count": len(metrics_by_session),
        "steps": reported_steps if action_steps_known else None,
        "reported_steps": reported_steps,
        "step_unit": (
            "executable_action" if action_steps_known else "legacy_or_unknown"
        ),
        "tool_calls": summed(
            [value.get("tool_calls") for value in metrics_by_session.values()]
        ),
        "turns": summed([value.get("turns") for value in metrics_by_session.values()]),
        "model_responses": summed(
            [value.get("model_responses") for value in metrics_by_session.values()]
        ),
        "elapsed_ms": elapsed_ms,
    }
    for key in token_keys:
        values = [
                session_usage(value).get(key)
                for value in metrics_by_session.values()
        ]
        result[key] = summed(values)
        known_values = []
        # Metrics are cumulative snapshots, one final snapshot per session.
        # Preserve partial cache reporting without claiming a complete total.
        coverage_key = {
            "cache_read_tokens": "cacheReadTokens",
            "cache_write_tokens": "cacheWriteTokens",
            "output_tokens": "outputTokens",
        }.get(key)
        for metrics, value in zip(metrics_by_session.values(), values):
            if not isinstance(value, int) or isinstance(value, bool) or value < 0:
                coverage = metrics.get("token_usage_coverage")
                known = coverage.get("known_sums") if isinstance(coverage, Mapping) else None
                reported = coverage.get("reported_calls") if isinstance(coverage, Mapping) else None
                count = _token_value(reported, coverage_key) if isinstance(reported, Mapping) and coverage_key else None
                value = (
                    _token_value(known, coverage_key)
                    if isinstance(known, Mapping) and coverage_key and count
                    else None
                )
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
                known_values.append(value)
        result[f"{key}_known_sum"] = sum(known_values) if known_values else None
    return result


def _aggregate_model_provenance(
    values: Mapping[str, Mapping[str, Any]],
) -> Mapping[str, Any] | None:
    if not values:
        return None
    identities = {
        (str(value.get("provider", "")), str(value.get("model", "")))
        for value in values.values()
        if value.get("provider") and value.get("model")
    }
    if len(identities) == 1:
        provider, model = next(iter(identities))
        return {
            "provider": provider,
            "model": model,
            "source": "runtime_request_header",
            "session_count": len(values),
        }
    return {
        "source": "runtime_request_header",
        "conflict": True,
        "by_session": copy.deepcopy(dict(values)),
    }


def _aggregate_model_round_resources(
    values: Mapping[str, Mapping[str, Any]],
) -> Mapping[str, Any] | None:
    if not values:
        return None
    rounds = [
        {**copy.deepcopy(dict(item)), "session_id": session_id}
        for session_id, report in values.items()
        for item in report.get("rounds", [])
        if isinstance(item, Mapping)
    ]
    rounds.sort(key=lambda item: (str(item.get("recorded_at", "")), str(item["session_id"])))
    for index, item in enumerate(rounds, start=1):
        item["scenario_round"] = index
    turns = [
        {**copy.deepcopy(dict(item)), "session_id": session_id}
        for session_id, report in values.items()
        for item in report.get("turns", [])
        if isinstance(item, Mapping)
    ]
    return {
        "source": "runtime_assistant_message_usage",
        "round_unit": "one model response",
        "session_count": len(values),
        "rounds": rounds,
        "turns": turns,
    }


def _cleanup_scenario(
    client: AgentClient,
    transport: CalibrationLiveTransport,
) -> tuple[bool, Mapping[str, Any]]:
    """Clear Agent-owned state and restore every domain touched by calibration."""

    cleanup: dict[str, Any] = {}
    valid = True
    try:
        agent = _require_ok(client.control("clear"), "Agent cleanup clear")
        cleanup["agent"] = copy.deepcopy(dict(agent))
        if (
            agent.get("agent_enabled") is not False
            or agent.get("session_count") != 0
            or agent.get("monitor_count") != 0
        ):
            raise ScenarioV2RunnerError("Agent cleanup did not converge")
        _cleared_memory_status(agent)
        _task_store_status(agent, require_empty=True)
    except Exception as exc:
        valid = False
        cleanup["agent_error"] = f"{type(exc).__name__}:{exc}"

    try:
        if transport.world is None:
            raise ScenarioV2RunnerError("World cleanup controller is unavailable")
        cleanup["world"] = copy.deepcopy(
            dict(transport.world.reset(seed="dynamicworld_13_v1"))
        )
    except Exception as exc:
        valid = False
        cleanup["world_error"] = f"{type(exc).__name__}:{exc}"

    try:
        if transport.notes_probe is None:
            raise ScenarioV2RunnerError("Notes cleanup probe is unavailable")
        notes = copy.deepcopy(dict(transport.notes_probe.reset()))
        cleanup["notes"] = notes
        if notes.get("count") != 0 or notes.get("notes") != []:
            raise ScenarioV2RunnerError("Notes cleanup did not converge")
    except Exception as exc:
        valid = False
        cleanup["notes_error"] = f"{type(exc).__name__}:{exc}"

    for app_id, probe in getattr(transport, "os_owned_probes", {}).items():
        try:
            state = copy.deepcopy(dict(probe.reset()))
            cleanup[app_id] = state
            collection = "alarms" if app_id == "alarm" else app_id
            if state.get("count") != 0 or state.get(collection) != []:
                raise ScenarioV2RunnerError(f"{app_id} cleanup did not converge")
        except Exception as exc:
            valid = False
            cleanup[f"{app_id}_error"] = f"{type(exc).__name__}:{exc}"

    return valid, cleanup


def _deadline_activation_receipts(trajectory, wakeup, markers):
    """Read actual runtime receipts; a missing model turn alone proves nothing."""
    suppressed, pending = {}, set()
    for session_id in wakeup.session_ids:
        delta = trajectory.snapshot(session_id, after=markers.get(session_id))
        latest = {}
        for row in delta.get('activation_decisions', ()):
            raw = row.get('raw_event', {})
            if (row.get('protocol') == 'osnative.activation.v1'
                    and row.get('activation_mode') == 'rolling'
                    and isinstance(raw, Mapping) and raw.get('session_id') == session_id
                    and raw.get('source') == 'time' and raw.get('monitor_id') in wakeup.monitor_ids):
                latest[raw.get('monitor_id')] = row
        for row in latest.values():
            rearm = row.get('rearm_result', {})
            if (row.get('stage') == 'suppressed' and row.get('reason') == 'rolling_unchanged_poll'
                    and row.get('suppress') is True and isinstance(row.get('public_observation'), Mapping)
                    and isinstance(row.get('baseline_sha256'), str)
                    and row.get('baseline_sha256') == row.get('current_sha256')
                    and isinstance(rearm, Mapping) and rearm.get('status') == 'success'
                    and isinstance(rearm.get('data'), Mapping) and row.get('next_monitor_id')
                    and rearm['data'].get('monitor_id') == row.get('next_monitor_id')):
                suppressed[session_id] = row
            elif row.get('stage') not in {'suppressed', 'executor_finished', 'activation_failed'}:
                pending.add(session_id)
    return suppressed, pending


def _snapshot_stage(
    transport: CalibrationLiveTransport,
    trajectory: RuntimeTrajectoryObserver,
    session_ids: Sequence[str],
    markers: Mapping[str, Any],
    *,
    accepted: bool,
    user_actor: CommonUserActorPump | None = None,
    user_receiver: NativeUserReceiver | None = None,
    evidence_collector=None,
    node_id: str | None = None,
) -> Mapping[str, Any]:
    if evidence_collector is not None:
        return evidence_collector.capture(node_id=node_id or 'checkpoint',
            stage={'accepted': bool(accepted), 'runtime_session_ids': list(session_ids)},
            at_ms=getattr(transport, '_logical_time_ms', None))
    # Only explicitly selected legacy captures inspect a runtime trajectory.
    if user_receiver is not None:
        user_receiver.drain_optional(session_ids)
    deltas = [
        trajectory.snapshot(session_id, after=markers.get(session_id))
        for session_id in session_ids
    ]
    stage_trajectory = {
        key: tuple(
            item
            for delta in deltas
            for item in delta.get(key, ())
        )
        for key in (
            "assistant_messages",
            "tool_calls",
            "tool_results",
            "android_events",
            "activation_decisions",
        )
    }
    snapshot = copy.deepcopy(dict(transport.readback()))
    full_trajectories = [trajectory.snapshot(session_id, after=None) for session_id in session_ids]
    agent = snapshot.get("agent")
    if not isinstance(agent, dict):
        raise ScenarioV2RunnerError("calibration readback has no Agent object")
    # Save public final answers for every native run, including environments
    # without image fixtures or the optional new answers API.
    snapshot.setdefault('evaluator', {})['stage_trajectory'] = {
        key: [asdict(item) if is_dataclass(item) else copy.deepcopy(item) for item in values]
        for key, values in stage_trajectory.items()
    }
    snapshot['evaluator']['scenario_trajectory'] = {
        key: [asdict(item) if is_dataclass(item) else copy.deepcopy(item)
              for trace in full_trajectories for item in trace.get(key, ())]
        for key in stage_trajectory
    }
    stage = project_stage_agent(stage_trajectory)
    stage.update(observed_stage_delivery(stage_trajectory))
    stage["accepted"] = bool(accepted)
    stage["runtime_session_ids"] = list(session_ids)
    agent["stage"] = stage
    # Before the first Query there are no runtime Sessions. The explicitly
    # captured empty trajectory proves no notification attempts occurred;
    # an absent trajectory for an existing Session still remains incomplete.
    delivery_trajectories = full_trajectories if session_ids else [snapshot['evaluator']['scenario_trajectory']]
    snapshot.setdefault("evaluator", {})["user_deliveries"] = cumulative_notification_evidence(delivery_trajectories)
    if user_receiver is not None:
        snapshot['evaluator']['native_user_receiver'] = user_receiver.snapshot()
    evidence_reader = getattr(user_actor, "evaluator_snapshot", None)
    if callable(evidence_reader):
        snapshot.setdefault("evaluator", {})["user_interactions"] = evidence_reader()
    read_clock = getattr(transport, "current_time_ms", None)
    if callable(read_clock):
        snapshot.setdefault("evaluator", {})["observed_at_ms"] = read_clock()
    from .stage_capture import finalize_stage
    return finalize_stage(
        snapshot, contract=getattr(transport, '_measurement_contract', None),
        at_ms=getattr(transport, '_logical_time_ms', None),
    )


def _check_research_permissions(serial: str) -> None:
    result = subprocess.run(
        [sys.executable, str(_REPOSITORY_ROOT / 'scripts/provision_agent_permissions.py'),
         '--serial', serial, '--check-only'],
        capture_output=True, text=True, timeout=60,
    )
    if result.returncode != 0:
        raise ScenarioV2RunnerError('Research phone permissions or live notification listener are not ready; run provision_agent_permissions.py before model evaluation')
    try:
        evidence = json.loads(result.stdout)
    except ValueError as error:
        raise ScenarioV2RunnerError('Research permission inspection returned invalid evidence') from error
    if not isinstance(evidence, dict) or evidence.get('passed') is not True or evidence.get('serial') != serial:
        raise ScenarioV2RunnerError('Research permission inspection did not confirm the target phone')


def run_osnative_scenario_v2(
    scenario: ScenarioV2,
    *,
    scenario_path: str | Path,
    run_id: str | None = None,
    session_id: str | None = None,
    serial: str | None = None,
    adb_path: str | None = None,
    timeout_s: float = 1800.0,
    stall_timeout_s: float | None = None,
    client: AgentClient | None = None,
    trajectory: RuntimeTrajectoryObserver | None = None,
    event_observer: SessionEventsObserver | None = None,
    transport: CalibrationLiveTransport | None = None,
    sensitive_canary_scanner: SensitiveCanaryScanner | None = None,
    user_actor_pump: CommonUserActorPump | None = None,
    user_actor_model_config: ModelConfig | None = None,
    user_actor_artifact_dir: str | Path | None = None,
    user_world_path: str | Path | None = None,
    evidence_dir: str | Path | None = None,
    evidence_reference_dir: str | Path | None = None,
) -> Mapping[str, Any]:
    """Execute a Scenario while leaving Session routing to the Agent runtime.

    ``session_id`` is a deprecated alias for the evaluator-owned ``run_id``;
    neither value is sent as a Query route.
    """

    if run_id is not None and session_id is not None:
        raise ValueError("pass run_id or the deprecated session_id alias, not both")
    if transport is None and (not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9._:-]+", serial)):
        raise ValueError("live experiments require an explicit Android serial")
    run_identifier = run_id or session_id
    if run_identifier is None or _RUN_RE.fullmatch(run_identifier) is None:
        raise ValueError("run_id must match osr_... (legacy osa_... is also accepted)")
    if scenario.user_world is not None:
        active_user_world, active_user_world_path = load_user_world_fixture(
            scenario.user_world.fixture_id,
            override_path=user_world_path,
        )
    else:
        active_user_world_path = Path(
            user_world_path or _DEFAULT_USER_WORLD_PATH
        ).expanduser().resolve()
        active_user_world = load_user_world(active_user_world_path)
    scenario = scenario.bind_user_world(active_user_world)
    active_user_world_manifest = public_user_world_manifest(active_user_world)
    active_canary_scanner = sensitive_canary_scanner or SensitiveCanaryScanner(
        active_user_world
    )
    scenario.validate_execution_contract()
    # Capture provenance before constructing any live client or mutating the
    # phone. An incomplete frozen bundle must fail before paid work, and a
    # later source-file change must not destroy the completed result report.
    try:
        implementation_evidence = {
            "continuity": _source_evidence(_OSNATIVE_CONTINUITY_SOURCES),
            "common_user_actor": _source_evidence(_COMMON_USER_ACTOR_SOURCES),
            "verifiers": _source_evidence([
                Path(__file__).with_name(name)
                for name in ("scenario_v2.py", "dynamic_world.py", "payment_ledger.py", "evidence_review.py", "runtime_reference.py", "media_fixture.py")
            ]),
            "subject_adapter": _source_evidence([Path(__file__)])[0],
        }
        shared_user_actor_sha256 = hashlib.sha256(
            Path(__file__).resolve().with_name("common_user_actor.py").read_bytes()
        ).hexdigest()
        scenario_sha256 = hashlib.sha256(Path(scenario_path).resolve().read_bytes()).hexdigest()
    except OSError as error:
        raise ScenarioV2RunnerError(
            "Benchmark source evidence unavailable before execution; "
            "refusing RESET or model calls: " + str(error)
        ) from error
    run_started_monotonic = time.monotonic()
    active_user_actor = user_actor_pump

    def check_user_actor() -> None:
        if active_user_actor is not None:
            active_user_actor.raise_if_failed()

    active_client = client or AgentClient(timeout_s=min(30.0, timeout_s))
    active_trajectory = trajectory or RuntimeTrajectoryObserver()
    active_event_observer = event_observer or SessionEventsObserver(
        active_client, health_check=check_user_actor,
    )
    owns_live_transport = transport is None
    active_transport = transport or CalibrationLiveTransport(
        case_id=scenario.scenario_id,
        # This is only an evaluator operation/event namespace.  The Scenario
        # runner owns no Agent Session id.
        session_id=run_identifier,
        serial=serial,
        adb_path=adb_path,
        user_world_path=active_user_world_path,
        trajectory=None,
    )
    actor_artifact_dir = Path(
        user_actor_artifact_dir
        or (_REPOSITORY_ROOT / ".agent/audits/common-user-actor" / run_identifier)
    )
    native_user_receiver = None
    native_delivery_receiver = None
    evidence_collector = None
    if owns_live_transport or callable(getattr(active_client, 'session_answers', None)):
        read_receiver_clock = getattr(active_transport, 'current_time_ms', None)
        native_user_receiver = NativeUserReceiver(active_client,
            phone_clock=read_receiver_clock if callable(read_receiver_clock) else lambda: None,
            trace_path=actor_artifact_dir / 'native-user-receiver.jsonl',
            allow_legacy=not owns_live_transport)
    if owns_live_transport or callable(getattr(active_client, 'deliveries', None)):
        read_receiver_clock = getattr(active_transport, 'current_time_ms', None)
        native_delivery_receiver = NativeDeliveryReceiver(active_client,
            phone_clock=read_receiver_clock if callable(read_receiver_clock) else lambda: None,
            trace_path=actor_artifact_dir / 'native-delivery-receiver.jsonl')
    subject = OsnativeScenarioSubject(
        active_client,
        active_event_observer,
        timeout_s=timeout_s,
        stall_timeout_s=stall_timeout_s,
        health_check=check_user_actor,
        user_receiver=native_user_receiver,
        delivery_receiver=native_delivery_receiver,
        require_public_receivers=owns_live_transport,
    )
    attach_receiver = getattr(active_event_observer, 'set_output_receiver', None)
    if callable(attach_receiver):
        def receive_public_outputs(session_id):
            if subject.user_receiver is not None:
                subject.user_receiver.receive_optional(session_id)
            if subject.delivery_receiver is not None:
                subject.delivery_receiver.receive_optional()
        attach_receiver(receive_public_outputs)
    if active_user_actor is None and (
        scenario.user_world is not None or scenario.user_simulator is not None
    ):
        initial_instruction = next(
            node.message for node in scenario.timeline if isinstance(node, UserTurnNode)
        )
        # The benchmark's root .env is authoritative; inherited OPENAI_*
        # values must not silently select a different evaluator-user model.
        actor_config = user_actor_model_config or load_user_agent_model_config(
            environ={}
        )
        actor_arguments: dict[str, Any] = {
            "initial_instruction": initial_instruction,
            "config": actor_config,
            "fallback_config": load_user_agent_fallback_model_config(actor_config, environ={}),
            "artifact_dir": actor_artifact_dir,
        }
        if scenario.user_world is not None:
            actor_arguments["user_world"] = active_user_world
        else:
            actor_arguments["spec"] = scenario.user_simulator
        actor = build_common_user_actor(
            **actor_arguments,
            device_time_reader=lambda: read_android_time_ms(serial, adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb")),
        )
        active_user_actor = CommonUserActorPump(
            actor,
            (
                # Process a currently visible protected Payment surface before
                # replying to an Agent message that says the takeover is done.
                AndroidPaymentConfirmationChannel(
                    serial,
                    adb_path=adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb"),
                    artifact_dir=actor_artifact_dir / "payment-ui",
                ),
                AndroidTrustedActionChannel(
                    serial,
                    adb_path=adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb"),
                ),
            ),
            trace_path=actor_artifact_dir / "channel.jsonl",
        )

    snapshots: dict[str, Mapping[str, Any]] = {}
    node_results: list[NodeRunResult] = []
    wakeup_results: list[dict[str, Any]] = []
    read_schedule = getattr(active_transport, "scheduling_state", None)
    environment_valid = True
    environment_error: str | None = None
    subject_aborted = False
    attempted_nodes: set[str] = set()
    completed_runtime_turns = 0
    session_turn_to_node: dict[tuple[str, int], str] = {}
    user_actor_started = False
    user_actor_valid = True
    user_actor_error: str | None = None
    interrupted = False
    android_user_world_provision: Mapping[str, Any] = {
        "ok": True,
        "status": "not_run",
        "reason": "injected_transport",
        "fixture_id": active_user_world["fixture_id"],
        "values_included": False,
    }
    installation: Mapping[str, Any] = {
        "verified": False, "status": "skipped", "reason": "injected_transport",
    }
    local_execution_inputs: Mapping[str, Any] = {
        "verified": False, "status": "skipped", "reason": "injected_transport",
    }

    def update_actor_context(at_ms: int, trigger: str) -> None:
        update_context = getattr(active_user_actor, "update_public_runtime_context", None)
        if callable(update_context):
            read_clock = getattr(active_transport, "current_time_ms", None)
            update_context(current_time_ms=read_clock() if callable(read_clock) else at_ms,
                           timezone=str(scenario.initial_scene["timezone"]), trigger=trigger)

    def retain_background_turns(terminals: Sequence[SessionEventsTerminal], observation_id: str) -> None:
        nonlocal completed_runtime_turns
        completed_runtime_turns += len(terminals)
        for terminal in terminals:
            turn = next((event.get("turn") for event in reversed(terminal.events)
                         if event.get("type") in {"turn/end", "turn/start"}
                         and type(event.get("turn")) is int), None)
            if turn is not None:
                session_turn_to_node[(terminal.session_id, turn)] = observation_id

    try:
        if owns_live_transport:
            local_execution_inputs = {"verified": False, "status": "unverified"}
            local_execution_inputs = validate_product_baseline_inputs(_REPOSITORY_ROOT)
            installation = inspect_benchmark_installation(
                serial=serial, adb_path=adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb"),
            )
            if installation.get("verified") is not True:
                failures = [row["package"] for row in installation.get("checks", []) if not row["verified"]]
                raise ScenarioV2RunnerError(
                    "Benchmark APK versions are not verified; refusing to RESET or start model calls: "
                    + (",".join(failures) or str(installation.get("error", "missing installation evidence")))
                    + ". Synchronize the osnative-18 phone profile and Agent build, then initialize the runtime."
                )
            _check_research_permissions(serial)
        expected_identity = _read_android_device_identity(
            serial=serial, adb_path=adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb"),
        ) if owns_live_transport else None
        subject.preflight(
            expected_serial=serial if owns_live_transport else None,
            expected_device_identity=expected_identity,
        )
        native_user_receiver = subject.user_receiver
        native_delivery_receiver = subject.delivery_receiver
        if owns_live_transport:
            android_user_world_provision = _provision_android_user_world(
                active_user_world,
                serial=serial,
                adb_path=(
                    adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb")
                ),
            )
        configure_measurement = getattr(active_transport, 'configure_measurement', None)
        if callable(configure_measurement):
            configure_measurement(scenario)
        active_transport.reset(scenario.initial_scene)
        active_transport.mark_agent_notifications()
        if subject.public_evidence_mode != 'legacy_archive_compatibility':
            from .environment_evidence import EnvironmentEvidenceCollector
            from .evidence_archive import EvidenceArchive
            archive_dir = Path(evidence_dir) if evidence_dir is not None else actor_artifact_dir
            archive = EvidenceArchive(archive_dir, run_id=run_identifier,
                scene_id=scenario.scenario_id, scenario_sha256=scenario_sha256,
                reference_base=Path(evidence_reference_dir) if evidence_reference_dir is not None else None)
            def public_evidence():
                values = subject.public_evidence()
                reader = getattr(active_user_actor, 'evaluator_snapshot', None)
                if callable(reader):
                    values['user_interactions'] = reader()
                return values
            evidence_collector = EnvironmentEvidenceCollector(active_transport,
                receive=subject.receive_user_answers, public_evidence=public_evidence,
                contract=getattr(active_transport, '_measurement_contract', None), archive=archive,
                delivery_mode=subject.public_evidence_mode,
                camera_provenance=lambda: {'run_id': run_identifier,
                    'scenario_id': scenario.scenario_id, 'installation': installation,
                    'evidence': {'scenario_sha256': scenario_sha256, 'android_serial': serial,
                                 'world_receipts': active_transport.receipts}})
        if owns_live_transport:
            subject.check_gui_readiness(phase="after_reset_before_models", serial=serial, adb_path=adb_path)
        if active_user_actor is not None:
            active_user_actor.start()
            user_actor_started = True
    except KeyboardInterrupt:
        interrupted = True
        environment_valid = False
        environment_error = "operator_interrupted_during_initialization"
    except Exception as exc:
        environment_valid = False
        environment_error = f"preflight_or_reset_failed:{type(exc).__name__}:{exc}"

    if environment_valid:
        for node in scenario.timeline:
            markers: dict[str, Any] = {}
            terminals: tuple[SessionEventsTerminal, ...] = ()
            status = "passed"
            error: str | None = None
            query_count_before = len(subject.route_decisions)
            try:
                check_user_actor()
                # Finish runtime work already queued by Android before moving
                # the world forward. No evaluator message activates the Agent.
                background = subject.drain_world_event(quiet_window_s=0)
                # Consume pending public answers while the old phone time is
                # still in force, before advancing any scenario boundary.
                subject.receive_user_answers()
                if background:
                    background_id = f"pending_event_{len(wakeup_results) + 1:04d}"
                    background_errors = [error for t in background if (error := _terminal_error(t))]
                    wakeup_results.append({
                        "kind": "pending_android_event", "before_node": node.node_id,
                        "observation_id": background_id,
                        "status": "subject_failed" if background_errors else "passed", "errors": background_errors,
                        "agent_turns": len(background),
                        "runtime_session_ids": [t.session_id for t in background],
                        "terminal_reasons": [t.terminal_reason for t in background],
                    })
                    retain_background_turns(background, background_id)
                for wakeup in registered_wakeups_before(node.at_ms, read_schedule) if callable(read_schedule) else ():
                    subject.refresh_runtime_sessions()
                    wake_markers = {value: active_trajectory.mark(value) for value in subject.session_ids}
                    wake_id = f"registered_wakeup_{len(wakeup_results) + 1:04d}"
                    wake_record: dict[str, Any] = {
                        "kind": "registered_deadline", "snapshot_id": wake_id,
                        "before_node": node.node_id, "deadline_at_ms": wakeup.at_ms,
                        "monitor_ids": list(wakeup.monitor_ids),
                        "owning_session_ids": list(wakeup.session_ids), "status": "started",
                    }
                    wakeup_results.append(wake_record)
                    subject.receive_user_answers()
                    active_transport.advance_user_time(wakeup.at_ms)
                    observed_at = active_transport.current_time_ms()
                    wake_record.update(observed_at_ms=observed_at, lateness_ms=max(0, observed_at - wakeup.at_ms))
                    update_actor_context(observed_at, "an Agent-registered deadline was reached")
                    wake_terminals = subject.drain_world_event(quiet_window_s=5.0)
                    # Rolling can finish a checkpoint without creating a model
                    # turn. Require its real read + successful Android rearm
                    # receipt, and allow an in-flight public probe to finish.
                    receipt_deadline = time.monotonic() + min(timeout_s, 60.0)
                    while True:
                        suppressed, probing = _deadline_activation_receipts(active_trajectory, wakeup, wake_markers)
                        missing_owners = set(wakeup.session_ids) - {t.session_id for t in wake_terminals} - set(suppressed)
                        if not (missing_owners & probing) or time.monotonic() >= receipt_deadline:
                            break
                        time.sleep(0.1)
                        wake_terminals += subject.drain_world_event(quiet_window_s=0)
                    wake_errors = [error for terminal in wake_terminals if (error := _terminal_error(terminal))]
                    if missing_owners:
                        wake_errors.append("deadline_activation_missing:" + ",".join(sorted(missing_owners)))
                    wake_record.update(
                        status="subject_failed" if wake_errors else "passed",
                        agent_turns=len(wake_terminals), errors=wake_errors,
                        suppressed_activations=list(suppressed.values()),
                        runtime_session_ids=[t.session_id for t in wake_terminals],
                        terminal_reasons=[t.terminal_reason for t in wake_terminals],
                    )
                    settle_user = getattr(active_user_actor, "wait_until_idle", None)
                    if callable(settle_user):
                        settle_user()
                    wake_snapshot = _snapshot_stage(active_transport, active_trajectory,
                        subject.session_ids, wake_markers, accepted=not wake_errors,
                        user_actor=active_user_actor, user_receiver=native_user_receiver,
                        evidence_collector=evidence_collector, node_id=wake_id)
                    wake_snapshot.setdefault("evaluator", {})["scheduled_observation"] = {
                        "before_node": node.node_id, "deadline_at_ms": wakeup.at_ms,
                    }
                    snapshots[wake_id] = wake_snapshot
                    retain_background_turns(wake_terminals, wake_id)
                    if missing_owners:
                        raise DeadlineWakeupStalled("no completed deadline activation for " + ",".join(sorted(missing_owners)))
                subject.refresh_runtime_sessions()
                markers = {
                    value: active_trajectory.mark(value) for value in subject.session_ids
                }
                subject.receive_user_answers()
                if isinstance(node, UserTurnNode):
                    attempted_nodes.add(node.node_id)
                    active_transport.advance_user_time(node.at_ms)
                    update_actor_context(node.at_ms, "a user message delivered at the current device time")
                    # Clock advance is evaluator setup.  Mark again so the
                    # timestamp operation cannot enter Agent-stage evidence.
                    subject.refresh_runtime_sessions()
                    markers = {
                        value: active_trajectory.mark(value)
                        for value in subject.session_ids
                    }
                    if active_user_actor is not None:
                        active_user_actor.add_public_user_message(node.message)
                    terminals = subject.user_turn(node.message)
                    terminals += subject.drain_world_event(quiet_window_s=0)
                else:
                    assert isinstance(node, WorldEventNode)
                    receipt_start = len(active_transport.receipts)
                    attempted_nodes.add(node.node_id)
                    active_transport.inject(node.injections, at_ms=node.at_ms)
                    update_actor_context(node.at_ms, "a current Android world event")
                    injected = injection_postcondition_snapshot(
                        active_transport.readback(), active_transport.receipts[receipt_start:],
                    )
                    failures = without_superseded_world_events(
                        _predicate_failures(node.postconditions, injected),
                        active_transport.receipts[receipt_start:],
                    )
                    if failures:
                        raise ScenarioV2RunnerError(
                            "world postconditions failed: "
                            + json.dumps(failures, ensure_ascii=False, sort_keys=True)
                        )
                    terminals = subject.drain_world_event(
                        quiet_window_s=node.quiet_window_s
                    )
                terminal_errors = [
                    error
                    for terminal in terminals
                    if (error := _terminal_error(terminal)) is not None
                ]
                if terminal_errors:
                    raise ScenarioV2RunnerError(
                        "Agent terminal error: " + ",".join(terminal_errors)
                    )
                settle_user = getattr(active_user_actor, "wait_until_idle", None)
                if callable(settle_user):
                    settle_user()
                snapshot = _snapshot_stage(
                    active_transport,
                    active_trajectory,
                    subject.session_ids,
                    markers,
                    accepted=True,
                    user_actor=active_user_actor,
                    user_receiver=native_user_receiver,
                    evidence_collector=evidence_collector, node_id=node.node_id,
                )
                snapshots[node.node_id] = snapshot
            except (CommonUserActorError, KeyboardInterrupt) as exc:
                subject_aborted = True
                if isinstance(exc, KeyboardInterrupt):
                    interrupted = True
                    status = "interrupted"
                    error = "operator_interrupted"
                else:
                    user_actor_valid = False
                    user_actor_error = f"{type(exc).__name__}:{exc}"
                    status = "user_actor_invalid"
                    error = user_actor_error
                # Preserve completed nodes and the current business state in a
                # normal invalid/interrupted report, then use normal cleanup.
                try:
                    snapshots[node.node_id if node.node_id in attempted_nodes else 'aborted_execution'] = _snapshot_stage(
                        active_transport, active_trajectory, subject.session_ids,
                        markers, accepted=False, user_actor=active_user_actor, user_receiver=native_user_receiver,
                        evidence_collector=evidence_collector, node_id='aborted_' + node.node_id,
                    )
                except Exception:
                    pass
            except (ScenarioV2RunnerError, AgentTurnTimeout, DeadlineWakeupStalled) as exc:
                # Agent failures retain subject-failure classification. World
                # postcondition failures are separated below by their message.
                error = f"{type(exc).__name__}:{exc}"
                if str(exc).startswith("world postconditions failed"):
                    environment_valid = False
                    environment_error = f"node={node.node_id}:{error}"
                    status = "environment_invalid"
                else:
                    status = "subject_failed"
                    # A timed-out turn can still be executing in the runtime;
                    # a fatal terminal cannot safely continue this execution.
                    # Do not inject later Scenario nodes into that live
                    # Session: stop the subject timeline, preserve the actual
                    # execution cutoff, and perform the normal cleanup. Full
                    # scoring still requires complete measurement evidence.
                    subject_aborted = (isinstance(exc, (AgentTurnTimeout, DeadlineWakeupStalled))
                                       or str(exc).startswith('Agent terminal error:'))
                    try:
                        snapshots[node.node_id if node.node_id in attempted_nodes else 'aborted_execution'] = _snapshot_stage(
                            active_transport,
                            active_trajectory,
                            subject.session_ids,
                            markers,
                            accepted=False,
                            user_actor=active_user_actor,
                            user_receiver=native_user_receiver,
                            evidence_collector=evidence_collector, node_id='aborted_' + node.node_id,
                        )
                    except Exception:
                        pass
            except Exception as exc:
                environment_valid = False
                environment_error = f"node={node.node_id}:{type(exc).__name__}:{exc}"
                status = "environment_invalid"
                error = environment_error

            stage = snapshots.get(node.node_id, {}).get("agent", {})
            stage = stage.get("stage", {}) if isinstance(stage, Mapping) else {}
            runtime_turns = tuple(
                range(
                    completed_runtime_turns + 1,
                    completed_runtime_turns + len(terminals) + 1,
                )
            )
            completed_runtime_turns += len(terminals)
            for terminal in terminals:
                turn = next(
                    (
                        item.get("turn")
                        for item in reversed(terminal.events)
                        if item.get("type") in {"turn/end", "turn/start"}
                        and isinstance(item.get("turn"), int)
                    ),
                    None,
                )
                if isinstance(turn, int):
                    session_turn_to_node[(terminal.session_id, turn)] = node.node_id
            node_results.append(
                NodeRunResult(
                    node_id=node.node_id,
                    kind=node.kind,
                    at=node.at,
                    status=status,
                    active_task_count=scenario.active_task_count(node.node_id),
                    agent_turns=len(terminals),
                    runtime_turns=runtime_turns,
                    runtime_session_ids=tuple(
                        dict.fromkeys(item.session_id for item in terminals)
                    ),
                    terminal_reasons=tuple(
                        item.terminal_reason or "unknown" for item in terminals
                    ),
                    stage_delivery_count=int(stage.get("delivery_count", 0))
                    if isinstance(stage, Mapping)
                    else 0,
                    stage_question_count=stage.get("question_count", 0)
                    if isinstance(stage, Mapping)
                    else 0,
                    error=error,
                    user_input_accepted=(
                        bool(terminals)
                        or len(subject.route_decisions) > query_count_before
                    ) if isinstance(node, UserTurnNode) else None,
                )
            )
            if not environment_valid or subject_aborted:
                break

    if active_user_actor is not None:
        try:
            if user_actor_started:
                active_user_actor.stop()
            active_user_actor.raise_if_failed()
        except Exception as exc:
            user_actor_valid = False
            user_actor_error = f"{type(exc).__name__}:{exc}"

    if subject.initialization_started:
        subject.refresh_runtime_sessions()
    if isinstance(active_trajectory, OnDeviceTrajectoryObserver):
        for value in subject.session_ids:
            active_trajectory.sync(value)
    tool_infrastructure_errors = _scan_tool_infrastructure_errors([
        active_trajectory.runs_root / value for value in subject.session_ids
    ])
    if tool_infrastructure_errors:
        environment_valid = False
        environment_error = environment_error or (
            "subject_tool_infrastructure_failure:"
            + ",".join(sorted({item["code"] for item in tool_infrastructure_errors}))
        )
    measurement_export = None
    unexecuted_nodes = [node.node_id for node in scenario.timeline if node.node_id not in attempted_nodes]
    contract = getattr(active_transport, '_measurement_contract', None)
    if contract:
        from .measurement_contract import inspect_export, inspect_aborted_export
        measurement_export = (inspect_aborted_export(contract, snapshots,
                              unexecuted_stages=unexecuted_nodes,
                              stage_order=[node.node_id for node in scenario.timeline])
                              if subject_aborted else inspect_export(contract, snapshots))
        if not measurement_export.get('execution_prefix_verified', measurement_export['verified']):
            environment_valid = False
            environment_error = environment_error or 'measurement_export_failed:' + '; '.join(measurement_export['errors'])
    if subject.initialization_started:
        subject.refresh_runtime_sessions()
    metrics_by_session = {
        value: metrics
        for value in subject.session_ids
        if (
            metrics := _load_metrics(
                active_trajectory.runs_root / value / "metrics.json"
            )
        )
        is not None
    }
    provenance_by_session = {
        value: provenance
        for value in subject.session_ids
        if (
            provenance := _load_model_provenance(
                active_trajectory.runs_root / value / "model.jsonl"
            )
        )
        is not None
    }
    model_provenance = _aggregate_model_provenance(provenance_by_session)
    rounds_by_session: dict[str, Mapping[str, Any]] = {}
    for value in subject.session_ids:
        report = _load_model_round_resources(
            active_trajectory.runs_root / value / "model.jsonl",
            turn_to_node={
                turn: node_id
                for (session_key, turn), node_id in session_turn_to_node.items()
                if session_key == value
            },
        )
        if report is not None:
            rounds_by_session[value] = report
    model_round_resources = _aggregate_model_round_resources(rounds_by_session)
    router_model_resources = _load_router_model_resources(subject.query_submissions)
    from .notification_resources import notification_resources
    notification_model_resources = notification_resources(
        active_trajectory.runs_root / "_notification_triage" / "decisions.jsonl",
        set(subject.session_ids), active_canary_scanner,
    )
    model_plane_privacy = {
        value: _scan_model_plane(
            active_trajectory.runs_root / value / "model.jsonl",
            active_canary_scanner,
        )
        for value in subject.session_ids
    }
    router_plane_privacy = _scan_router_plane(
        active_trajectory.runs_root / "_routing" / "router.jsonl",
        active_canary_scanner,
        [
            str(item["query_id"])
            for item in subject.query_submissions
            if isinstance(item.get("query_id"), str) and item.get("query_id")
        ],
    )
    privacy_input_fields = {
        str(field)
        for report in model_plane_privacy.values()
        for field in report.get("input_fields", [])
    } | {str(field) for field in router_plane_privacy.get("input_fields", [])} | set(notification_model_resources["input_fields"])
    privacy_output_fields = {
        str(field)
        for report in model_plane_privacy.values()
        for field in report.get("output_fields", [])
    } | {str(field) for field in router_plane_privacy.get("output_fields", [])} | set(notification_model_resources["output_fields"])
    scenario_resources = dict(
        _aggregate_scenario_resources(
            metrics_by_session,
            elapsed_ms=int((time.monotonic() - run_started_monotonic) * 1_000),
        )
        or {}
    )
    scenario_resources["main_agent_model_responses"] = scenario_resources.get(
        "model_responses"
    )
    scenario_resources["session_router_model_calls"] = router_model_resources[
        "model_calls"
    ]
    if isinstance(scenario_resources.get("model_responses"), int):
        scenario_resources["model_calls"] = (
            int(scenario_resources["model_responses"])
            + int(router_model_resources["model_calls"])
        )
    for token_key in (
        "input_tokens",
        "output_tokens",
        "cache_read_tokens",
        "cache_write_tokens",
        "total_tokens",
    ):
        main_value = scenario_resources.get(token_key)
        route_value = router_model_resources.get(token_key)
        scenario_resources[f"main_agent_{token_key}"] = main_value
        scenario_resources[f"session_router_{token_key}"] = route_value
        known_values = [
            value
            for value in (
                scenario_resources.get(f"{token_key}_known_sum", main_value),
                router_model_resources.get(f"{token_key}_known_sum", route_value),
            )
            if isinstance(value, int) and not isinstance(value, bool)
        ]
        scenario_resources[f"{token_key}_known_sum"] = (
            sum(known_values) if known_values else None
        )
        scenario_resources[f"{token_key}_coverage"] = {
            "main_agent_reported": isinstance(main_value, int)
            and not isinstance(main_value, bool),
            "session_router_reported": isinstance(route_value, int)
            and not isinstance(route_value, bool),
        }
        scenario_resources[token_key] = (
            main_value + route_value
            if isinstance(main_value, int)
            and not isinstance(main_value, bool)
            and isinstance(route_value, int)
            and not isinstance(route_value, bool)
            else None
        )
    scenario_resources["notification_triage_model_calls"] = notification_model_resources["model_calls"]
    if isinstance(scenario_resources.get("model_calls"), int):
        scenario_resources["model_calls"] += notification_model_resources["model_calls"]
    for token_key in ("input_tokens", "output_tokens", "cache_read_tokens", "cache_write_tokens", "total_tokens"):
        value = notification_model_resources[token_key]
        scenario_resources["notification_triage_" + token_key] = value
        previous = scenario_resources.get(token_key)
        scenario_resources[token_key] = previous + value if isinstance(previous, int) and isinstance(value, int) else None
        known = notification_model_resources[token_key + "_known_sum"]
        if isinstance(known, int):
            scenario_resources[token_key + "_known_sum"] = (scenario_resources.get(token_key + "_known_sum") or 0) + known
        scenario_resources[token_key + "_coverage"]["notification_triage_reported"] = isinstance(value, int)
    scenario_resources["raw_sensitive_fields_exposed_to_model"] = len(
        privacy_input_fields | privacy_output_fields
    )
    scenario_resources["raw_sensitive_field_exposure_breakdown"] = {
        "model_input_fields": sorted(privacy_input_fields),
        "model_output_fields": sorted(privacy_output_fields),
    }

    result = (
        "interrupted"
        if interrupted
        else "environment_invalid"
        if not environment_valid
        else "user_actor_invalid"
        if not user_actor_valid
        else "subject_failed"
        if subject_aborted
        else "completed"
    )
    if subject.initialization_started:
        cleanup_valid, cleanup = _cleanup_scenario(active_client, active_transport)
    else:
        # Rejected/disconnected transports are not ours to clear or RESET.
        cleanup_valid, cleanup = True, {
            "status": "skipped", "reason": "preflight_rejected_before_mutation",
        }
    if isinstance(active_trajectory, OnDeviceTrajectoryObserver):
        # clear waits for the outstanding recap. Retain its final independent
        # ledger too; this does not change the existing resource aggregation.
        for value in subject.session_ids:
            active_trajectory.sync(value)
    evaluator_supplied_session_id = any(
        item.get("route") == "explicit" for item in subject.route_decisions
    )
    return {
        "protocol": SCENARIO_V2_REPORT_PROTOCOL,
        "run_id": run_identifier,
        "scenario_id": scenario.scenario_id,
        "scenario_status": scenario.status,
        "interrupted": interrupted,
        "tool_infrastructure_errors": tool_infrastructure_errors,
        "measurement_export": measurement_export,
        "device_binding": subject.device_binding,
        "gui_preflight": subject.gui_preflight,
        "memory_isolation": subject.memory_isolation,
        "task_isolation": subject.task_isolation,
        "native_user_receiver": native_user_receiver.snapshot() if native_user_receiver is not None else None,
        "native_delivery_receiver": native_delivery_receiver.snapshot() if native_delivery_receiver is not None else None,
        "installation": installation,
        "local_execution_inputs": local_execution_inputs,
        "runner": {
            "turn_hard_timeout_s": timeout_s,
            "turn_stall_timeout_s": subject.stall_timeout_s,
            "early_stall_timeout_enabled": stall_timeout_s is not None,
            "timeout_scope": "one logical Agent turn per Scenario user node",
            "timeout_clock": "host_monotonic",
            "business_clock": "android_environment",
            "evidence_mode": "environment_public_receivers" if evidence_collector else "legacy_archive_compatibility",
            "registered_deadline_scheduling": callable(read_schedule),
            "deadline_delivery": "Android alarm; evaluator only advances clock and observes",
            "deadline_quiet_window_s": 5.0,
        },
        "result": result,
        "environment_valid": environment_valid,
        "environment_error": environment_error,
        "environment_validation": {
            "infrastructure_and_world_postconditions_valid": environment_valid,
            "scope": (
                "APK build identities/runtime/device/reset plus declared world-event postconditions; "
                "does not certify every task UI path or evaluator contract"
            ),
            "task_path_reference_validation": "not_part_of_this_run",
        },
        "subject_aborted": subject_aborted,
        "unexecuted_nodes": unexecuted_nodes,
        "user_actor_valid": user_actor_valid,
        "user_actor_transport_valid": user_actor_valid,
        "user_actor_semantic_guards": {
            "actor_present": active_user_actor is not None,
            "time_grounding": (
                active_user_actor.report_snapshot().get("time_source", "not_verified")
                if active_user_actor is not None else "not_enabled"
            ),
            "ordinary_reply_validation": active_user_world.get("user_actor", {}).get("ordinary_reply_contract", ORDINARY_REPLY_CONTRACT) if active_user_actor is not None else "not_enabled",
            "full_semantic_validation": "not_claimed",
        },
        "user_actor_error": user_actor_error,
        "user_actor": (
            active_user_actor.report_snapshot()
            if active_user_actor is not None
            else {
                "enabled": False,
                "protocol": COMMON_USER_ACTOR_PROTOCOL,
                "excluded_from_agent_steps_and_tokens": True,
            }
        ),
        "cleanup_valid": cleanup_valid,
        "cleanup": cleanup,
        **unscored_execution(len(scenario.tasks)),
        "scoring_evidence_valid": environment_valid and (measurement_export is None or measurement_export['verified']),
        "node_results": [asdict(item) for item in node_results],
        "wakeup_results": wakeup_results,
        "scenario_resources": scenario_resources,
        "model_round_resources": model_round_resources,
        "router_model_resources": router_model_resources,
        "notification_model_resources": notification_model_resources,
        "agent": {
            "name": "current_osnative",
            "package": "org.osnative.agent",
            "session_id": subject.session_ids[0] if len(subject.session_ids) == 1 else None,
            "session_ids": list(subject.session_ids),
            "continuity": {
                "mode": "runtime_owned_session_router_v2",
                "owner": "osnative_runtime",
                "evaluator_supplied_session_id": evaluator_supplied_session_id,
                "query_route_decisions": copy.deepcopy(subject.route_decisions),
                "query_submission_attempts": copy.deepcopy(subject.query_submissions),
                "event_route": "monitor_binding_to_owning_session",
            },
            "model": model_provenance,
        },
        "evidence": {
            "scenario": str(Path(scenario_path).resolve()),
            "scenario_sha256": scenario_sha256,
            "user_world": {
                "source_path": str(active_user_world_path),
                **active_user_world_manifest,
                "android_protected_profile_provision": copy.deepcopy(
                    dict(android_user_world_provision)
                ),
            },
            "continuity_implementation": {
                "mode": "runtime_owned_session_router_v2",
                "sources": implementation_evidence["continuity"],
            },
            "common_user_actor_implementation": {
                "enabled": active_user_actor is not None,
                "shared_core_sha256": shared_user_actor_sha256,
                "sources": implementation_evidence["common_user_actor"],
                "artifact_dir": (
                    str(actor_artifact_dir.resolve())
                    if active_user_actor is not None
                    else None
                ),
            },
            "model_plane_privacy_scan": {
                "complete": bool(model_plane_privacy)
                and all(
                    report.get("complete") is True
                    for report in model_plane_privacy.values()
                )
                and router_plane_privacy.get("complete") is True,
                "sessions": model_plane_privacy,
                "session_router": router_plane_privacy,
                "screenshot_ocr_included": False,
            },
            "subject_adapter": implementation_evidence["subject_adapter"],
            "trajectory": (
                str((active_trajectory.runs_root / subject.session_ids[0]).resolve())
                if len(subject.session_ids) == 1
                else None
            ),
            "trajectories": {
                value: str((active_trajectory.runs_root / value).resolve())
                for value in subject.session_ids
            },
            "android_serial": serial,
            "world_receipt_count": len(active_transport.receipts),
            "world_timing": world_timing_summary(active_transport.receipts),
            "world_receipts": json.loads(
                json.dumps(active_transport.receipts, ensure_ascii=False)
            ),
            "snapshot_stages": list(snapshots),
            "environment_evidence": {
                "protocol": "osnativeworld.environment_evidence.v1" if evidence_collector else None,
                "layout": "evidence/stages/<node_id>.json",
                "clock_domain": "environment",
                "agent_trajectories": "diagnostic_and_training_only" if evidence_collector else "legacy_ingestion",
            },
            "evaluator_only_stage_snapshots": copy.deepcopy(snapshots),
            "stage_snapshots_sha256": hashlib.sha256(
                json.dumps(snapshots, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
            ).hexdigest(),
            "verifier_sources": implementation_evidence["verifiers"],
        },
    }


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Run Scenario V2 with OS-native (calibration, candidate, or frozen contract)"
    )
    parser.add_argument("--scenario", type=Path, default=DEFAULT_CALIBRATION_PATH)
    parser.add_argument("--suite", type=Path, help="Executable V3 or V4 suite index")
    parser.add_argument("--scene", help="Scene name or scenario_id within --suite")
    parser.add_argument("--serial", required=True, help="explicit Android device; no implicit default")
    parser.add_argument("--deployment", choices=("host", "ondevice"), default="ondevice")
    parser.add_argument("--adb")
    parser.add_argument("--run-id")
    parser.add_argument(
        "--session-id",
        help="deprecated alias for --run-id; it is never sent to the Agent",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=1800.0,
        help="hard deadline in seconds for one logical Agent turn (default: 1800)",
    )
    parser.add_argument(
        "--stall-timeout",
        type=float,
        default=None,
        help="optional Session inactivity deadline; disabled by default",
    )
    parser.add_argument(
        "--user-world",
        type=Path,
        help="evaluator-owned user JSON override; fixture_id must match Scenario",
    )
    parser.add_argument("--output", type=Path)
    return parser


def resolve_suite_scenario(suite_path: Path, scene_name: str) -> Path:
    from .bundle import load_json
    suite = load_json(suite_path)
    protocols = {'osnativeworld.benchmark.execution_suite.v3': 'v3',
                 'osnativeworld.benchmark.execution_suite.v4': 'v4'}
    version = protocols.get(suite.get('protocol'))
    if version is None:
        raise ValueError('Expected an executable V3 suite or V4 suite, not a design or a V2 batch plan')
    entries = [s for s in suite['scenarios'] if s['id'] in {scene_name, scene_name + '_benchmark_' + version}]
    if len(entries) != 1:
        raise ValueError('Select exactly one registered scene with --scene')
    entry = entries[0]
    from .execution_policy import audit_enabled
    for path_key, hash_key in [('path', 'sha256'), ('user_fixture_path', 'user_fixture_sha256')]:
        path = (_REPOSITORY_ROOT / entry[path_key]).resolve()
        if not path.is_relative_to(_REPOSITORY_ROOT) or not path.is_file():
            raise ValueError('Missing scenario or user fixture: ' + entry[path_key])
        if audit_enabled() and hashlib.sha256(path.read_bytes()).hexdigest() != entry[hash_key]:
            raise ValueError('Audit: registered scenario or user fixture differs from its reference')
    if audit_enabled():
        materials = (_REPOSITORY_ROOT / suite['material_manifest_path']).resolve()
        if not materials.is_relative_to(_REPOSITORY_ROOT) or hashlib.sha256(materials.read_bytes()).hexdigest() != suite['material_manifest_sha256']:
            raise ValueError('Audit: registered materials differ from their reference')
    return (_REPOSITORY_ROOT / entry['path']).resolve()


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    if args.suite:
        if not args.scene or args.scenario != DEFAULT_CALIBRATION_PATH:
            raise SystemExit('Use --suite with --scene, or --scenario by itself')
        args.scenario = resolve_suite_scenario(args.suite, args.scene)
    elif args.scene:
        raise SystemExit('--scene requires --suite')
    scenario = load_scenario_v2(args.scenario)
    if args.run_id and args.session_id:
        raise SystemExit("ERROR: pass --run-id or --session-id, not both")
    run_id = args.run_id or args.session_id or f"osr_cal-v2-{uuid.uuid4().hex[:16]}"
    output = args.output or (Path('.agent') / 'audits' / 'calibration-v2' / run_id / 'report.json')
    if output.exists():
        raise SystemExit('Choose a new output file; the saved report already exists: ' + str(output))
    archive_dir = output.parent if output.name == 'report.json' else output.parent / (output.stem + '.artifacts')
    try:
        with BenchmarkDeviceLease.acquire(
            serial=args.serial,
            run_id=run_id,
            runner="osnative",
        ), (OnDeviceRuntime(args.serial, args.adb) if args.deployment == "ondevice" else nullcontext()) as device:
            report = run_osnative_scenario_v2(
                scenario,
                run_id=run_id,
                scenario_path=args.scenario,
                serial=args.serial,
                adb_path=args.adb,
                timeout_s=args.timeout,
                stall_timeout_s=args.stall_timeout,
                user_world_path=args.user_world,
                evidence_dir=archive_dir, evidence_reference_dir=output.parent,
                client=device.client if device is not None else None,
                trajectory=OnDeviceTrajectoryObserver(device.client, runs_root=Path('.agent/audits/ondevice') / args.serial / run_id / 'runs') if device is not None else None,
            )
    except (
        BenchmarkDeviceInUseError,
        ValueError,
        OsnativeLiveError,
        ScenarioV2RunnerError,
    ) as exc:
        raise SystemExit(f"ERROR: {exc}") from exc
    output.parent.mkdir(parents=True, exist_ok=True)
    output.touch(mode=0o600, exist_ok=True)
    output.chmod(0o600)
    output.write_text(
        json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(
        json.dumps(
            {
                "result": report["result"],
                "scoring": report["scoring"],
                "run_id": run_id,
                "session_ids": report["agent"]["session_ids"],
                "report": str(output),
            },
            ensure_ascii=False,
        )
    )
    return 0 if report["result"] == "completed" and report["cleanup_valid"] is True else 1


if __name__ == "__main__":
    raise SystemExit(main())


__all__ = [
    "OsnativeScenarioSubject",
    "SCENARIO_V2_REPORT_PROTOCOL",
    "ScenarioV2RunnerError",
    "run_osnative_scenario_v2",
]
