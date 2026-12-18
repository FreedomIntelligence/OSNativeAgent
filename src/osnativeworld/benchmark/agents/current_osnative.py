from __future__ import annotations

import hashlib
import json
import os
import subprocess
import time
from dataclasses import replace
from pathlib import Path
from typing import Any, Mapping

from osnativeworld.android_bridge import AndroidEventStream, AndroidSystemBridge
from osnativeworld.android_os_bridge import AndroidOSBridge
from osnativeworld.benchmark.budget import EpisodeBudgetLedger
from osnativeworld.benchmark.experiment import (
    declaration_path_from_env,
    write_agent_declaration,
)
from osnativeworld.benchmark.product_baseline import (
    DEFAULT_BASELINE,
    PROJECT_ROOT,
    load_product_baseline,
)
from osnativeworld.benchmark.scenario_clock import read_scenario_clock
from osnativeworld.benchmark.user_world import (
    load_baseline_user_world,
    profile_document,
)
from osnativeworld.core import SessionIngress
from osnativeworld.core.types import TaskMode
from osnativeworld.model_config import ModelConfig
from osnativeworld.profile_tools import provision_profile
from osnativeworld.production_host import (
    AndroidProductionConfig,
    build_android_production_runner,
)
from osnativeworld.runtimes.structured_tool.model_client import prompt_manifest
from osnativeworld.runtimes.openai_compat import model_config_within_activation_deadline
from osnativeworld.tool_surfaces import OS_NATIVE_BASE_TOOLS, treatment_tool_surface


def _required_env(name: str) -> str:
    value = os.environ.get(name, "").strip()
    if not value:
        raise RuntimeError(f"missing_required_environment:{name}")
    return value


def _scenario_time_provider() -> Mapping[str, Any]:
    return read_scenario_clock(
        Path(_required_env("OSNATIVEWORLD_SCENARIO_CLOCK_FILE")).resolve()
    )


def _process_generation() -> int:
    raw = os.environ.get("OSNATIVEWORLD_AGENT_PROCESS_GENERATION", "1").strip()
    try:
        generation = int(raw)
    except ValueError as exc:
        raise RuntimeError("agent_process_generation_must_be_an_integer") from exc
    if generation < 1:
        raise RuntimeError("agent_process_generation_must_be_positive")
    return generation


def _activation_step_budget(configured_model_calls: int) -> int:
    """Return the shared per-activation ceiling for both treatments.

    The episode ledger remains the authoritative total-call budget. A hidden
    40-turn cap unfairly ended long GUI activations while OS-native could be
    activated again for the same lifecycle event, so the default is now the
    full public episode allowance. An explicit override may only lower it.
    """

    configured = int(configured_model_calls)
    if configured < 1:
        raise RuntimeError("configured_model_call_budget_must_be_positive")
    raw = os.environ.get("OSNATIVEWORLD_AGENT_STEP_BUDGET", "").strip()
    requested = configured if not raw else int(raw)
    if requested < 1:
        raise RuntimeError("OSNATIVEWORLD_AGENT_STEP_BUDGET_must_be_positive")
    return min(requested, configured)


def _load_public_task(path: Path) -> dict[str, Any]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict) or raw.get("schema_version") != 1:
        raise RuntimeError("public_task_must_be_a_schema_version_1_object")
    instruction = raw.get("instruction")
    if not isinstance(instruction, str) or not instruction.strip():
        raise RuntimeError("public_task_instruction_is_required")
    return raw


def _provision_personal_profile(store) -> dict[str, Any]:
    configured = os.environ.get("OSNATIVEWORLD_PERSONAL_PROFILE_JSON", "").strip()
    if configured:
        path = Path(configured).resolve()
        payload = path.read_bytes()
        raw = json.loads(payload.decode("utf-8"))
        source = str(path)
    else:
        baseline = load_product_baseline(DEFAULT_BASELINE)
        user_world, path = load_baseline_user_world(baseline, PROJECT_ROOT)
        raw = profile_document(user_world)
        payload = json.dumps(
            raw, ensure_ascii=False, sort_keys=True, separators=(",", ":")
        ).encode("utf-8")
        source = str(path.relative_to(PROJECT_ROOT))
    if not isinstance(raw, Mapping):
        raise RuntimeError("personal_profile_document_must_be_an_object")
    count = provision_profile(store, raw)
    return {
        "configured": True,
        "field_count": count,
        "document_sha256": hashlib.sha256(payload).hexdigest(),
        "model_surface": "scoped_os_disclosure",
        "source": source,
    }


def _load_allowed_gui_packages() -> tuple[str, ...]:
    """Load the shared phone-profile public App universe.

    The environment-variable name is retained for artifact compatibility. Its
    value is profile-level and task-independent; TaskSpec.required_apps never
    selects the Apps or tools available to the model.
    """

    value = _required_env("OSNATIVEWORLD_ALLOWED_GUI_PACKAGES_JSON")
    try:
        raw = json.loads(value)
    except json.JSONDecodeError as exc:
        raise RuntimeError("allowed_gui_packages_must_be_valid_json") from exc
    if (
        not isinstance(raw, list)
        or not raw
        or any(not isinstance(item, str) or not item.strip() for item in raw)
    ):
        raise RuntimeError("allowed_gui_packages_must_be_a_non_empty_string_array")
    return tuple(dict.fromkeys(item.strip() for item in raw))


def _assert_formal_os_tool_surface(
    tool_manifest: tuple[Mapping[str, Any], ...] | list[Mapping[str, Any]],
) -> dict[str, list[str]]:
    """Reject drift from the task-neutral OS-native treatment surface."""

    names = [str(schema.get("name", "")).strip() for schema in tool_manifest]
    if any(not name for name in names) or len(names) != len(set(names)):
        raise RuntimeError("formal_os_tool_surface_has_invalid_or_duplicate_names")
    actual = frozenset(names)
    if actual != OS_NATIVE_BASE_TOOLS:
        missing = ",".join(sorted(OS_NATIVE_BASE_TOOLS - actual)) or "none"
        unexpected = ",".join(sorted(actual - OS_NATIVE_BASE_TOOLS)) or "none"
        raise RuntimeError(
            "formal_os_tool_surface_mismatch:"
            f"missing={missing}:unexpected={unexpected}"
        )
    projected = treatment_tool_surface(actual)
    if projected["optional_app_capability"]:
        raise RuntimeError("formal_os_tool_surface_contains_app_capability")
    return projected


def _require_device_workspace(
    *,
    adb: str,
    serial: str,
    package: str,
) -> dict[str, Any]:
    """Fail before model execution if a declared OS capability is unavailable."""

    status = AndroidOSBridge(
        adb=adb,
        serial=serial,
        workspace_package=package,
    ).get_workspace_status()
    if status.get("ready") is not True:
        error = str(status.get("error") or "device_workspace_preflight_failed")
        capabilities = json.dumps(
            status.get("capabilities", {}),
            ensure_ascii=True,
            sort_keys=True,
        )
        raise RuntimeError(f"{error}:package={package}:capabilities={capabilities}")
    return status


def _project_root() -> Path:
    return Path(__file__).resolve().parents[4]


def _episode_status(path: Path) -> str:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return ""
    if not isinstance(raw, Mapping):
        return ""
    return str(raw.get("status", "")).strip()


def _write_progress(path: Path | None, payload: Mapping[str, Any]) -> None:
    if path is None:
        return
    rendered = {
        "protocol": "osnativeworld.agent_progress.v1",
        "process_generation": _process_generation(),
        **dict(payload),
        "updated_at_ms": int(time.time() * 1000),
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(
        json.dumps(rendered, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    temporary.replace(path)


def _append_terminal_record(path: Path, payload: Mapping[str, Any]) -> None:
    """Publish one durable activation completion record for the evaluator."""

    rendered = {
        "protocol": "osnativeworld.activation_terminal.v1",
        **dict(payload),
        "updated_at_ms": int(time.time() * 1000),
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    needs_separator = False
    try:
        with path.open("rb") as existing:
            existing.seek(0, os.SEEK_END)
            if existing.tell() > 0:
                existing.seek(-1, os.SEEK_END)
                needs_separator = existing.read(1) != b"\n"
    except OSError:
        pass
    with path.open("a", encoding="utf-8") as handle:
        if needs_separator:
            handle.write("\n")
        handle.write(json.dumps(rendered, ensure_ascii=False, sort_keys=True) + "\n")
        handle.flush()
        os.fsync(handle.fileno())


def _published_terminal_run_ids(path: Path) -> set[str]:
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return set()
    published: set[str] = set()
    for line in lines:
        try:
            raw = json.loads(line)
        except json.JSONDecodeError:
            continue
        if not isinstance(raw, Mapping):
            continue
        if raw.get("protocol") != "osnativeworld.activation_terminal.v1":
            continue
        run_id = str(raw.get("run_id", "")).strip()
        if run_id:
            published.add(run_id)
    return published


def _settled_activation_ordinals(
    run_results: list[dict[str, Any]],
) -> dict[str, int]:
    """Number logical activations, not provider/runtime attempts.

    A failed run is deliberately retryable for the same activation_id.  It
    must remain visible as an attempt diagnostic, but it must not advance the
    evaluator's activation barrier or inflate the logical activation count.
    """

    ordinals: dict[str, int] = {}
    for run in run_results:
        if str(run.get("status", "")) not in {"succeeded", "awaiting_user"}:
            continue
        activation_id = str(run.get("activation_id", "")).strip()
        if activation_id and activation_id not in ordinals:
            ordinals[activation_id] = len(ordinals) + 1
    return ordinals


def _publish_missing_terminal_records(
    path: Path,
    *,
    task_id: str,
    episode_id: str,
    session_id: str,
    run_results: list[dict[str, Any]],
    operations: list[Any],
    activation_commits: list[dict[str, Any]],
    event_count: int,
    activation_snapshots: Mapping[str, Mapping[str, Any]] | None = None,
) -> int:
    """Recoverably project durable Core results into the evaluator protocol."""

    published = _published_terminal_run_ids(path)
    commits = {
        str(item.get("activation_id", "")): item
        for item in activation_commits
    }
    written = 0
    activation_ordinals = _settled_activation_ordinals(run_results)
    for run in run_results:
        if str(run.get("status", "")) not in {"succeeded", "awaiting_user"}:
            # Failed runs are intentionally left unacked by Core and may be
            # retried with a fresh runtime. They are diagnostic results, not
            # a world-advance terminal barrier.
            continue
        run_id = str(run.get("run_id", "")).strip()
        if not run_id or run_id in published:
            continue
        activation_id = str(run.get("activation_id", ""))
        activation_count = activation_ordinals.get(activation_id)
        if activation_count is None:
            continue
        commit = commits.get(activation_id)
        if commit is None or commit.get("exit_drain_complete") is not True:
            continue
        snapshot = dict((activation_snapshots or {}).get(activation_id, {}))
        trigger_events: list[dict[str, Any]] = []
        raw_events = snapshot.get("events", [])
        if isinstance(raw_events, list):
            for raw_event in raw_events:
                if not isinstance(raw_event, Mapping):
                    continue
                fields = raw_event.get("fields", {})
                if not isinstance(fields, Mapping):
                    fields = {}
                trigger_events.append(
                    {
                        "event_id": str(raw_event.get("event_id", "")),
                        "event_type": str(raw_event.get("event_type", "")),
                        "sequence": raw_event.get("sequence"),
                        "source": str(raw_event.get("source", "")),
                        "title": str(fields.get("title", "")),
                        "text": str(fields.get("text", "")),
                    }
                )
        activation_operations = [
            operation
            for operation in operations
            if operation.activation_id == activation_id
        ]
        operations_terminal = bool(commit["operations_terminal"])
        effects_settled = bool(commit["effects_settled"])
        _append_terminal_record(
            path,
            {
                "task_id": task_id,
                "episode_id": episode_id,
                "session_id": session_id,
                "activation_id": activation_id,
                "run_id": run_id,
                "status": "terminal",
                "run_status": str(run.get("status", "")),
                "decision": str(
                    run.get(
                        "intervention_class",
                        run.get("decision", "silent"),
                    )
                ),
                "intervention_class": str(
                    run.get(
                        "intervention_class",
                        run.get("decision", "silent"),
                    )
                ),
                "action_attempted": bool(run.get("action_attempted", False)),
                "legacy_decision": str(run.get("decision", "silent")),
                "activation_count": activation_count,
                "event_count": event_count,
                "event_ack_through": int(commit["event_ack_through"]),
                "trigger_events": trigger_events,
                "operations_terminal": operations_terminal,
                "effects_settled": effects_settled,
                "memory_committed": bool(commit["memory_committed"]),
                "exit_drain_complete": bool(commit["exit_drain_complete"]),
                "terminal_ledger_proof": {
                    "run_result_committed": True,
                    "core_commit_at": commit.get("committed_at"),
                    "exit_drain_completed_at": commit.get(
                        "exit_drain_completed_at"
                    ),
                    "exit_drain_ack_through": commit.get(
                        "exit_drain_ack_through"
                    ),
                    "exit_drain_delivered_through": commit.get(
                        "exit_drain_delivered_through"
                    ),
                },
                "operation_count": len(activation_operations),
                "outcome": "settled" if effects_settled else "unresolved_effect",
                "terminal_reason": str(run.get("terminal_reason", "")),
            },
        )
        published.add(run_id)
        written += 1
    return written


def _initialize_harness(adb: str, serial: str, reset_token: str) -> None:
    completed = subprocess.run(
        [
            adb,
            "-s",
            serial,
            "shell",
            "am",
            "broadcast",
            "-n",
            "com.dynamicworld.harness/.HarnessCommandReceiver",
            "-a",
            "com.dynamicworld.harness.RESET",
            "--es",
            "reset_token",
            reset_token,
        ],
        capture_output=True,
        text=True,
        timeout=20,
        check=False,
    )
    if completed.returncode != 0:
        detail = (completed.stderr or completed.stdout).strip()[:500]
        raise RuntimeError(f"benchmark_harness_reset_failed:{detail}")
    status = AndroidEventStream(adb=adb, serial=serial)
    deadline = time.monotonic() + 20.0
    last: Mapping[str, Any] | None = None
    while time.monotonic() < deadline:
        last = status.reset_status()
        if (
            last.get("ok") is True
            and str(last.get("reset_generation", "")) == reset_token
            and last.get("system_state_baseline_ready") is True
            and last.get("system_state_baseline_epoch") == last.get("reset_epoch")
        ):
            system = AndroidSystemBridge(adb=adb, serial=serial)
            started = system.monitor_start()
            if started.get("ok") is not True:
                raise RuntimeError(
                    "benchmark_system_monitor_start_failed:"
                    f"{started.get('error', 'unknown')}"
                )
            monitor_deadline = time.monotonic() + 20.0
            monitor_status: Mapping[str, Any] = started
            while time.monotonic() < monitor_deadline:
                monitor_status = system.monitor_status()
                if (
                    monitor_status.get("ok") is True
                    and monitor_status.get("running") is True
                    and monitor_status.get("receiver_registered") is True
                    and monitor_status.get("connectivity_callback_registered") is True
                    and monitor_status.get("system_state_baseline_ready") is True
                    and monitor_status.get("system_state_baseline_epoch")
                    == last.get("reset_epoch")
                ):
                    return
                time.sleep(0.2)
            raise RuntimeError(
                f"benchmark_system_monitor_start_timeout:{monitor_status}"
            )
        time.sleep(0.2)
    raise RuntimeError(f"benchmark_harness_reset_timeout:{last}")


def _resume_harness(adb: str, serial: str, reset_token: str) -> None:
    """Reconnect after evaluator-injected host-process death without reset.

    Resetting here would erase the Android event backlog that the recovery
    probe is meant to test. The durable reset epoch and framework monitor must
    still match the original episode, otherwise continuation fails closed.
    """

    stream = AndroidEventStream(adb=adb, serial=serial)
    deadline = time.monotonic() + 20.0
    last: Mapping[str, Any] | None = None
    while time.monotonic() < deadline:
        last = stream.reset_status()
        if (
            last.get("ok") is True
            and str(last.get("reset_generation", "")) == reset_token
            and last.get("system_state_baseline_ready") is True
            and last.get("system_state_baseline_epoch") == last.get("reset_epoch")
        ):
            system = AndroidSystemBridge(adb=adb, serial=serial)
            started = system.monitor_start()
            if started.get("ok") is not True:
                raise RuntimeError(
                    "benchmark_system_monitor_resume_failed:"
                    f"{started.get('error', 'unknown')}"
                )
            monitor_deadline = time.monotonic() + 20.0
            monitor_status: Mapping[str, Any] = started
            while time.monotonic() < monitor_deadline:
                monitor_status = system.monitor_status()
                if (
                    monitor_status.get("ok") is True
                    and monitor_status.get("running") is True
                    and monitor_status.get("receiver_registered") is True
                    and monitor_status.get("connectivity_callback_registered") is True
                    and monitor_status.get("system_state_baseline_ready") is True
                    and monitor_status.get("system_state_baseline_epoch")
                    == last.get("reset_epoch")
                ):
                    return
                time.sleep(0.2)
            raise RuntimeError(
                f"benchmark_system_monitor_resume_timeout:{monitor_status}"
            )
        time.sleep(0.2)
    raise RuntimeError(f"benchmark_harness_resume_epoch_mismatch:{last}")


def _normalize_foreground_to_home(adb: str, serial: str) -> None:
    """Remove cross-episode foreground Activity leakage before model startup.

    A previous task may legitimately end in a support App that is outside the
    next task's GUI allowlist. Starting from that stale Activity makes even
    Back/Home recovery look unauthorized to the bounded GUI layer. The fixed
    Android HOME action is evaluator/runtime isolation, not a model tool or a
    task-specific shortcut.
    """

    completed = subprocess.run(
        [
            adb,
            "-s",
            serial,
            "shell",
            "am",
            "start",
            "-W",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            "android.intent.category.HOME",
        ],
        capture_output=True,
        text=True,
        timeout=20,
        check=False,
    )
    if completed.returncode != 0:
        detail = (completed.stderr or completed.stdout).strip()[:500]
        raise RuntimeError(f"benchmark_home_normalization_failed:{detail}")


def main() -> int:
    task_path = Path(_required_env("OSNATIVEWORLD_TASK_FILE")).resolve()
    artifact_root = Path(_required_env("OSNATIVEWORLD_ARTIFACT_DIR")).resolve()
    episode_id = _required_env("OSNATIVEWORLD_EPISODE_ID")
    serial = _required_env("ADB_SERIAL")
    task = _load_public_task(task_path)
    task_id = str(task.get("task_id", "benchmark_task")).strip() or "benchmark_task"
    process_generation = _process_generation()
    task_budget = task.get("agent_budget", {})
    timeout_s = float(
        task_budget.get("timeout_s", 300)
        if isinstance(task_budget, Mapping)
        else 300
    )
    activation_watchdog_s = min(
        900.0,
        float(os.environ.get("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S", "900")),
    )
    if activation_watchdog_s <= 0:
        raise RuntimeError("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S_must_be_positive")
    configured_shutdown_grace_s = float(
        os.environ.get("OSNATIVEWORLD_ACTIVATION_SHUTDOWN_GRACE_S", "30")
    )
    if configured_shutdown_grace_s < 0:
        raise RuntimeError(
            "OSNATIVEWORLD_ACTIVATION_SHUTDOWN_GRACE_S_must_not_be_negative"
        )
    shutdown_grace_s = min(
        configured_shutdown_grace_s,
        max(0.1, activation_watchdog_s * 0.1),
    )
    model_envelope_s = max(1.0, activation_watchdog_s - shutdown_grace_s)
    requested_deadline = os.environ.get("OSNATIVEWORLD_AGENT_DEADLINE_MS", "").strip()
    deadline_ms = min(
        int(requested_deadline) if requested_deadline else int(model_envelope_s * 1000),
        int(model_envelope_s * 1000),
    )
    if deadline_ms < 1000:
        raise RuntimeError("OSNATIVEWORLD_AGENT_DEADLINE_MS_must_be_at_least_1000")
    # ``timeout_s`` is a legacy task field. It is not the per-activation
    # ceiling anymore; the supervisor supplies a separate episode watchdog.
    episode_watchdog_s = float(
        os.environ.get(
            "OSNATIVEWORLD_EPISODE_WATCHDOG_S",
            str(
                max(
                    timeout_s,
                    max(900.0, activation_watchdog_s) * 4.0 + 60.0,
                )
            ),
        )
    )
    if episode_watchdog_s <= 0:
        raise RuntimeError("OSNATIVEWORLD_EPISODE_WATCHDOG_S_must_be_positive")
    cycle_start_cutoff_s = episode_watchdog_s
    minimum_runtime_s = min(
        max(0.0, cycle_start_cutoff_s - 5.0),
        float(os.environ.get("OSNATIVEWORLD_AGENT_MIN_RUNTIME_S", "75")),
    )
    idle_cycles_to_exit = int(os.environ.get("OSNATIVEWORLD_AGENT_IDLE_CYCLES", "20"))
    if idle_cycles_to_exit < 1:
        raise RuntimeError("OSNATIVEWORLD_AGENT_IDLE_CYCLES_must_be_positive")
    drain_idle_cycles = int(
        os.environ.get("OSNATIVEWORLD_AGENT_DRAIN_IDLE_CYCLES", "3")
    )
    drain_min_seconds = float(
        os.environ.get("OSNATIVEWORLD_AGENT_DRAIN_MIN_SECONDS", "3")
    )
    core_exit_drain_empty_cycles = int(
        os.environ.get("OSNATIVEWORLD_CORE_EXIT_DRAIN_EMPTY_CYCLES", "2")
    )
    if drain_idle_cycles < 1:
        raise RuntimeError("OSNATIVEWORLD_AGENT_DRAIN_IDLE_CYCLES_must_be_positive")
    if drain_min_seconds < 0:
        raise RuntimeError(
            "OSNATIVEWORLD_AGENT_DRAIN_MIN_SECONDS_must_not_be_negative"
        )
    if core_exit_drain_empty_cycles < 1:
        raise RuntimeError(
            "OSNATIVEWORLD_CORE_EXIT_DRAIN_EMPTY_CYCLES_must_be_positive"
        )

    run_dir = artifact_root / "agent" / "current_osnative"
    run_dir.mkdir(parents=True, exist_ok=True)
    db_path = run_dir / "intent_store.db"
    status_path = Path(
        os.environ.get(
            "OSNATIVEWORLD_EPISODE_STATUS_FILE",
            task_path.parent / "episode_status.json",
        )
    ).resolve()
    completion_protocol = bool(
        os.environ.get("OSNATIVEWORLD_EPISODE_STATUS_FILE", "").strip()
    ) or status_path.exists()
    progress_value = os.environ.get("OSNATIVEWORLD_AGENT_PROGRESS_FILE", "").strip()
    progress_path = Path(progress_value).resolve() if progress_value else None
    terminal_value = os.environ.get(
        "OSNATIVEWORLD_AGENT_TERMINAL_RECORD_FILE", ""
    ).strip()
    terminal_path = Path(terminal_value).resolve() if terminal_value else (
        run_dir / "activation_terminal.jsonl"
    )
    configured_step_budget = (
        task_budget.get("max_steps", 100)
        if isinstance(task_budget, Mapping)
        else 100
    )
    step_budget = _activation_step_budget(int(configured_step_budget))
    _write_progress(
        progress_path,
        {
            "task_id": task_id,
            "episode_id": episode_id,
            "status": "starting",
            "busy": True,
            "event_count": 0,
            "activation_count": 0,
            "operation_count": 0,
            "host_cycle_count": 0,
            "terminal_record_required": True,
            "terminal_event_identity_required": True,
            "terminal_record_path": str(terminal_path),
        },
    )
    root = _project_root()
    dotenv_path = Path(os.environ.get("OSNATIVEWORLD_DOTENV", root / ".env")).resolve()
    model = replace(
        ModelConfig.from_env(dotenv_path=dotenv_path, environ={}),
        max_tokens=None,
    )
    declared_effective_model = model_config_within_activation_deadline(
        model,
        deadline_ms,
    )
    budget_path = Path(
        os.environ.get(
            "OSNATIVEWORLD_BUDGET_LEDGER_FILE",
            str(run_dir / "episode_budget.json"),
        )
    ).resolve()
    budget_ledger = EpisodeBudgetLedger(
        budget_path,
        system="os_native",
        limits={
            "max_model_calls": int(configured_step_budget),
        },
        resume_existing=True,
    )
    identity = hashlib.sha256(f"{episode_id}:{task_id}".encode("utf-8")).hexdigest()[:16]
    session_id = f"benchmark_session_{identity}"
    adb = os.environ.get("OSNATIVEWORLD_ADB", "").strip() or "adb"
    workspace_package = (
        os.environ.get("OSNATIVEWORLD_DEVICE_WORKSPACE_PACKAGE", "").strip()
        or "com.termux"
    )
    public_profile_packages = _load_allowed_gui_packages()
    reset_token = f"benchmark_agent_{identity}"
    if process_generation == 1:
        _initialize_harness(adb, serial, reset_token)
    else:
        _resume_harness(adb, serial, reset_token)
    workspace_status = _require_device_workspace(
        adb=adb,
        serial=serial,
        package=workspace_package,
    )
    config = AndroidProductionConfig(
        db_path=db_path,
        dotenv_path=dotenv_path,
        primary_session_id=session_id,
        deployment_id=f"benchmark-{identity}",
        serial=serial,
        adb=adb,
        # The Android callback socket is the primary wake edge. This timeout is
        # only a lease/recovery heartbeat for daemon-style runner.run() calls;
        # the benchmark loop below waits on the socket without draining.
        poll_interval_seconds=30.0,
        step_budget=step_budget,
        deadline_ms=deadline_ms,
        max_consecutive_error_cycles=8,
        allowed_gui_packages=public_profile_packages,
        allowed_tools=tuple(sorted(OS_NATIVE_BASE_TOOLS)),
        app_capability_packs=(),
        workspace_package=workspace_package,
        model_trace_dir=run_dir / "model_trace",
    )

    runner = build_android_production_runner(
        config,
        model_config=model,
        budget_ledger=budget_ledger,
        task_time_provider=_scenario_time_provider,
    )
    formal_tool_surface = _assert_formal_os_tool_surface(
        list(runner.model_tool_schemas)
    )
    profile_manifest = _provision_personal_profile(runner.store)
    write_agent_declaration(
        declaration_path_from_env(run_dir / "experiment_agent.json"),
        system="os_native",
        model=model.public_dict(),
        prompt_manifest=prompt_manifest(),
        tool_manifest=runner.model_tool_schemas,
        poll_interval_seconds=None,
        runtime={
            "agent": "current_osnative.v2",
            "model_config_source": "explicit_dotenv_file",
            "activation": "android_callback+durable_core_event",
            "memory": "core_checkpoint+public_history+recent_event_history",
            "loop": "structured_tool.v1",
            "device_workspace": {
                "package": workspace_package,
                "identity": "android_app_uid",
                "host_or_adb_shell_exposed": False,
                "preflight_ready": True,
                "capabilities": workspace_status["capabilities"],
            },
            "tool_surface": formal_tool_surface,
            "runtime_support": [
                "android_callback_wake",
                "durable_event_cursor_ack",
                "activation_terminal_exit_drain",
                "intent_scoped_guard",
                "durable_natural_language_checkpoint",
            ],
            "effective_transport_timeout_seconds": (
                declared_effective_model.timeout_seconds
            ),
            "effective_transport_max_retries": (
                declared_effective_model.max_retries
            ),
            "personal_profile": profile_manifest,
            "terminal_exit_drain_empty_cycles": core_exit_drain_empty_cycles,
        },
    )
    started = time.monotonic()
    reports: list[dict[str, Any]] = []
    host_cycle_count = 0
    idle_cycles = 0
    total_errors = 0
    schedule_complete_seen_at: float | None = None
    hard_runtime_s = max(5.0, episode_watchdog_s)
    wake_check_seconds = float(
        os.environ.get("OSNATIVEWORLD_AGENT_WAKE_CHECK_SECONDS", "0.5")
    )
    recovery_heartbeat_seconds = float(
        os.environ.get("OSNATIVEWORLD_AGENT_RECOVERY_HEARTBEAT_SECONDS", "30")
    )
    if wake_check_seconds <= 0:
        raise RuntimeError("OSNATIVEWORLD_AGENT_WAKE_CHECK_SECONDS_must_be_positive")
    if recovery_heartbeat_seconds <= 0:
        raise RuntimeError(
            "OSNATIVEWORLD_AGENT_RECOVERY_HEARTBEAT_SECONDS_must_be_positive"
        )
    cycle_requested = True
    exit_drain_pending = False
    exit_drain_empty_cycle_count = 0
    last_cycle_at = started
    try:
        if process_generation == 1:
            _normalize_foreground_to_home(adb, serial)
        # Bind the empty Core database to the exact Android provider epoch
        # before admitting the public benchmark instruction. This preserves
        # the production fail-closed rule against replaying unbound Core state.
        runner.start()
        SessionIngress(runner.store).ingest_user_instruction(
            session_id=session_id,
            message_id=f"benchmark_instruction_{identity}",
            text=str(task["instruction"]),
            source="benchmark.public_task",
            agent_notes={
                # Task semantics remain natural language.  Benchmark-only SKU,
                # policy, profile, and capability labels never enter the
                # model-visible task memory.
                "summary": str(task["instruction"]),
            },
            mode=TaskMode.STEWARDED,
        )
        while time.monotonic() - started < hard_runtime_s:
            # The episode orchestrator writes schedule_complete only after its
            # final agent window has observed the expected event/ACK watermark.
            # Do not start another ADB/provider poll after that fence: an
            # empty provider read can block independently of the bounded model
            # deadline and prevent clean process exit.  The final window is
            # the drain barrier; this short grace period lets the last progress
            # write become durable before shutdown.
            if _episode_status(status_path) == "schedule_complete":
                if schedule_complete_seen_at is None:
                    schedule_complete_seen_at = time.monotonic()
                if time.monotonic() - schedule_complete_seen_at >= drain_min_seconds:
                    break
                time.sleep(0.1)
                continue
            if not cycle_requested:
                woke = runner.wait_for_wakeup(wake_check_seconds)
                if woke:
                    cycle_requested = True
                elif time.monotonic() - last_cycle_at >= recovery_heartbeat_seconds:
                    # Cursor-lease renewal and crash-recovery sweep. This is a
                    # low-frequency safety heartbeat, not model/event polling.
                    cycle_requested = True
                else:
                    idle_cycles += 1
                    if (
                        not completion_protocol
                        and time.monotonic() - started >= minimum_runtime_s
                        and idle_cycles >= idle_cycles_to_exit
                    ):
                        break
                    continue
            current_events = runner.store.list_events(session_id)
            current_runs = runner.store.list_run_results(session_id)
            settled_activation_count = len(_settled_activation_ordinals(current_runs))
            current_operations = runner.store.list_operations(session_id)
            current_commits = runner.store.list_activation_commits(session_id)
            try:
                current_cursor = runner.store.get_event_cursor(
                    session_id,
                    config.core_cursor_id,
                )
            except KeyError:
                current_cursor = {"ack_through": 0, "delivered_through": 0}
            _write_progress(
                progress_path,
                {
                    "task_id": task_id,
                    "episode_id": episode_id,
                    "status": "running",
                    "busy": True,
                    "event_count": len(current_events),
                    "activation_count": settled_activation_count,
                    "activation_attempt_count": len(current_runs),
                    "ack_through": int(current_cursor["ack_through"]),
                    "delivered_through": int(current_cursor["delivered_through"]),
                    "operation_count": len(current_operations),
                    "host_cycle_count": host_cycle_count,
                    "terminal_record_required": True,
                    "terminal_event_identity_required": True,
                    "terminal_record_path": str(terminal_path),
                },
            )
            report = runner.run(max_cycles=1)
            last_cycle_at = time.monotonic()
            host_cycle_count += report.cycles
            rendered = {
                "cycles": report.cycles,
                "ingress_items": report.ingress_items,
                "activations": report.activations,
                "idle_activation_polls": report.idle_activation_polls,
                "error_count": report.error_count,
                "terminal_reason": report.terminal_reason,
            }
            if report.ingress_items or report.activations or report.error_count:
                reports.append(rendered)
            total_errors += report.error_count
            if report.ingress_items or report.activations:
                idle_cycles = 0
            else:
                idle_cycles += 1
            current_events = runner.store.list_events(session_id)
            current_runs = runner.store.list_run_results(session_id)
            settled_activation_count = len(_settled_activation_ordinals(current_runs))
            current_operations = runner.store.list_operations(session_id)
            current_cursor = runner.store.get_event_cursor(
                session_id,
                config.core_cursor_id,
            )
            if report.activations:
                exit_drain_pending = True
                exit_drain_empty_cycle_count = 0
            elif (
                exit_drain_pending
                and report.ingress_items == 0
                and int(current_cursor["delivered_through"])
                <= int(current_cursor["ack_through"])
            ):
                exit_drain_empty_cycle_count += 1
                if exit_drain_empty_cycle_count >= core_exit_drain_empty_cycles:
                    runner.store.mark_activation_exit_drain_complete(
                        session_id,
                        event_ack_through=int(current_cursor["ack_through"]),
                        event_delivered_through=int(current_cursor["delivered_through"]),
                    )
                    exit_drain_pending = False
            elif exit_drain_pending:
                exit_drain_empty_cycle_count = 0
            current_commits = runner.store.list_activation_commits(session_id)
            activation_snapshots = {
                str(run.get("activation_id", "")): snapshot
                for run in current_runs
                if (
                    (snapshot := runner.store.load_snapshot(
                        session_id,
                        str(run.get("activation_id", "")),
                    ))
                    is not None
                )
            }
            _publish_missing_terminal_records(
                terminal_path,
                task_id=task_id,
                episode_id=episode_id,
                session_id=session_id,
                run_results=current_runs,
                operations=current_operations,
                activation_commits=current_commits,
                event_count=len(current_events),
                activation_snapshots=activation_snapshots,
            )
            # A successful activation is not evaluator-terminal until a later
            # bounded ingress cycle observes no queued causal App/OS effect.
            # This is the real exit drain that backs the Core terminal ledger.
            cycle_requested = (
                int(current_cursor["delivered_through"])
                > int(current_cursor["ack_through"])
            ) or exit_drain_pending
            schedule_status = _episode_status(status_path)
            _write_progress(
                progress_path,
                {
                    "task_id": task_id,
                    "episode_id": episode_id,
                    "status": (
                        "draining" if schedule_status == "schedule_complete" else "running"
                    ),
                    "busy": False,
                    "event_count": len(current_events),
                    "activation_count": settled_activation_count,
                    "activation_attempt_count": len(current_runs),
                    "ack_through": int(current_cursor["ack_through"]),
                    "delivered_through": int(current_cursor["delivered_through"]),
                    "operation_count": len(current_operations),
                    "host_cycle_count": host_cycle_count,
                    "terminal_record_required": True,
                    "terminal_event_identity_required": True,
                    "terminal_record_path": str(terminal_path),
                    "last_cycle": rendered,
                },
            )
            if schedule_status == "schedule_complete":
                if schedule_complete_seen_at is None:
                    schedule_complete_seen_at = time.monotonic()
                    idle_cycles = 0
                if (
                    time.monotonic() - schedule_complete_seen_at >= drain_min_seconds
                    and idle_cycles >= drain_idle_cycles
                ):
                    break
                if not report.ingress_items and not report.activations:
                    time.sleep(0.1)
                continue
            if (
                not completion_protocol
                and time.monotonic() - started >= minimum_runtime_s
                and idle_cycles >= idle_cycles_to_exit
            ):
                break
            # Idle waiting happens on Android's callback socket at the top of
            # the loop. No Provider drain is issued merely to discover silence.

        intents = runner.store.list_intents(session_id, include_closed=True)
        events = runner.store.list_events(session_id)
        run_results = runner.store.list_run_results(session_id)
        settled_activation_count = len(_settled_activation_ordinals(run_results))
        operations = runner.store.list_operations(session_id)
        final_cursor = runner.store.get_event_cursor(
            session_id,
            config.core_cursor_id,
        )
        final_episode_status = _episode_status(status_path)
        episode_watchdog_exhausted = (
            final_episode_status != "schedule_complete"
            and time.monotonic() - started >= hard_runtime_s
        )
        summary = {
            "schema_version": 1,
            "ok": total_errors == 0 and not episode_watchdog_exhausted,
            "task_id": task_id,
            "episode_id": episode_id,
            "serial": serial,
            "duration_s": round(time.monotonic() - started, 3),
            "model": model.public_dict(),
            "session_id": session_id,
            "intent_ids": [item.intent_id for item in intents],
            "event_types": [item.event_type for item in events],
            "activation_count": settled_activation_count,
            "activation_attempt_count": len(run_results),
            "failed_activation_attempt_count": sum(
                1 for item in run_results if item["status"] == "failed"
            ),
            "activation_statuses": [item["status"] for item in run_results],
            "activation_decisions": [item["decision"] for item in run_results],
            "operation_count": len(operations),
            "operation_tools": [item.tool_name for item in operations],
            "host_cycle_count": host_cycle_count,
            "host_error_count": total_errors,
            "idle_cycles_at_exit": idle_cycles,
            "episode_signal_status": final_episode_status,
            "episode_watchdog_exhausted": episode_watchdog_exhausted,
            "model_deadline_ms": deadline_ms,
            "cycle_start_cutoff_s": cycle_start_cutoff_s,
            "reports": reports,
            "model_trace_dir": str((run_dir / "model_trace").resolve()),
            "activation_transport": "android_callback_socket",
            "wake_signal_count": sum(
                1
                for item in getattr(runner._wake_source, "audit_log", ())
                if item.get("event") == "wake"
            ),
            "recovery_heartbeat_seconds": recovery_heartbeat_seconds,
            "activation_watchdog_s": activation_watchdog_s,
            "activation_shutdown_grace_s": shutdown_grace_s,
            "episode_watchdog_s": episode_watchdog_s,
            "terminal_record_path": str(terminal_path),
            "budget_ledger_path": str(budget_path),
            "activation_step_budget": step_budget,
            "episode_model_call_budget": int(configured_step_budget),
            "core_exit_drain_empty_cycles": core_exit_drain_empty_cycles,
        }
        (run_dir / "summary.json").write_text(
            json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        _write_progress(
            progress_path,
            {
                "task_id": task_id,
                "episode_id": episode_id,
                "status": "complete",
                "busy": False,
                "event_count": len(events),
                "activation_count": settled_activation_count,
                "activation_attempt_count": len(run_results),
                "ack_through": int(final_cursor["ack_through"]),
                "delivered_through": int(final_cursor["delivered_through"]),
                "operation_count": len(operations),
                "host_cycle_count": host_cycle_count,
                "terminal_record_required": True,
                "terminal_event_identity_required": True,
                "terminal_record_path": str(terminal_path),
            },
        )
        print(json.dumps(summary, ensure_ascii=False, sort_keys=True), flush=True)
        return 0 if summary["ok"] else 1
    finally:
        budget_ledger.finish()
        runner.close()


if __name__ == "__main__":
    raise SystemExit(main())
