from __future__ import annotations

import copy
import hashlib
import importlib
import json
import math
import os
import subprocess
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_app_registry import is_public_catalog_app
from osnativeworld.model_config import ModelConfig

from .dynamic_world import (
    AndroidWorldMutationAdapter,
    DynamicMobileWorldRunner,
    StatePredicate,
    WorldStatus,
    _MISSING,
)
from .experiment import (
    build_experiment_manifest,
    collect_avd_identity,
    collect_catalog_identity,
    collect_installed_apk_hashes,
    collect_source_identity,
    read_agent_declaration,
    resolve_formal_agent_preset,
    validate_agent_declaration,
)
from .metrics import aggregate_episode
from .scenario_clock import write_scenario_clock
from .task_spec import ScheduleStep, TaskSpec
from .user_simulator import (
    AndroidUserSimulator,
    LLMUserAgent,
    USER_AGENT_LEGACY_FUNCTION_CALL_COMPATIBILITY,
    USER_AGENT_PROMPT_VERSION,
    USER_AGENT_PROTOCOL_REPAIR_ATTEMPTS,
    USER_AGENT_PROTOCOL_REPAIR_MODE,
    USER_AGENT_TOOL_CONTRACT,
    load_user_agent_model_config,
    load_user_agent_fallback_model_config,
    user_agent_identity,
)
from .world_catalog import MobileWorldCatalog, WorldCatalogError


@dataclass(frozen=True)
class AgentProcessResult:
    command: tuple[str, ...]
    started: bool
    exit_code: int | None
    timed_out: bool
    duration_s: float
    stdout_path: str | None
    stderr_path: str | None
    launch_error: str | None = None
    evaluator_terminated: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "command": list(self.command),
            "started": self.started,
            "exit_code": self.exit_code,
            "timed_out": self.timed_out,
            "duration_s": round(self.duration_s, 3),
            "stdout_path": self.stdout_path,
            "stderr_path": self.stderr_path,
            "launch_error": self.launch_error,
            "evaluator_terminated": self.evaluator_terminated,
        }


def create_world_adapter(
    catalog: MobileWorldCatalog,
    adapter_id: str,
    *,
    manifest: Any,
    serial: str,
    adb_path: str | None = None,
) -> AndroidWorldMutationAdapter:
    descriptor = catalog.world_adapter(adapter_id)
    module = importlib.import_module(str(descriptor["module"]))
    factory = getattr(module, "create_adapter", None)
    if not callable(factory):
        raise WorldCatalogError(
            f"world adapter module has no create_adapter(): {descriptor['module']}"
        )
    adapter = factory(manifest, serial=serial, adb_path=adb_path)
    if not isinstance(adapter, AndroidWorldMutationAdapter):
        raise WorldCatalogError(f"adapter factory returned an invalid object: {adapter_id}")
    return adapter


def _normalize_benchmark_device_timezone(
    *,
    adb: str,
    serial: str,
    timezone_id: str = "UTC",
) -> dict[str, Any]:
    """Normalize local formatting without changing Android wall-clock time."""

    if timezone_id != "UTC":
        raise ValueError("benchmark_device_timezone_must_be_UTC")

    def run(*arguments: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [adb, "-s", serial, *arguments],
            capture_output=True,
            text=True,
            check=False,
            timeout=10,
        )

    before_result = run("shell", "getprop", "persist.sys.timezone")
    before = before_result.stdout.strip() if before_result.returncode == 0 else None
    set_result = run("shell", "cmd", "alarm", "set-timezone", timezone_id)
    after_result = run("shell", "getprop", "persist.sys.timezone")
    after = after_result.stdout.strip() if after_result.returncode == 0 else None
    if set_result.returncode != 0 or after != timezone_id:
        detail = (set_result.stderr or set_result.stdout).strip()[:300]
        raise RuntimeError(
            "benchmark_device_timezone_normalization_failed:"
            f"before={before!r}:after={after!r}:detail={detail!r}"
        )
    return {
        "timezone_id": timezone_id,
        "previous_timezone_id": before,
        "wall_clock_changed": False,
    }


def _public_profile_packages(
    catalog: MobileWorldCatalog,
    task: TaskSpec,
) -> tuple[str, ...]:
    """Return the fixed public App universe of the task's phone profile.

    ``TaskSpec.required_apps`` remains private dependency/preflight metadata.
    It deliberately does not participate in this runtime execution scope: two
    tasks on the same declared phone profile receive the same public Apps, and
    the Agent may navigate to a wrong public App and recover naturally.
    """

    profile = catalog.profile(task.profile)
    packages = tuple(dict.fromkeys(
        str(descriptor["package"])
        for app_id in profile.app_ids
        for descriptor in (catalog.app(app_id),)
        if is_public_catalog_app(descriptor)
    ))
    if not packages:
        raise WorldCatalogError(
            f"profile has no public executable Apps: {profile.name}"
        )
    return packages


def _profile_apk_packages(
    catalog: MobileWorldCatalog,
    task: TaskSpec,
) -> tuple[str, ...]:
    """Return every APK package installed by the task's fixed phone profile.

    This provenance set is deliberately broader than the model-visible public
    App surface: infrastructure such as Harness is part of the frozen device
    release and must therefore be hashed, even though the Agent cannot select
    it as an ordinary App.  Per-task ``required_apps`` must not change this
    release identity.
    """

    profile = catalog.profile(task.profile)
    return tuple(dict.fromkeys(
        str(catalog.app(app_id)["package"])
        for app_id in profile.app_ids
    ))


def _resolve_adb_binary(explicit: str | None = None) -> str:
    """Resolve one Android transport path for both evaluator and Agent.

    The evaluator adapters already understand ``ANDROID_SDK_ROOT`` and
    ``ANDROID_HOME``.  Resolve the same path before launching the external
    Agent so a formal run cannot reset the world successfully and then fail
    only because the Agent subprocess falls back to a missing bare ``adb``.
    """

    candidate = (explicit or "").strip()
    if candidate:
        return candidate
    candidate = os.environ.get("OSNATIVEWORLD_ADB", "").strip()
    if candidate:
        return candidate
    for sdk_name in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        sdk = os.environ.get(sdk_name, "").strip()
        if not sdk:
            continue
        sdk_adb = Path(sdk) / "platform-tools" / "adb"
        if sdk_adb.exists():
            return str(sdk_adb)
    return "adb"


class EpisodeOrchestrator:
    """Run one longitudinal Android episode around any external Agent process."""

    def __init__(
        self,
        catalog: MobileWorldCatalog,
        task: TaskSpec,
        *,
        serial: str,
        artifact_dir: str | Path,
        adb_path: str | None = None,
        avd_snapshot: str | None = None,
    ) -> None:
        self.catalog = catalog
        self.task = task
        self.serial = serial
        self.adb_path = adb_path
        self.avd_snapshot = avd_snapshot
        self.artifact_dir = Path(artifact_dir).resolve()
        self.public_dir = self.artifact_dir / "public"
        self.evaluator_dir = self.artifact_dir / "evaluator"
        self.agent_dir = self.artifact_dir / "agent"
        self.world_dir = self.evaluator_dir / "world"
        self.manifest = task.load_scenario()
        self.adapter = create_world_adapter(
            catalog,
            task.adapter_id,
            manifest=self.manifest,
            serial=serial,
            adb_path=adb_path,
        )
        self.runner = DynamicMobileWorldRunner(
            self.manifest,
            self.adapter,
            artifact_dir=self.world_dir,
        )
        self._schedule_results: list[dict[str, Any]] = []
        self._agent_progress_path = self.agent_dir / "progress.json"
        self._terminal_record_path = self.agent_dir / "activation_terminal.jsonl"
        self._agent_declaration_path = self.agent_dir / "experiment_agent.json"
        self._budget_ledger_path = self.agent_dir / "episode_budget.json"
        self._world_mutation_barrier_path = (
            self.agent_dir / "world_mutation_barrier.json"
        )
        self._periodic_poll_gate_path = self.agent_dir / "periodic_poll_gate.json"
        self._scenario_clock_path = self.public_dir / "scenario_clock.json"
        self._world_mutation_barrier_generation = 0
        self._periodic_poll_gate_generation = 0
        self._periodic_poll_logical_elapsed_s = 0.0
        self._periodic_poll_permitted_count = 1
        self._periodic_poll_gate_enabled = False
        self._periodic_poll_interval_s = 300.0
        self._gui_poll_interval_adopted = False
        self._settled_activation_count = 0
        self._settled_poll_count = 0
        self._settled_public_event_count = 0
        self._last_settled_terminal: Mapping[str, Any] | None = None
        self._llm_user_agent: LLMUserAgent | None = None
        self._llm_user_agent_config: ModelConfig | None = None
        self._llm_user_agent_fallback_config: ModelConfig | None = None
        self._user_simulator_identity_cache: dict[str, Any] | None = None

    def run(
        self,
        *,
        agent_command: Sequence[str] | None = None,
        agent_preset: str | None = None,
    ) -> Mapping[str, Any]:
        if agent_preset and agent_command:
            raise ValueError("agent_preset_and_agent_command_are_mutually_exclusive")
        if agent_preset:
            agent_execution = resolve_formal_agent_preset(agent_preset)
            if agent_preset in {"gui_polling", "mobileclaw"}:
                agent_execution["expected_default_poll_interval_seconds"] = float(
                    os.environ.get(
                        "OSNATIVEWORLD_GUI_DEFAULT_POLL_INTERVAL_S",
                        os.environ.get("OSNATIVEWORLD_GUI_POLL_INTERVAL_S", "300"),
                    )
                )
            else:
                agent_execution["expected_poll_interval_seconds"] = None
        elif agent_command:
            agent_execution = {
                "mode": "external_development",
                "preset": None,
                "trust": "untrusted",
                "command": list(agent_command),
                "expected_system": None,
                "expected_runtime": {},
            }
        else:
            agent_execution = {
                "mode": "evaluator_only",
                "preset": None,
                "trust": "evaluator_owned",
                "command": [],
                "expected_system": None,
                "expected_runtime": {},
            }
        resolved_agent_command = tuple(agent_execution["command"])
        self.public_dir.mkdir(parents=True, exist_ok=True)
        self.evaluator_dir.mkdir(parents=True, exist_ok=True)
        self.agent_dir.mkdir(parents=True, exist_ok=True)
        self._agent_progress_path.unlink(missing_ok=True)
        self._terminal_record_path.unlink(missing_ok=True)
        self._agent_declaration_path.unlink(missing_ok=True)
        self._budget_ledger_path.unlink(missing_ok=True)
        self._world_mutation_barrier_path.unlink(missing_ok=True)
        self._periodic_poll_gate_path.unlink(missing_ok=True)
        self._world_mutation_barrier_generation = 0
        self._periodic_poll_gate_generation = 0
        self._periodic_poll_logical_elapsed_s = 0.0
        self._periodic_poll_permitted_count = 1
        self._gui_poll_interval_adopted = False
        self._periodic_poll_gate_enabled = agent_execution.get(
            "expected_system"
        ) in {"gui_polling", "mobileclaw"}
        self._settled_activation_count = 0
        self._settled_poll_count = 0
        self._settled_public_event_count = 0
        self._last_settled_terminal = None
        self._write_json(self.public_dir / "task.json", self.task.public_payload())
        write_scenario_clock(
            self._scenario_clock_path,
            self.manifest.start_time_ms,
        )
        run_started_at = datetime.now(timezone.utc)
        run_started_monotonic = time.monotonic()
        adb_binary = _resolve_adb_binary(self.adb_path)
        device_timezone_contract: Mapping[str, Any] = {
            "timezone_id": "UTC",
            "previous_timezone_id": None,
            "wall_clock_changed": False,
            "normalization": "not_applicable",
        }
        if (
            self.serial.startswith("emulator-")
            and self.serial.removeprefix("emulator-").isdigit()
        ):
            device_timezone_contract = {
                **_normalize_benchmark_device_timezone(
                    adb=adb_binary,
                    serial=self.serial,
                ),
                "normalization": "adb_alarm_timezone_before_world_reset",
            }
        public_profile_packages = _public_profile_packages(self.catalog, self.task)
        profile_apk_packages = _profile_apk_packages(self.catalog, self.task)
        apk_hashes = collect_installed_apk_hashes(
            adb=adb_binary,
            serial=self.serial,
            packages=profile_apk_packages,
        )
        avd_identity = collect_avd_identity(
            adb=adb_binary,
            serial=self.serial,
            snapshot_name=self.avd_snapshot,
        )
        repository_root = Path(__file__).resolve().parents[3]
        adapter_descriptor = self.catalog.world_adapter(self.task.adapter_id)
        source_identity = collect_source_identity(
            repository_root=repository_root,
            world_adapter_module=str(adapter_descriptor["module"]),
        )
        catalog_identity = collect_catalog_identity(
            self.catalog.source_path,
            catalog_id=str(self.catalog.raw.get("catalog_id") or "") or None,
            repository_root=repository_root,
        )
        episode_status_path = self.public_dir / "episode_status.json"
        self._write_json(
            episode_status_path,
            {
                "schema_version": 1,
                "task_id": self.task.task_id,
                "episode_id": self.manifest.episode_id,
                "status": "running",
                "updated_at": run_started_at.isoformat(),
            },
        )
        self._write_json(
            self.evaluator_dir / "run_manifest.json",
            {
                "schema_version": 1,
                "task_id": self.task.task_id,
                "scenario_id": self.manifest.scenario_id,
                "episode_id": self.manifest.episode_id,
                "profile": self.task.profile,
                "adapter_id": self.task.adapter_id,
                "serial": self.serial,
                "started_at": run_started_at.isoformat(),
                "agent_command": list(resolved_agent_command),
                "agent_execution": {
                    "mode": agent_execution["mode"],
                    "preset": agent_execution["preset"],
                    "trust": agent_execution["trust"],
                    "expected_system": agent_execution["expected_system"],
                    "expected_runtime": dict(agent_execution["expected_runtime"]),
                    "expected_poll_interval_seconds": agent_execution.get(
                        "expected_poll_interval_seconds"
                    ),
                    "expected_default_poll_interval_seconds": agent_execution.get(
                        "expected_default_poll_interval_seconds"
                    ),
                },
                "task_source": str(self.task.source_path),
                "benchmark_status": self.task.benchmark_status,
                "task_annotations": self.task.annotations.to_dict(),
                "task_tags": sorted(self.task.tags),
                "user_simulator": self._user_simulator_task_manifest(),
                "periodic_poll_opportunity_gaps": list(
                    self.task.periodic_poll_opportunity_gaps(
                        poll_interval_s=float(
                            agent_execution.get(
                                "expected_default_poll_interval_seconds"
                            )
                            or agent_execution.get("expected_poll_interval_seconds")
                            or 300.0
                        )
                    )
                ),
                "scenario_source": str(self.task.scenario_path),
                "task_time_contract": {
                    "clock_kind": "scenario_logical_time",
                    "start_time_ms": self.manifest.start_time_ms,
                    "timezone_id": "UTC",
                    "public_clock_file": str(self._scenario_clock_path),
                    "device_wall_clock_is_task_time": False,
                },
                "device_timezone_contract": dict(device_timezone_contract),
                "task_hash": hashlib.sha256(
                    self.task.source_path.read_bytes()
                ).hexdigest(),
                "scenario_hash": hashlib.sha256(
                    self.task.scenario_path.read_bytes()
                ).hexdigest(),
                "avd_snapshot": avd_identity,
                "apk_hashes": apk_hashes,
                "source_identity": source_identity,
                "catalog_identity": catalog_identity,
            },
        )

        process: subprocess.Popen[Any] | None = None
        stdout_handle: Any = None
        stderr_handle: Any = None
        agent_env: dict[str, str] | None = None
        process_generation = 0
        process_segments: list[dict[str, Any]] = []
        agent_start = time.monotonic()
        launch_error: str | None = None
        timed_out = False
        evaluator_terminated = False
        world_error: str | None = None
        activation_watchdog_s = min(
            900.0,
            float(
                os.environ.get(
                    "OSNATIVEWORLD_ACTIVATION_WATCHDOG_S",
                    os.environ.get("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S", "900"),
                )
            ),
        )
        if activation_watchdog_s <= 0:
            raise ValueError("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S_must_be_positive")
        agent_window_count = sum(
            1 for item in self.task.schedule if item.kind == "agent_window"
        )
        agent_restart_count = sum(
            1 for item in self.task.schedule if item.kind == "restart_agent"
        )
        logical_poll_interval_s = float(
            os.environ.get(
                "OSNATIVEWORLD_GUI_DEFAULT_POLL_INTERVAL_S",
                os.environ.get("OSNATIVEWORLD_GUI_POLL_INTERVAL_S", "300"),
            )
        )
        if logical_poll_interval_s <= 0:
            raise ValueError(
                "OSNATIVEWORLD_GUI_DEFAULT_POLL_INTERVAL_S_must_be_positive"
            )
        self._periodic_poll_interval_s = logical_poll_interval_s
        if self._periodic_poll_gate_enabled:
            self._write_periodic_poll_gate()
        idle_poll_count = sum(
            math.ceil(float(item.duration_s or 0.0) / logical_poll_interval_s)
            for item in self.task.schedule
            if item.kind == "idle_horizon"
        )
        episode_watchdog_s = float(
            os.environ.get(
                "OSNATIVEWORLD_EPISODE_WATCHDOG_S",
                str(
                    max(
                        float(self.task.agent_budget.timeout_s),
                        max(900.0, activation_watchdog_s)
                        * max(
                            1,
                            agent_window_count
                            + idle_poll_count
                            + agent_restart_count,
                        )
                        + 60.0,
                    )
                ),
            )
        )
        if episode_watchdog_s <= 0:
            raise ValueError("OSNATIVEWORLD_EPISODE_WATCHDOG_S_must_be_positive")
        episode_shutdown_grace_s = float(
            os.environ.get("OSNATIVEWORLD_EPISODE_SHUTDOWN_GRACE_S", "30")
        )
        if episode_shutdown_grace_s < 0:
            raise ValueError(
                "OSNATIVEWORLD_EPISODE_SHUTDOWN_GRACE_S_must_not_be_negative"
            )
        episode_deadline = run_started_monotonic + episode_watchdog_s
        try:
            self.runner.start()
            self._write_json(
                self.world_dir / "canonical_initial_state.json",
                self.adapter.snapshot(),
            )
            if resolved_agent_command:
                stdout_path = self.agent_dir / "stdout.txt"
                stderr_path = self.agent_dir / "stderr.txt"
                stdout_handle = stdout_path.open("w", encoding="utf-8")
                stderr_handle = stderr_path.open("w", encoding="utf-8")
                agent_env = dict(os.environ)
                process_generation = 1
                agent_env.update(
                    {
                        "ADB_SERIAL": self.serial,
                        "OSNATIVEWORLD_TASK_FILE": str(self.public_dir / "task.json"),
                        # Legacy variable name; its value is the fixed public
                        # App universe of the declared phone profile, shared by
                        # both treatments. TaskSpec.required_apps is dependency
                        # metadata only and never changes this runtime surface.
                        "OSNATIVEWORLD_ALLOWED_GUI_PACKAGES_JSON": json.dumps(
                            public_profile_packages,
                            ensure_ascii=True,
                            separators=(",", ":"),
                        ),
                        "OSNATIVEWORLD_ARTIFACT_DIR": str(self.artifact_dir),
                        "OSNATIVEWORLD_EPISODE_ID": self.manifest.episode_id,
                        "OSNATIVEWORLD_SCENARIO_CLOCK_FILE": str(
                            self._scenario_clock_path
                        ),
                        "OSNATIVEWORLD_EPISODE_STATUS_FILE": str(episode_status_path),
                        "OSNATIVEWORLD_AGENT_PROGRESS_FILE": str(
                            self._agent_progress_path
                        ),
                        "OSNATIVEWORLD_AGENT_TERMINAL_RECORD_FILE": str(
                            self._terminal_record_path
                        ),
                        "OSNATIVEWORLD_EXPERIMENT_DECLARATION_FILE": str(
                            self._agent_declaration_path
                        ),
                        "OSNATIVEWORLD_BUDGET_LEDGER_FILE": str(
                            self._budget_ledger_path
                        ),
                        # Evaluator-private serialization fence. The GUI
                        # process can pause its timer around an atomic world
                        # mutation, but neither the file nor its contents are
                        # included in model context.
                        "OSNATIVEWORLD_WORLD_MUTATION_BARRIER_FILE": str(
                            self._world_mutation_barrier_path
                        ),
                        "OSNATIVEWORLD_ACTIVATION_WATCHDOG_S": str(
                            activation_watchdog_s
                        ),
                        "OSNATIVEWORLD_EPISODE_WATCHDOG_S": str(
                            episode_watchdog_s
                        ),
                        "OSNATIVEWORLD_AGENT_PROCESS_GENERATION": str(
                            process_generation
                        ),
                    }
                )
                if self._periodic_poll_gate_enabled:
                    agent_env["OSNATIVEWORLD_GUI_POLL_GATE_FILE"] = str(
                        self._periodic_poll_gate_path
                    )
                # The evaluator adapter and the external Agent must use the
                # same Android transport binary.  This is a run-level setting,
                # not evaluator-only configuration.
                agent_env["OSNATIVEWORLD_ADB"] = adb_binary
                try:
                    process = subprocess.Popen(
                        list(resolved_agent_command),
                        stdout=stdout_handle,
                        stderr=stderr_handle,
                        env=agent_env,
                        cwd=self.artifact_dir,
                    )
                    process_segments.append(
                        {
                            "generation": process_generation,
                            "pid": process.pid,
                            "started_at": datetime.now(timezone.utc).isoformat(),
                            "exit_code": None,
                            "exit_reason": None,
                        }
                    )
                except OSError as exc:
                    launch_error = f"{type(exc).__name__}: {exc}"

            for step in self.task.schedule:
                if time.monotonic() >= episode_deadline:
                    timed_out = True
                    world_error = "episode_watchdog_exceeded"
                    if process is not None and process.poll() is None:
                        self._terminate_process(process)
                    break
                if step.kind == "restart_agent":
                    (
                        process,
                        process_generation,
                        restart_record,
                        restart_error,
                    ) = self._restart_agent_process(
                        step,
                        process=process,
                        command=resolved_agent_command,
                        env=agent_env,
                        stdout_handle=stdout_handle,
                        stderr_handle=stderr_handle,
                        process_generation=process_generation,
                        process_segments=process_segments,
                        episode_deadline=episode_deadline,
                    )
                    self._schedule_results.append(restart_record)
                    if restart_error is not None:
                        world_error = restart_error
                        if restart_error.startswith("agent_restart_launch_failed:"):
                            launch_error = restart_error.removeprefix(
                                "agent_restart_launch_failed:"
                            )
                        break
                    continue
                stop_episode = self._execute_step(
                    step,
                    process=process,
                    episode_deadline=episode_deadline,
                )
                if stop_episode:
                    last_step = self._schedule_results[-1]
                    if last_step.get("barrier_timeout"):
                        timed_out = True
                    elif last_step.get("terminal_unsettled"):
                        world_error = "activation_terminal_unsettled"
                    elif last_step.get("terminal_record_missing"):
                        world_error = "activation_terminal_missing"
                    elif last_step.get("model_precondition_failed"):
                        world_error = "model_precondition_failed"
                    else:
                        world_error = "activation_barrier_failed"
                    break
            if (
                world_error is None
                and not timed_out
                and process is not None
                and process.poll() is None
            ):
                exit_drain_error = self._wait_episode_exit_drain(
                    process=process,
                    episode_deadline=episode_deadline,
                )
                if exit_drain_error is not None:
                    world_error = exit_drain_error
                    if exit_drain_error == "episode_exit_drain_timeout":
                        timed_out = True
        except Exception as exc:
            world_error = f"{type(exc).__name__}: {exc}"
        finally:
            self._write_json(
                episode_status_path,
                {
                    "schema_version": 1,
                    "task_id": self.task.task_id,
                    "episode_id": self.manifest.episode_id,
                    "status": "schedule_complete",
                    "world_status": self.runner.status.value,
                    "updated_at": datetime.now(timezone.utc).isoformat(),
                },
            )
            if process is not None and process.poll() is None:
                remaining = max(
                    0.0,
                    min(
                        episode_deadline - time.monotonic(),
                        episode_shutdown_grace_s,
                    ),
                )
                try:
                    process.wait(timeout=remaining)
                except subprocess.TimeoutExpired:
                    if world_error is None and not timed_out:
                        timed_out = True
                    else:
                        evaluator_terminated = True
                    self._terminate_process(process)
            if process is not None and process_segments:
                process_segments[-1]["exit_code"] = process.returncode
                if process_segments[-1].get("exit_reason") is None:
                    process_segments[-1]["exit_reason"] = (
                        "episode_complete"
                        if process.returncode == 0
                        else "episode_shutdown"
                    )
            if stdout_handle is not None:
                stdout_handle.close()
            if stderr_handle is not None:
                stderr_handle.close()

        agent_result = AgentProcessResult(
            command=resolved_agent_command,
            started=bool(process_segments),
            exit_code=process.returncode if process is not None else None,
            timed_out=timed_out,
            duration_s=(
                time.monotonic() - agent_start if process_segments else 0.0
            ),
            stdout_path=(
                str(self.agent_dir / "stdout.txt") if process_segments else None
            ),
            stderr_path=(
                str(self.agent_dir / "stderr.txt") if process_segments else None
            ),
            launch_error=launch_error,
            evaluator_terminated=evaluator_terminated,
        )
        outcome = self._evaluate_outcome(world_error=world_error)
        try:
            world_status = self.runner.evaluator_status()
        except Exception as exc:
            # A final Android snapshot is diagnostic, not a reason to lose the
            # entire episode artifact.  In particular, an emulator/ADB
            # reconnect can happen after the schedule and Agent have already
            # terminated.  Preserve the public runner state, classify the run
            # as an environment failure, and still emit evaluator/result.json.
            status_error = (
                f"evaluator_status_failed:{type(exc).__name__}:{exc}"
            )
            world_error = world_error or status_error
            outcome = {
                **outcome,
                "passed": False,
                "world_error": world_error,
            }
            world_status = {
                **self.runner.public_status(),
                "scenario_id": self.manifest.scenario_id,
                "state_hash": None,
                "status_error": status_error,
            }
        declaration = read_agent_declaration(self._agent_declaration_path)
        if agent_execution["mode"] == "formal_preset":
            validation_kwargs: dict[str, Any] = {
                "required": True,
                "expected_system": str(agent_execution["expected_system"]),
                "expected_runtime": dict(agent_execution["expected_runtime"]),
            }
            if "expected_poll_interval_seconds" in agent_execution:
                validation_kwargs["expected_poll_interval_seconds"] = (
                    agent_execution["expected_poll_interval_seconds"]
                )
            if "expected_default_poll_interval_seconds" in agent_execution:
                validation_kwargs["expected_default_poll_interval_seconds"] = (
                    agent_execution["expected_default_poll_interval_seconds"]
                )
            declaration_validation = validate_agent_declaration(
                declaration,
                **validation_kwargs,
            )
        else:
            declaration_validation = validate_agent_declaration(declaration)
        declaration_accepted = (
            agent_execution["mode"] != "formal_preset"
            or declaration_validation["valid"] is True
        )
        agent_ok = (
            True
            if not resolved_agent_command
            else agent_result.started
            and not agent_result.timed_out
            and (
                agent_result.exit_code == 0
                or agent_result.evaluator_terminated
            )
            and agent_result.launch_error is None
            and declaration_accepted
        )
        passed = bool(outcome["passed"] and agent_ok)
        result = {
            "schema_version": 1,
            "task_id": self.task.task_id,
            "scenario_id": self.manifest.scenario_id,
            "episode_id": self.manifest.episode_id,
            "profile": self.task.profile,
            "benchmark_status": self.task.benchmark_status,
            "task_annotations": self.task.annotations.to_dict(),
            "serial": self.serial,
            "passed": passed,
            "agent_ok": agent_ok,
            "agent": agent_result.to_dict() | {
                "execution_mode": agent_execution["mode"],
                "preset": agent_execution["preset"],
                "trust": agent_execution["trust"],
                "declaration_validation": declaration_validation,
                "process_restart_count": max(0, len(process_segments) - 1),
                "process_segments": copy.deepcopy(process_segments),
            },
            "world": world_status,
            "schedule_results": copy.deepcopy(self._schedule_results),
            "outcome": outcome,
            "duration_s": round(time.monotonic() - run_started_monotonic, 3),
            "finished_at": datetime.now(timezone.utc).isoformat(),
        }
        experiment_manifest = build_experiment_manifest(
            task_id=self.task.task_id,
            scenario_id=self.manifest.scenario_id,
            episode_id=self.manifest.episode_id,
            task_path=self.task.source_path,
            scenario_path=self.task.scenario_path,
            agent_command=resolved_agent_command,
            agent_declaration=declaration,
            apk_hashes=apk_hashes,
            avd_identity=avd_identity,
            episode_budget={
                "max_model_calls": self.task.agent_budget.max_steps,
                "task_timeout_seconds": self.task.agent_budget.timeout_s,
                "activation_watchdog_seconds": activation_watchdog_s,
                "episode_watchdog_seconds": episode_watchdog_s,
                "provider_output_token_cap": None,
            },
            benchmark_status=self.task.benchmark_status,
            task_annotations=self.task.annotations.to_dict(),
            serial=self.serial,
            agent_execution=agent_execution,
            declaration_validation=declaration_validation,
            source_identity=source_identity,
            catalog_identity=catalog_identity,
            user_simulator_identity=self._user_simulator_runtime_identity(),
        )
        self._write_json(
            self.evaluator_dir / "experiment_manifest.json",
            experiment_manifest,
        )
        result["experiment_manifest"] = {
            "system": experiment_manifest["system"],
            "agent_preset": experiment_manifest["agent_preset"],
            "agent_declaration_trusted": experiment_manifest[
                "agent_declaration_trusted"
            ],
            "prompt_hash": experiment_manifest["prompt_hash"],
            "tool_manifest_hash": experiment_manifest["tool_manifest_hash"],
            "task_hash": experiment_manifest["task_hash"],
            "scenario_hash": experiment_manifest["scenario_hash"],
            "source_tree_hash": experiment_manifest["source_identity"][
                "source_tree"
            ]["sha256"],
            "runtime_code_hash": experiment_manifest["source_identity"][
                "runtime"
            ]["sha256"],
            "evaluator_code_hash": experiment_manifest["source_identity"][
                "evaluator"
            ]["sha256"],
            "world_adapter_code_hash": experiment_manifest[
                "source_identity"
            ]["world_adapter"]["sha256"],
            "catalog_hash": experiment_manifest["catalog_hash"],
            "android_build_fingerprint": experiment_manifest[
                "android_build_fingerprint"
            ],
            "common_release_hash": experiment_manifest[
                "common_release_hash"
            ],
            "runtime_config_hash": experiment_manifest[
                "runtime_config_hash"
            ],
            "user_simulator_identity_hash": experiment_manifest[
                "user_simulator_identity_hash"
            ],
            "benchmark_status": experiment_manifest["benchmark_status"],
            "analysis_role": experiment_manifest["analysis_role"],
        }
        self._write_json(self.evaluator_dir / "result.json", result)
        metrics = aggregate_episode(self.artifact_dir)
        result["metrics"] = {
            "system": metrics["system"],
            "analysis_role": metrics["analysis_role"],
            "task_success": metrics["task_success"],
            "failure_category": metrics["failure_category"],
            "cost": metrics["cost"],
        }
        self._write_json(self.evaluator_dir / "result.json", result)
        self._write_json(
            self.public_dir / "result.json",
            {
                "schema_version": 1,
                "task_id": self.task.task_id,
                "episode_id": self.manifest.episode_id,
                "passed": passed,
                "world_status": self.runner.status.value,
            },
        )
        return result

    def _restart_agent_process(
        self,
        step: ScheduleStep,
        *,
        process: subprocess.Popen[Any] | None,
        command: Sequence[str],
        env: dict[str, str] | None,
        stdout_handle: Any,
        stderr_handle: Any,
        process_generation: int,
        process_segments: list[dict[str, Any]],
        episode_deadline: float,
    ) -> tuple[
        subprocess.Popen[Any] | None,
        int,
        dict[str, Any],
        str | None,
    ]:
        """Crash and resume the formal Agent at a settled episode boundary.

        This is evaluator-side robustness injection, never model-visible task
        structure. It intentionally uses a hard process kill, while preserving
        the Core database, Android reset epoch, event-provider cursor, artifact
        directory, tool surface and episode budget.
        """

        started = time.monotonic()
        record: dict[str, Any] = {
            "step_id": step.step_id,
            "kind": step.kind,
            "barrier_mode": "settled_process_crash_resume.v1",
            "barrier_settled": False,
        }
        if process is None or process.poll() is not None:
            record["error"] = "agent_restart_requires_live_process"
            record["elapsed_s"] = round(time.monotonic() - started, 3)
            return process, process_generation, record, str(record["error"])
        if not command or env is None or stdout_handle is None or stderr_handle is None:
            record["error"] = "agent_restart_requires_spawn_contract"
            record["elapsed_s"] = round(time.monotonic() - started, 3)
            return process, process_generation, record, str(record["error"])

        # The host loop may publish ``busy=true`` for a short, empty drain
        # cycle immediately after the preceding activation terminal was
        # committed.  Treating that single atomic snapshot as a hard failure
        # makes restart injection race the idle loop even though no event or
        # effect is outstanding.  Wait for the next strict idle snapshot,
        # while continuing to require the already-settled terminal ledger.
        configured_idle_timeout = float(
            os.environ.get("OSNATIVEWORLD_RESTART_IDLE_TIMEOUT_S", "30")
        )
        if configured_idle_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_RESTART_IDLE_TIMEOUT_S_must_be_positive")
        idle_deadline = min(
            episode_deadline,
            time.monotonic() + configured_idle_timeout,
        )
        progress: Mapping[str, Any] | None = None
        last_progress: Mapping[str, Any] | None = None
        while True:
            now = time.monotonic()
            if process.poll() is not None:
                record["error"] = "agent_restart_requires_live_process"
                record["progress_before"] = (
                    copy.deepcopy(dict(last_progress))
                    if last_progress is not None
                    else None
                )
                record["elapsed_s"] = round(now - started, 3)
                return process, process_generation, record, str(record["error"])
            candidate = self._read_agent_progress()
            if candidate is not None:
                last_progress = candidate
                terminal_required = candidate.get("terminal_record_required") is True
                event_count = candidate.get("event_count")
                activation_count = candidate.get("activation_count")
                ack_through = candidate.get("ack_through")
                delivered_through = candidate.get("delivered_through")
                terminal: Mapping[str, Any] | None = None
                if (
                    terminal_required
                    and isinstance(event_count, int)
                    and not isinstance(event_count, bool)
                    and isinstance(activation_count, int)
                    and not isinstance(activation_count, bool)
                ):
                    # Re-read the durable ledger against the *current*
                    # watermarks.  If a real late event arrived while waiting
                    # for the empty host cycle, the terminal settled by the
                    # preceding agent window is intentionally insufficient.
                    terminal = self._read_terminal_record(
                        expected_events=event_count,
                        minimum_activation_count=activation_count,
                    )
                    if terminal is None:
                        previous_terminal = self._last_settled_terminal
                        previous_ack = (
                            previous_terminal.get("event_ack_through")
                            if previous_terminal is not None
                            else None
                        )
                        previous_activation_count = (
                            previous_terminal.get("activation_count")
                            if previous_terminal is not None
                            else None
                        )
                        if (
                            previous_terminal is not None
                            and isinstance(previous_ack, int)
                            and not isinstance(previous_ack, bool)
                            and previous_ack >= event_count
                            and isinstance(previous_activation_count, int)
                            and not isinstance(previous_activation_count, bool)
                            and previous_activation_count >= activation_count
                        ):
                            terminal = previous_terminal
                terminal_settled = (
                    not terminal_required
                    or (
                        terminal is not None
                        and all(
                            terminal.get(field) is True
                            for field in (
                                "operations_terminal",
                                "effects_settled",
                                "memory_committed",
                                "exit_drain_complete",
                            )
                        )
                    )
                )
                terminal_activation_count = (
                    terminal.get("activation_count")
                    if terminal_required and terminal is not None
                    else activation_count
                )
                terminal_event_ack_through = (
                    terminal.get("event_ack_through")
                    if terminal_required and terminal is not None
                    else event_count
                )
                strict_idle = (
                    candidate.get("process_generation") == process_generation
                    and candidate.get("busy") is False
                    and isinstance(event_count, int)
                    and not isinstance(event_count, bool)
                    and isinstance(activation_count, int)
                    and not isinstance(activation_count, bool)
                    and isinstance(ack_through, int)
                    and not isinstance(ack_through, bool)
                    and isinstance(delivered_through, int)
                    and not isinstance(delivered_through, bool)
                    and ack_through >= event_count
                    and delivered_through <= ack_through
                    and terminal_settled
                    and isinstance(terminal_activation_count, int)
                    and not isinstance(terminal_activation_count, bool)
                    and terminal_activation_count >= activation_count
                    and isinstance(terminal_event_ack_through, int)
                    and not isinstance(terminal_event_ack_through, bool)
                    and terminal_event_ack_through >= event_count
                )
                if strict_idle:
                    progress = candidate
                    if terminal is not None:
                        self._last_settled_terminal = copy.deepcopy(dict(terminal))
                    break
            if now >= idle_deadline:
                record["error"] = "agent_restart_idle_boundary_timeout"
                record["progress_before"] = (
                    copy.deepcopy(dict(last_progress))
                    if last_progress is not None
                    else None
                )
                record["elapsed_s"] = round(now - started, 3)
                return process, process_generation, record, str(record["error"])
            time.sleep(0.05)

        assert progress is not None
        record["idle_boundary_wait_s"] = round(time.monotonic() - started, 3)

        numeric_fields = (
            "event_count",
            "activation_count",
            "ack_through",
            "delivered_through",
            "operation_count",
            "poll_count",
        )
        before = {
            field: value
            for field in numeric_fields
            for value in (progress.get(field),)
            if isinstance(value, int) and not isinstance(value, bool)
        }
        previous_pid = process.pid
        process.kill()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            record["error"] = "agent_restart_crash_timeout"
            record["elapsed_s"] = round(time.monotonic() - started, 3)
            return process, process_generation, record, str(record["error"])
        previous_exit_code = process.returncode
        if process_segments:
            process_segments[-1]["exit_code"] = previous_exit_code
            process_segments[-1]["exit_reason"] = "evaluator_injected_crash"

        self._agent_progress_path.unlink(missing_ok=True)
        process_generation += 1
        env["OSNATIVEWORLD_AGENT_PROCESS_GENERATION"] = str(process_generation)
        try:
            resumed = subprocess.Popen(
                list(command),
                stdout=stdout_handle,
                stderr=stderr_handle,
                env=env,
                cwd=self.artifact_dir,
            )
        except OSError as exc:
            error = f"agent_restart_launch_failed:{type(exc).__name__}: {exc}"
            record.update(
                {
                    "error": error,
                    "previous_generation": process_generation - 1,
                    "previous_pid": previous_pid,
                    "previous_exit_code": previous_exit_code,
                    "elapsed_s": round(time.monotonic() - started, 3),
                }
            )
            return None, process_generation, record, error
        process_segments.append(
            {
                "generation": process_generation,
                "pid": resumed.pid,
                "started_at": datetime.now(timezone.utc).isoformat(),
                "exit_code": None,
                "exit_reason": None,
            }
        )

        configured_timeout = float(
            os.environ.get("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S", "900")
        )
        if configured_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S_must_be_positive")
        deadline = min(episode_deadline, time.monotonic() + configured_timeout)
        last_progress: Mapping[str, Any] | None = None
        while True:
            now = time.monotonic()
            if resumed.poll() is not None:
                error = "agent_restart_resumed_process_exited"
                record.update(
                    {
                        "error": error,
                        "resumed_exit_code": resumed.returncode,
                        "progress_after": (
                            copy.deepcopy(dict(last_progress))
                            if last_progress is not None
                            else None
                        ),
                        "elapsed_s": round(now - started, 3),
                    }
                )
                process_segments[-1]["exit_code"] = resumed.returncode
                process_segments[-1]["exit_reason"] = "resume_failed"
                return resumed, process_generation, record, error
            if now >= deadline:
                resumed.kill()
                resumed.wait(timeout=5)
                error = "agent_restart_readiness_timeout"
                record.update(
                    {
                        "error": error,
                        "progress_after": (
                            copy.deepcopy(dict(last_progress))
                            if last_progress is not None
                            else None
                        ),
                        "elapsed_s": round(now - started, 3),
                    }
                )
                process_segments[-1]["exit_code"] = resumed.returncode
                process_segments[-1]["exit_reason"] = "resume_timeout"
                return resumed, process_generation, record, error
            candidate = self._read_agent_progress()
            if candidate is None:
                time.sleep(0.05)
                continue
            last_progress = candidate
            if candidate.get("process_generation") != process_generation:
                time.sleep(0.05)
                continue
            if candidate.get("busy") is not False:
                time.sleep(0.05)
                continue
            regressed = {
                field: {"before": old, "after": candidate.get(field)}
                for field, old in before.items()
                if (
                    not isinstance(candidate.get(field), int)
                    or isinstance(candidate.get(field), bool)
                    or int(candidate[field]) < old
                )
            }
            if regressed:
                error = "agent_restart_watermark_regressed"
                record.update(
                    {
                        "error": error,
                        "regressed_watermarks": regressed,
                        "progress_after": copy.deepcopy(dict(candidate)),
                        "elapsed_s": round(now - started, 3),
                    }
                )
                resumed.kill()
                resumed.wait(timeout=5)
                process_segments[-1]["exit_code"] = resumed.returncode
                process_segments[-1]["exit_reason"] = "resume_watermark_regressed"
                return resumed, process_generation, record, error
            record.update(
                {
                    "barrier_settled": True,
                    "previous_generation": process_generation - 1,
                    "resumed_generation": process_generation,
                    "previous_pid": previous_pid,
                    "resumed_pid": resumed.pid,
                    "previous_exit_code": previous_exit_code,
                    "watermarks_before": before,
                    "watermarks_after": {
                        field: candidate.get(field) for field in before
                    },
                    "elapsed_s": round(now - started, 3),
                }
            )
            return resumed, process_generation, record, None

    def _execute_step(
        self,
        step: ScheduleStep,
        *,
        process: subprocess.Popen[Any] | None,
        episode_deadline: float,
    ) -> bool:
        started = time.monotonic()
        record: dict[str, Any] = {"step_id": step.step_id, "kind": step.kind}
        stop_episode = False
        if step.kind == "agent_window":
            assert step.duration_s is not None
            stop_episode = self._wait_agent_window(
                step,
                process=process,
                episode_deadline=episode_deadline,
                record=record,
            )
            record["duration_s"] = step.duration_s
        elif step.kind == "idle_horizon":
            assert step.duration_s is not None
            stop_episode = self._wait_idle_horizon(
                step,
                process=process,
                episode_deadline=episode_deadline,
                record=record,
            )
            record["duration_s"] = step.duration_s
        elif step.kind == "advance_to":
            assert step.target_time_ms is not None
            barrier = self._pause_periodic_polling_for_world_mutation(
                process=process,
                episode_deadline=episode_deadline,
            )
            try:
                write_scenario_clock(
                    self._scenario_clock_path,
                    step.target_time_ms,
                )
                self.runner.advance_to(step.target_time_ms)
            finally:
                self._resume_periodic_polling_after_world_mutation(barrier)
            record["world_mutation_barrier"] = barrier
            record["target_time_ms"] = step.target_time_ms
        elif step.kind == "submit_event":
            assert step.event_type is not None
            barrier = self._pause_periodic_polling_for_world_mutation(
                process=process,
                episode_deadline=episode_deadline,
            )
            try:
                self.runner.submit_event(
                    step.event_type,
                    step.payload,
                    source=step.source,
                    signal_id=step.signal_id,
                )
            finally:
                self._resume_periodic_polling_after_world_mutation(barrier)
            record["world_mutation_barrier"] = barrier
            record["event_type"] = step.event_type
            record["signal_id"] = step.signal_id
        elif step.kind == "user_reply":
            assert step.reply_timeout_s is not None
            barrier = self._pause_periodic_polling_for_world_mutation(
                process=process,
                episode_deadline=episode_deadline,
            )
            try:
                latest_terminal = self._last_settled_terminal
                if (
                    latest_terminal is not None
                    and latest_terminal.get("intervention_class") != "ask"
                    and latest_terminal.get("decision") != "ask"
                ):
                    # The evaluator cannot refuse or approve a question that
                    # the Agent never successfully asked. Treat this as model
                    # behavior, not an Android UI failure.
                    receipt = {
                        "reply_disposition": step.reply_disposition,
                        "reply_surface": "direct_user_channel",
                        "reply_delivered": False,
                        "reply_skip_reason": "latest_activation_did_not_ask",
                        "latest_activation_id": latest_terminal.get("activation_id"),
                        "latest_intervention_class": latest_terminal.get(
                            "intervention_class",
                            latest_terminal.get("decision"),
                        ),
                    }
                else:
                    try:
                        if step.reply_mode == "llm":
                            receipt = self._deliver_llm_user_reply(
                                allowed_dispositions=step.reply_allowed_dispositions,
                                timeout_s=step.reply_timeout_s,
                            )
                        else:
                            assert step.reply_disposition is not None
                            receipt = self._deliver_user_reply(
                                step.reply_disposition,
                                reply_text=step.reply_text,
                                timeout_s=step.reply_timeout_s,
                            )
                    except RuntimeError as exc:
                        if str(exc) != "no_open_user_question":
                            raise
                        # GUI polling has no OS terminal ledger. If the model
                        # never asked, the evaluator must not turn that model
                        # omission into an Android/environment failure merely
                        # because a scripted reply stage follows.
                        receipt = {
                            "reply_disposition": step.reply_disposition,
                            "reply_surface": "direct_user_channel",
                            "reply_mode": (
                                "llm_user_agent"
                                if step.reply_mode == "llm"
                                else "deterministic"
                            ),
                            "reply_delivered": False,
                            "reply_skip_reason": "no_open_user_question",
                        }
            finally:
                self._resume_periodic_polling_after_world_mutation(barrier)
            record["world_mutation_barrier"] = barrier
            record.update(receipt)
        elif step.kind == "assert_state":
            mismatches = self._predicate_mismatches(step.state_predicates)
            record["passed"] = not mismatches
            record["mismatches"] = mismatches
            if mismatches:
                # Do not advance a dependent world transition after the Agent
                # failed to establish the state that transition targets. This
                # keeps a model omission attributable to the model instead of
                # turning it into a misleading evaluator mutation error.
                record["model_precondition_failed"] = True
                stop_episode = True
        else:
            assert step.kind == "assert_intervention"
            mismatches = self._predicate_mismatches_from_snapshot(
                step.state_predicates,
                self._intervention_snapshot(),
            )
            record["passed"] = not mismatches
            record["mismatches"] = mismatches
            if mismatches:
                record["model_precondition_failed"] = True
                stop_episode = True
        record["elapsed_s"] = round(time.monotonic() - started, 3)
        self._schedule_results.append(record)
        return stop_episode

    @staticmethod
    def _is_periodic_poll_progress(progress: Mapping[str, Any]) -> bool:
        return (
            progress.get("agent_mode") == "gui_polling"
            and progress.get("barrier_protocol")
            in {"periodic_poll.v2", "fixed_poll.v1"}
        )

    @staticmethod
    def _periodic_poll_gate_supported(progress: Mapping[str, Any]) -> bool:
        return (
            progress.get("polling_gate_supported") is True
            or progress.get("fixed_poll_gate_supported") is True
        )

    def _adopt_gui_poll_interval(self, progress: Mapping[str, Any]) -> None:
        """Adopt the interval locked by GUI polling after its initial turn."""

        if (
            not self._periodic_poll_gate_enabled
            or not self._is_periodic_poll_progress(progress)
            or progress.get("poll_schedule_locked") is not True
        ):
            return
        poll_count = progress.get("poll_count")
        interval = progress.get("poll_interval_seconds")
        default_interval = progress.get("default_poll_interval_seconds")
        source = progress.get("poll_interval_source")
        if (
            not isinstance(poll_count, int)
            or isinstance(poll_count, bool)
            or poll_count < 1
            or not isinstance(interval, (int, float))
            or isinstance(interval, bool)
            or not math.isfinite(float(interval))
            or float(interval) <= 0
            or not isinstance(default_interval, (int, float))
            or isinstance(default_interval, bool)
            or not math.isfinite(float(default_interval))
            or float(default_interval) <= 0
            or source not in {"default", "agent_selected"}
        ):
            raise RuntimeError("invalid_gui_periodic_poll_schedule")
        if abs(float(default_interval) - self._periodic_poll_interval_s) > 1e-9 and (
            not self._gui_poll_interval_adopted
        ):
            raise RuntimeError("gui_periodic_poll_default_interval_mismatch")
        if self._gui_poll_interval_adopted:
            if abs(float(interval) - self._periodic_poll_interval_s) > 1e-9:
                raise RuntimeError("gui_periodic_poll_interval_drift")
            return
        if (
            self._periodic_poll_logical_elapsed_s > 0
            or self._periodic_poll_permitted_count != 1
        ):
            raise RuntimeError("gui_periodic_poll_interval_configured_too_late")
        self._periodic_poll_interval_s = float(interval)
        self._gui_poll_interval_adopted = True
        self._periodic_poll_gate_generation += 1
        self._write_periodic_poll_gate()
        run_manifest_path = self.evaluator_dir / "run_manifest.json"
        if not run_manifest_path.exists():
            # Unit-level orchestrator helpers may exercise the gate before a
            # full run manifest exists. Production runs always create it first.
            return
        try:
            run_manifest = json.loads(run_manifest_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise RuntimeError("gui_periodic_poll_run_manifest_unavailable") from exc
        if not isinstance(run_manifest, Mapping):
            raise RuntimeError("gui_periodic_poll_run_manifest_invalid")
        updated_manifest = dict(run_manifest)
        execution = updated_manifest.get("agent_execution")
        updated_execution = dict(execution) if isinstance(execution, Mapping) else {}
        updated_execution.update(
            {
                "effective_poll_interval_seconds": self._periodic_poll_interval_s,
                "poll_interval_source": source,
                "poll_schedule_locked": True,
            }
        )
        updated_manifest["agent_execution"] = updated_execution
        self._write_json(run_manifest_path, updated_manifest)

    def _pause_periodic_polling_for_world_mutation(
        self,
        *,
        process: subprocess.Popen[Any] | None,
        episode_deadline: float,
    ) -> dict[str, Any]:
        """Fence a dynamic input from an in-flight periodic GUI poll.

        Android mutations can take several wall-clock seconds even when they
        represent one atomic logical transition. A compressed polling baseline
        must not inspect an intermediate App state. Formal GUI agents opt into
        this evaluator-private protocol in their progress record; other agents
        retain the compatibility path and OS-native agents use their strict
        activation terminal barrier instead.
        """

        progress = self._read_agent_progress()
        if progress is not None:
            self._adopt_gui_poll_interval(progress)
        if (
            process is None
            or process.poll() is not None
            or progress is None
            or not self._is_periodic_poll_progress(progress)
            or progress.get("world_mutation_barrier_supported") is not True
        ):
            return {
                "protocol": "serialized_world_mutation.v1",
                "supported": False,
                "settled": None,
            }

        configured_timeout = float(
            os.environ.get("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S", "900")
        )
        if configured_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S_must_be_positive")
        deadline = min(episode_deadline, time.monotonic() + configured_timeout)
        self._world_mutation_barrier_generation += 1
        generation = self._world_mutation_barrier_generation
        self._write_world_mutation_barrier("pause", generation)

        while True:
            if process.poll() is not None:
                raise RuntimeError("periodic_poll_world_mutation_barrier_agent_exited")
            if time.monotonic() >= deadline:
                raise TimeoutError("periodic_poll_world_mutation_barrier_timeout")
            progress = self._read_agent_progress()
            if progress is not None:
                self._adopt_gui_poll_interval(progress)
            if (
                progress is not None
                and self._is_periodic_poll_progress(progress)
                and progress.get("status") == "paused_for_world_mutation"
                and progress.get("busy") is False
                and progress.get("world_mutation_barrier_generation") == generation
            ):
                paused_poll_count = progress.get("poll_count")
                if (
                    not isinstance(paused_poll_count, int)
                    or isinstance(paused_poll_count, bool)
                    or paused_poll_count < self._settled_poll_count
                ):
                    raise RuntimeError("invalid_world_mutation_pause_poll_count")
                # A timer tick may have started just before the evaluator
                # published the pause request. It completed before the world
                # mutation and therefore cannot count as a post-mutation
                # observation. Advance the completion watermark here. The
                # logical permit gate independently decides whether any later
                # poll is due; resuming the mutation fence grants no permit.
                self._settled_poll_count = paused_poll_count
                self._settled_activation_count = max(
                    self._settled_activation_count,
                    paused_poll_count,
                )
                return {
                    "protocol": "serialized_world_mutation.v1",
                    "supported": True,
                    "settled": True,
                    "generation": generation,
                    "poll_count": paused_poll_count,
                    "event_payload_visible_to_agent": False,
                }
            time.sleep(0.05)

    def _resume_periodic_polling_after_world_mutation(
        self,
        barrier: Mapping[str, Any],
    ) -> None:
        if barrier.get("supported") is not True:
            return
        generation = barrier.get("generation")
        if not isinstance(generation, int) or isinstance(generation, bool):
            raise RuntimeError("invalid_world_mutation_barrier_generation")
        self._write_world_mutation_barrier("running", generation)

    # Compatibility entry points for pre-v2 tests and external helpers.
    def _pause_fixed_polling_for_world_mutation(
        self,
        *,
        process: subprocess.Popen[Any] | None,
        episode_deadline: float,
    ) -> dict[str, Any]:
        return self._pause_periodic_polling_for_world_mutation(
            process=process,
            episode_deadline=episode_deadline,
        )

    def _resume_fixed_polling_after_world_mutation(
        self,
        barrier: Mapping[str, Any],
    ) -> None:
        self._resume_periodic_polling_after_world_mutation(barrier)

    def _write_world_mutation_barrier(self, status: str, generation: int) -> None:
        if status not in {"pause", "running"}:
            raise ValueError("invalid_world_mutation_barrier_status")
        self._write_json(
            self._world_mutation_barrier_path,
            {
                "schema_version": 1,
                "protocol": "serialized_world_mutation.v1",
                "status": status,
                "generation": generation,
                "updated_at": datetime.now(timezone.utc).isoformat(),
            },
        )

    def _advance_periodic_poll_gate(
        self,
        duration_s: float,
        *,
        poll_interval_s: float,
    ) -> tuple[int, int]:
        """Advance cumulative no-event time and publish newly due GUI polls."""

        if duration_s < 0:
            raise ValueError("periodic_poll_logical_duration_must_not_be_negative")
        if poll_interval_s <= 0:
            raise ValueError("periodic_poll_interval_must_be_positive")
        if abs(poll_interval_s - self._periodic_poll_interval_s) > 1e-9:
            raise RuntimeError("periodic_poll_interval_drift")
        starting_permit = self._periodic_poll_permitted_count
        self._periodic_poll_logical_elapsed_s += duration_s
        due_intervals = math.floor(
            self._periodic_poll_logical_elapsed_s / poll_interval_s + 1e-12
        )
        self._periodic_poll_permitted_count = 1 + due_intervals
        if self._periodic_poll_permitted_count < starting_permit:
            raise RuntimeError("periodic_poll_permit_regressed")
        self._periodic_poll_gate_generation += 1
        self._write_periodic_poll_gate()
        return starting_permit, self._periodic_poll_permitted_count

    def _write_periodic_poll_gate(self) -> None:
        self._write_json(
            self._periodic_poll_gate_path,
            {
                "schema_version": 1,
                "protocol": "periodic_poll_gate.v1",
                "generation": self._periodic_poll_gate_generation,
                "logical_elapsed_seconds": round(
                    self._periodic_poll_logical_elapsed_s,
                    9,
                ),
                "poll_interval_seconds": self._periodic_poll_interval_s,
                "permitted_poll_count": self._periodic_poll_permitted_count,
                "updated_at": datetime.now(timezone.utc).isoformat(),
            },
        )

    # Compatibility aliases for pre-v2 tests and analysis helpers.
    def _advance_fixed_poll_gate(
        self,
        duration_s: float,
        *,
        poll_interval_s: float,
    ) -> tuple[int, int]:
        return self._advance_periodic_poll_gate(
            duration_s,
            poll_interval_s=poll_interval_s,
        )

    def _write_fixed_poll_gate(self) -> None:
        self._write_periodic_poll_gate()

    def _wait_idle_horizon(
        self,
        step: ScheduleStep,
        *,
        process: subprocess.Popen[Any] | None,
        episode_deadline: float,
        record: dict[str, Any],
    ) -> bool:
        """Advance a no-event interval without racing a running Agent turn.

        The benchmark world is serialized: it never mutates while an Agent
        activation or GUI poll is busy. During an idle horizon, callback-driven
        agents therefore remain quiescent, while the fixed-polling baseline
        completes the task-independent number of polls implied by its declared
        interval. No event payload or future schedule is exposed to either
        treatment.
        """

        assert step.duration_s is not None
        configured_timeout = min(
            900.0,
            float(os.environ.get("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S", "900")),
        )
        if configured_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S_must_be_positive")
        started_at = time.monotonic()
        deadline = min(episode_deadline, started_at + configured_timeout)
        target_poll_count: int | None = None
        required_polls: int | None = None
        starting_permitted_poll_count: int | None = None
        gate_advanced = False
        while True:
            now = time.monotonic()
            if process is not None and process.poll() is not None:
                record.update(
                    {
                        "barrier_mode": "idle_horizon_agent_exited",
                        "barrier_settled": False,
                        "agent_exited": True,
                    }
                )
                return True
            if now >= deadline:
                if process is not None and process.poll() is None:
                    self._terminate_process(process)
                record.update(
                    {
                        "barrier_mode": "idle_horizon_timeout",
                        "barrier_settled": False,
                        "barrier_timeout": True,
                    }
                )
                return True

            progress = self._read_agent_progress()
            if progress is None:
                # Compatibility for external agents that do not publish a
                # progress protocol. This path is explicitly labeled and is
                # not used by either formal paired treatment.
                record.update(
                    {
                        "barrier_mode": "idle_horizon_unsupported_compatibility",
                        "barrier_settled": None,
                    }
                )
                return False

            self._adopt_gui_poll_interval(progress)
            if self._is_periodic_poll_progress(progress):
                poll_count = progress.get("poll_count")
                poll_interval = progress.get("poll_interval_seconds")
                if (
                    not isinstance(poll_count, int)
                    or isinstance(poll_count, bool)
                    or not isinstance(poll_interval, (int, float))
                    or isinstance(poll_interval, bool)
                    or float(poll_interval) <= 0
                ):
                    raise RuntimeError("invalid_periodic_poll_progress")
                if self._periodic_poll_gate_supported(progress):
                    if not gate_advanced:
                        (
                            starting_permitted_poll_count,
                            target_poll_count,
                        ) = self._advance_periodic_poll_gate(
                            step.duration_s,
                            poll_interval_s=float(poll_interval),
                        )
                        required_polls = (
                            target_poll_count - starting_permitted_poll_count
                        )
                        gate_advanced = True
                    if poll_count > self._periodic_poll_permitted_count:
                        raise RuntimeError("periodic_poll_gate_overrun")
                elif target_poll_count is None:
                    required_polls = math.ceil(step.duration_s / float(poll_interval))
                    target_poll_count = self._settled_poll_count + required_polls
                # ``activation_watchdog`` bounds one model activation, not an
                # entire logical idle horizon. A periodic-poll baseline may owe
                # many independent polls during a long quiet interval; give
                # each due poll the same watchdog instead of terminating the
                # whole baseline after the first activation-sized budget.
                idle_watchdog_s = configured_timeout * max(
                    1,
                    int(required_polls or 0),
                )
                deadline = min(
                    episode_deadline,
                    max(deadline, started_at + idle_watchdog_s),
                )
                record["per_poll_watchdog_seconds"] = configured_timeout
                record["barrier_watchdog_seconds"] = idle_watchdog_s
                assert target_poll_count is not None
                if (
                    progress.get("status") == "idle"
                    and progress.get("busy") is False
                    and poll_count >= target_poll_count
                ):
                    self._settled_poll_count = poll_count
                    self._settled_activation_count = max(
                        self._settled_activation_count,
                        poll_count,
                    )
                    record.update(
                        {
                            "barrier_mode": "serialized_periodic_poll_idle",
                            "barrier_settled": True,
                            "starting_poll_count": target_poll_count
                            - int(required_polls or 0),
                            "required_polls": required_polls,
                            "poll_count": poll_count,
                            "poll_interval_seconds": float(poll_interval),
                            "event_payload_visible_to_agent": False,
                        }
                    )
                    if self._periodic_poll_gate_supported(progress):
                        record.update(
                            {
                                "barrier_mode": "logical_periodic_poll_idle",
                                "starting_permitted_poll_count": (
                                    starting_permitted_poll_count
                                ),
                                "permitted_poll_count": target_poll_count,
                                "logical_elapsed_seconds": (
                                    self._periodic_poll_logical_elapsed_s
                                ),
                                "polling_gate_generation": (
                                    self._periodic_poll_gate_generation
                                ),
                            }
                        )
                    return False
                time.sleep(0.05)
                continue

            if (
                bool(progress.get("terminal_record_required", False))
                and progress.get("busy") is False
            ):
                record.update(
                    {
                        "barrier_mode": "callback_idle_no_activation",
                        "barrier_settled": True,
                        "activation_count": progress.get("activation_count"),
                        "event_count": progress.get("event_count"),
                        "model_activation_required": False,
                        "event_payload_visible_to_agent": False,
                    }
                )
                return False

            time.sleep(0.05)

    def _deliver_user_reply(
        self,
        disposition: str,
        *,
        reply_text: str | None = None,
        timeout_s: float,
    ) -> dict[str, Any]:
        """Deliver a deterministic user-agent reply through the common chat ingress.

        This is the scored benchmark path for both treatments. The evaluator
        does not inspect model artifacts or operate the notification shade.
        Android accepts the reply only when exactly one durable question is open.
        """

        adb = _resolve_adb_binary(self.adb_path)
        return AndroidUserSimulator(self.serial, adb).reply(
            disposition,
            text=reply_text,
            timeout_s=timeout_s,
        )

    def _deliver_llm_user_reply(
        self,
        *,
        allowed_dispositions: tuple[str, ...],
        timeout_s: float,
    ) -> dict[str, Any]:
        """Generate one grounded user turn and deliver it through Android."""

        adb = _resolve_adb_binary(self.adb_path)
        android_user = AndroidUserSimulator(self.serial, adb)
        question = android_user.pending_question(timeout_s=timeout_s)
        user_agent = self._get_llm_user_agent()
        generated = user_agent.reply(
            question,
            allowed_dispositions=allowed_dispositions,
        )
        receipt = android_user.reply(
            generated.disposition,
            text=generated.text,
            timeout_s=timeout_s,
        )
        receipt.update({
            "reply_mode": "llm_user_agent",
            "user_agent_model": dict(generated.model),
            "user_agent_prompt_sha256": generated.prompt_sha256,
            "question_prompt_sha256": hashlib.sha256(
                question.prompt.encode("utf-8")
            ).hexdigest(),
        })
        return receipt

    def _get_llm_user_agent(self) -> LLMUserAgent:
        if self._llm_user_agent is not None:
            return self._llm_user_agent
        spec = self.task.user_simulator
        if spec is None or spec.mode != "llm":
            raise RuntimeError("llm_user_reply_requires_user_simulator_spec")
        config = self._get_user_agent_model_config()
        self._llm_user_agent = LLMUserAgent(
            spec=spec,
            initial_instruction=self.task.instruction,
            config=config,
            fallback_config=self._llm_user_agent_fallback_config,
            trace_path=self.evaluator_dir / "user_simulator" / "trace.jsonl",
            usage_path=self.evaluator_dir / "user_simulator" / "usage.json",
        )
        self._write_json(
            self.evaluator_dir / "user_simulator" / "manifest.json",
            {
                "schema_version": 1,
                "mode": "llm",
                "model": config.public_dict(),
                "identity": self._user_simulator_runtime_identity(),
                "prompt_sha256": self._llm_user_agent.prompt_sha256,
                "prompt_version": USER_AGENT_PROMPT_VERSION,
                "tool_contract": USER_AGENT_TOOL_CONTRACT,
                "protocol_repair_attempts": USER_AGENT_PROTOCOL_REPAIR_ATTEMPTS,
                "protocol_repair_mode": USER_AGENT_PROTOCOL_REPAIR_MODE,
                "legacy_function_call_compatibility": (
                    USER_AGENT_LEGACY_FUNCTION_CALL_COMPATIBILITY
                ),
                "treatment_neutral": True,
                "android_ingress": "benchmark_user_reply",
                "accounting_scope": "evaluator_user_simulator",
                "excluded_from_agent_budget": True,
                "excluded_from_agent_cost": True,
                "excluded_from_headline_metrics": True,
                "usage_ledger": "usage.json",
            },
        )
        return self._llm_user_agent

    def _get_user_agent_model_config(self) -> ModelConfig:
        if self._llm_user_agent_config is None:
            dotenv_path = os.environ.get("OSNATIVEWORLD_DOTENV", ".env")
            self._llm_user_agent_config = load_user_agent_model_config(
                dotenv_path=dotenv_path
            )
            self._llm_user_agent_fallback_config = load_user_agent_fallback_model_config(
                self._llm_user_agent_config, dotenv_path=dotenv_path,
            )
        return self._llm_user_agent_config

    def _user_simulator_runtime_identity(self) -> dict[str, Any]:
        if self._user_simulator_identity_cache is not None:
            return dict(self._user_simulator_identity_cache)
        spec = self.task.user_simulator
        config = self._get_user_agent_model_config() if spec is not None else None
        self._user_simulator_identity_cache = user_agent_identity(
            spec=spec,
            initial_instruction=self.task.instruction,
            config=config,
            fallback_config=self._llm_user_agent_fallback_config,
        )
        return dict(self._user_simulator_identity_cache)

    def _user_simulator_task_manifest(self) -> dict[str, Any] | None:
        spec = self.task.user_simulator
        if spec is None:
            return None
        policy = {
            "mode": spec.mode,
            "persona": spec.persona,
            "private_context": spec.private_context,
            "response_policy": spec.response_policy,
        }
        return {
            "mode": spec.mode,
            "policy_sha256": hashlib.sha256(
                json.dumps(
                    policy,
                    ensure_ascii=False,
                    sort_keys=True,
                    separators=(",", ":"),
                ).encode("utf-8")
            ).hexdigest(),
            "private_to_evaluator": True,
            "treatment_neutral": True,
            "accounting_scope": "evaluator_user_simulator",
            "excluded_from_agent_budget": True,
            "excluded_from_agent_cost": True,
            "excluded_from_headline_metrics": True,
            "runtime_identity": self._user_simulator_runtime_identity(),
        }

    def _wait_agent_window(
        self,
        step: ScheduleStep,
        *,
        process: subprocess.Popen[Any] | None,
        episode_deadline: float,
        record: dict[str, Any],
    ) -> bool:
        """Wait for one serialized activation to reach its terminal barrier.

        The current OS-native agent requires a terminal record whose event ACK,
        operation settlement, Core commit, and exit drain are complete. Legacy
        external agents retain the older fixed-duration/progress compatibility
        contract, which is labeled separately in the schedule artifact.
        """

        assert step.duration_s is not None
        fixed_deadline = time.monotonic() + step.duration_s
        configured_timeout = min(
            900.0,
            float(os.environ.get("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S", "900")),
        )
        if configured_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S_must_be_positive")
        adaptive_deadline = min(
            episode_deadline,
            time.monotonic() + configured_timeout,
        )
        # The watchdog is per logical OS activation, not per whole causal
        # chain. A task-relevant activation may complete an App effect that
        # emits one or more follow-up OS notifications; Core must process and
        # exit-drain those fresh activations before it can publish the strict
        # terminal record for the original event. Give each newly settled
        # activation its own bounded watchdog while the episode-level budget
        # remains the hard upper bound. Fixed-poll GUI turns deliberately do
        # not receive this extension; their multi-poll timing is controlled by
        # the evaluator-private logical poll gate and idle-horizon watchdog.
        watchdog_activation_count = self._settled_activation_count
        watchdog_reset_count = 0
        expected_events = 1 + self.runner.public_event_count
        public_event_identity_pending = (
            self.runner.public_event_count > self._settled_public_event_count
        )
        expected_public_event = (
            self._latest_public_event() if public_event_identity_pending else None
        )
        progress_supported = False
        last_progress: Mapping[str, Any] | None = None
        while True:
            now = time.monotonic()
            if process is not None and process.poll() is not None:
                record["barrier_mode"] = (
                    "agent_progress" if progress_supported else "fixed_duration"
                )
                record["barrier_settled"] = False
                record["agent_exited"] = True
                record["terminal_record_missing"] = bool(
                    last_progress is not None
                    and last_progress.get("terminal_record_required", False)
                )
                return bool(record["terminal_record_missing"])
            if now >= episode_deadline:
                if process is not None and process.poll() is None:
                    self._terminate_process(process)
                record["barrier_mode"] = (
                    "agent_progress" if progress_supported else "fixed_duration"
                )
                record["barrier_settled"] = False
                record["barrier_timeout"] = True
                return True

            progress = self._read_agent_progress()
            if progress is not None:
                self._adopt_gui_poll_interval(progress)
                progress_supported = True
                last_progress = progress
                activation_count = progress.get("activation_count")
                if (
                    progress.get("terminal_record_required") is True
                    and isinstance(activation_count, int)
                    and not isinstance(activation_count, bool)
                    and activation_count > watchdog_activation_count
                ):
                    watchdog_activation_count = activation_count
                    watchdog_reset_count += 1
                    adaptive_deadline = min(
                        episode_deadline,
                        now + configured_timeout,
                    )
                    record.update(
                        {
                            "activation_watchdog_scope": "per_logical_activation",
                            "activation_watchdog_reset_count": watchdog_reset_count,
                            "activation_watchdog_latest_count": activation_count,
                        }
                    )
                if self._is_periodic_poll_progress(progress):
                    poll_count = progress.get("poll_count")
                    completed_at = progress.get("last_poll_completed_at_ms")
                    periodic_poll_progress = (
                        isinstance(poll_count, int)
                        and not isinstance(poll_count, bool)
                    )
                    if (
                        periodic_poll_progress
                        and self._periodic_poll_gate_supported(progress)
                    ):
                        if poll_count > self._periodic_poll_permitted_count:
                            raise RuntimeError("periodic_poll_gate_overrun")
                        if (
                            progress.get("status") == "idle"
                            and progress.get("busy") is False
                            and poll_count >= self._periodic_poll_permitted_count
                        ):
                            new_poll_completed = poll_count > self._settled_poll_count
                            if new_poll_completed and (
                                not isinstance(completed_at, int)
                                or isinstance(completed_at, bool)
                            ):
                                raise RuntimeError(
                                    "periodic_poll_completion_timestamp_missing"
                                )
                            record.update(
                                {
                                    "barrier_mode": (
                                        "logical_periodic_poll_completion"
                                        if new_poll_completed
                                        else "logical_periodic_poll_quiescence"
                                    ),
                                    "barrier_settled": True,
                                    "poll_count": poll_count,
                                    "poll_interval_seconds": progress.get(
                                        "poll_interval_seconds"
                                    ),
                                    "permitted_poll_count": (
                                        self._periodic_poll_permitted_count
                                    ),
                                    "logical_elapsed_seconds": (
                                        self._periodic_poll_logical_elapsed_s
                                    ),
                                    "polling_gate_generation": (
                                        self._periodic_poll_gate_generation
                                    ),
                                    "poll_due": new_poll_completed,
                                    "event_payload_visible_to_agent": False,
                                }
                            )
                            if completed_at is not None:
                                record["last_poll_completed_at_ms"] = completed_at
                            self._settled_poll_count = poll_count
                            self._settled_activation_count = max(
                                self._settled_activation_count,
                                poll_count,
                            )
                            break
                    elif (
                        periodic_poll_progress
                        and progress.get("status") == "idle"
                        and progress.get("busy") is False
                        and poll_count > self._settled_poll_count
                        and isinstance(completed_at, int)
                        and not isinstance(completed_at, bool)
                    ):
                        # Compatibility for development periodic-poll agents that
                        # predate the evaluator-private logical permit gate.
                        record.update(
                            {
                                "barrier_mode": "periodic_poll_completion",
                                "barrier_settled": True,
                                "poll_count": poll_count,
                                "poll_interval_seconds": progress.get(
                                    "poll_interval_seconds"
                                ),
                                "last_poll_completed_at_ms": completed_at,
                                "event_payload_visible_to_agent": False,
                            }
                        )
                        self._settled_poll_count = poll_count
                        self._settled_activation_count = max(
                            self._settled_activation_count,
                            poll_count,
                        )
                        break
                event_count = progress.get("event_count")
                activation_count = progress.get("activation_count")
                ack_through = progress.get("ack_through")
                if (
                    now >= fixed_deadline
                    and not public_event_identity_pending
                    and self._last_settled_terminal is not None
                    and progress.get("busy") is False
                    and isinstance(event_count, int)
                    and not isinstance(event_count, bool)
                    and isinstance(activation_count, int)
                    and not isinstance(activation_count, bool)
                    and event_count
                    <= int(self._last_settled_terminal.get("event_count", 0))
                    and activation_count <= self._settled_activation_count
                ):
                    # A consecutive drain/observation window may have no new
                    # App effect at all (for example because the model chose
                    # not to act). Once its explicit quiescence duration has
                    # elapsed, reuse the already-settled terminal and let the
                    # final state verifier distinguish success from model
                    # inaction. If an effect arrives, event/activation counts
                    # grow or busy becomes true and the strict terminal path
                    # below remains in force.
                    record.update(
                        {
                            "barrier_mode": "activation_quiescence",
                            "barrier_settled": True,
                            "expected_event_count": expected_events,
                            "expected_public_event": None,
                            "public_event_identity_pending": False,
                            "observed_event_count": event_count,
                            "observed_activation_count": activation_count,
                            "observed_ack_through": ack_through,
                            "terminal_record": copy.deepcopy(
                                dict(self._last_settled_terminal)
                            ),
                            "terminal_reused": True,
                        }
                    )
                    break
                terminal = self._read_terminal_record(
                    expected_events=expected_events,
                    minimum_activation_count=self._settled_activation_count + 1,
                    expected_public_event=(
                        expected_public_event
                        if bool(progress.get("terminal_event_identity_required", False))
                        else None
                    ),
                )
                if terminal is not None:
                    terminal_settled = all(
                        terminal.get(field) is True
                        for field in (
                            "operations_terminal",
                            "effects_settled",
                            "memory_committed",
                            "exit_drain_complete",
                        )
                    )
                    record.update(
                        {
                            "barrier_mode": "activation_terminal",
                            "barrier_settled": terminal_settled,
                            "expected_event_count": expected_events,
                            "expected_public_event": expected_public_event,
                            "public_event_identity_pending": (
                                public_event_identity_pending
                            ),
                            "observed_event_count": event_count,
                            "observed_activation_count": activation_count,
                            "observed_ack_through": ack_through,
                            "terminal_record": terminal,
                        }
                    )
                    if not terminal_settled:
                        record["terminal_unsettled"] = True
                        return True
                    self._settled_activation_count = max(
                        self._settled_activation_count,
                        int(terminal["activation_count"]),
                    )
                    self._last_settled_terminal = copy.deepcopy(dict(terminal))
                    # A world-event identity is a one-shot delivery barrier.
                    # Later drain windows may legitimately terminate on an
                    # App effect/receipt notification caused by the Agent's
                    # own action. Requiring every later terminal record to
                    # repeat the older evaluator event identity deadlocks an
                    # otherwise fully ACKed and committed episode.
                    self._settled_public_event_count = max(
                        self._settled_public_event_count,
                        self.runner.public_event_count,
                    )
                    break
                if (
                    not bool(progress.get("terminal_record_required", False))
                    and isinstance(event_count, int)
                    and not isinstance(event_count, bool)
                    and isinstance(activation_count, int)
                    and not isinstance(activation_count, bool)
                    and isinstance(ack_through, int)
                    and not isinstance(ack_through, bool)
                    and event_count >= expected_events
                    and ack_through >= expected_events
                ):
                    # Legacy external agents do not know the terminal-record
                    # protocol. Keep their fixed progress contract for
                    # compatibility, while the current OS-native agent opts
                    # into the strict barrier explicitly.
                    if activation_count <= self._settled_activation_count:
                        continue
                    record.update(
                        {
                            "barrier_mode": "agent_progress",
                            "legacy_progress_only": True,
                            "barrier_settled": True,
                            "expected_event_count": expected_events,
                            "observed_event_count": event_count,
                            "observed_activation_count": activation_count,
                            "observed_ack_through": ack_through,
                        }
                    )
                    self._settled_activation_count = activation_count
                    break
            if not progress_supported and now >= fixed_deadline:
                record.update(
                    {
                        "barrier_mode": "fixed_duration",
                        "barrier_settled": None,
                    }
                )
                break
            if progress_supported and now >= adaptive_deadline:
                if process is not None and process.poll() is None:
                    self._terminate_process(process)
                record.update(
                    {
                        "barrier_mode": (
                            "activation_terminal"
                            if last_progress is not None
                            and bool(last_progress.get("terminal_record_required", False))
                            else "agent_progress"
                        ),
                        "barrier_settled": False,
                        "barrier_timeout": True,
                        "expected_event_count": expected_events,
                    }
                )
                if last_progress is not None:
                    record["observed_event_count"] = last_progress.get("event_count")
                    record["observed_activation_count"] = last_progress.get(
                        "activation_count"
                    )
                    record["observed_ack_through"] = last_progress.get("ack_through")
                return True
            time.sleep(0.1)
        return False

    def _wait_episode_exit_drain(
        self,
        *,
        process: subprocess.Popen[Any],
        episode_deadline: float,
    ) -> str | None:
        """Hold schedule completion until late OS/App effects are terminal.

        An Agent action can synchronously satisfy the task oracle and then
        cause another App or OS notification a moment later.  Per-window
        barriers cannot predict the length of that causal chain.  This final
        evaluator-side fence therefore waits until the strict Agent protocol
        reports every observed event ACKed, every activation terminal, and a
        stable idle watermark.  Only then may ``schedule_complete`` tell the
        Agent to exit.

        This is an execution/evaluation protocol.  It is not exposed in the
        public task or model prompt, and it does not add task-specific waits.
        """

        record: dict[str, Any] = {
            "step_id": "episode_exit_drain",
            "kind": "exit_drain",
        }
        started = time.monotonic()
        configured_timeout = float(
            os.environ.get("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S", "900")
        )
        if configured_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_AGENT_WINDOW_TIMEOUT_S_must_be_positive")
        activation_timeout = min(
            900.0,
            float(os.environ.get("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S", "900")),
        )
        if activation_timeout <= 0:
            raise ValueError("OSNATIVEWORLD_ACTIVATION_WATCHDOG_S_must_be_positive")
        quiescence_s = float(
            os.environ.get("OSNATIVEWORLD_EXIT_DRAIN_QUIESCENCE_S", "3")
        )
        if quiescence_s < 0:
            raise ValueError(
                "OSNATIVEWORLD_EXIT_DRAIN_QUIESCENCE_S_must_not_be_negative"
            )
        deadline = min(episode_deadline, started + configured_timeout)
        watchdog_activation_count = self._settled_activation_count
        watchdog_reset_count = 0
        stable_since: float | None = None
        stable_signature: tuple[Any, ...] | None = None
        last_progress: Mapping[str, Any] | None = None

        while True:
            now = time.monotonic()
            if process.poll() is not None:
                record.update(
                    {
                        "barrier_mode": "activation_terminal_quiescence",
                        "barrier_settled": False,
                        "agent_exited": True,
                        "elapsed_s": round(now - started, 3),
                    }
                )
                self._schedule_results.append(record)
                return "episode_exit_drain_agent_exited"
            if now >= deadline:
                self._terminate_process(process)
                record.update(
                    {
                        "barrier_mode": "activation_terminal_quiescence",
                        "barrier_settled": False,
                        "barrier_timeout": True,
                        "quiescence_s": quiescence_s,
                        "elapsed_s": round(now - started, 3),
                    }
                )
                if last_progress is not None:
                    record.update(self._progress_observation(last_progress))
                self._schedule_results.append(record)
                return "episode_exit_drain_timeout"

            progress = self._read_agent_progress()
            if progress is None:
                if self._last_settled_terminal is not None:
                    # Once an episode has entered the strict terminal protocol,
                    # a transient partial/atomic-replace read must not silently
                    # downgrade the final fence to legacy compatibility.
                    time.sleep(0.02)
                    continue
                # External agents that do not implement the benchmark
                # progress protocol retain compatibility with the historical
                # schedule-complete behavior.
                record.update(
                    {
                        "barrier_mode": "unsupported_compatibility",
                        "barrier_settled": None,
                        "elapsed_s": round(now - started, 3),
                    }
                )
                self._schedule_results.append(record)
                return None
            self._adopt_gui_poll_interval(progress)
            last_progress = progress
            activation_count = progress.get("activation_count")
            if (
                progress.get("terminal_record_required") is True
                and isinstance(activation_count, int)
                and not isinstance(activation_count, bool)
                and activation_count > watchdog_activation_count
            ):
                watchdog_activation_count = activation_count
                watchdog_reset_count += 1
                deadline = min(episode_deadline, now + activation_timeout)
                record.update(
                    {
                        "activation_watchdog_scope": "per_logical_activation",
                        "activation_watchdog_reset_count": watchdog_reset_count,
                        "activation_watchdog_latest_count": activation_count,
                    }
                )
            if self._is_periodic_poll_progress(progress):
                poll_count = progress.get("poll_count")
                if (
                    progress.get("agent_mode") == "gui_polling"
                    and progress.get("status") in {"idle", "complete"}
                    and progress.get("busy") is False
                    and isinstance(poll_count, int)
                    and not isinstance(poll_count, bool)
                    and poll_count >= self._settled_poll_count
                ):
                    # periodic_poll.v2 publishes busy=false only after a complete
                    # serialized poll. Requiring an additional wall-clock
                    # quiescence interval races the next configured poll and
                    # can deadlock whenever cadence < quiescence. The atomic
                    # completion record is the GUI baseline's drain proof;
                    # OS-native still uses the strict terminal ledger below.
                    record.update(
                        {
                            "barrier_mode": "periodic_poll_completion_drain",
                            "barrier_settled": True,
                            "poll_count": poll_count,
                            "poll_interval_seconds": progress.get(
                                "poll_interval_seconds"
                            ),
                            "poll_cadence_seconds": progress.get(
                                "poll_cadence_seconds"
                            ),
                            "event_payload_visible_to_agent": False,
                            "elapsed_s": round(now - started, 3),
                        }
                    )
                    self._schedule_results.append(record)
                    return None
                stable_since = None
                stable_signature = None
                time.sleep(0.05)
                continue
            if not bool(progress.get("terminal_record_required", False)):
                # Progress-only third-party agents cannot prove durable Core
                # commit/effect settlement.  Label, but do not silently claim,
                # the strict OS-native exit contract for them.
                record.update(
                    {
                        "barrier_mode": "legacy_progress_compatibility",
                        "barrier_settled": None,
                        **self._progress_observation(progress),
                        "elapsed_s": round(now - started, 3),
                    }
                )
                self._schedule_results.append(record)
                return None

            event_count = progress.get("event_count")
            activation_count = progress.get("activation_count")
            ack_through = progress.get("ack_through")
            delivered_through = progress.get("delivered_through", ack_through)
            operation_count = progress.get("operation_count", 0)
            numeric_values = (
                event_count,
                activation_count,
                ack_through,
                delivered_through,
                operation_count,
            )
            if any(
                isinstance(value, bool) or not isinstance(value, int)
                for value in numeric_values
            ):
                stable_since = None
                stable_signature = None
                time.sleep(0.05)
                continue

            assert isinstance(event_count, int)
            assert isinstance(activation_count, int)
            assert isinstance(ack_through, int)
            assert isinstance(delivered_through, int)
            assert isinstance(operation_count, int)
            terminal = self._read_terminal_record(
                expected_events=event_count,
                minimum_activation_count=max(1, activation_count),
            )
            terminal_settled = terminal is not None and all(
                terminal.get(field) is True
                for field in (
                    "operations_terminal",
                    "effects_settled",
                    "memory_committed",
                    "exit_drain_complete",
                )
            )
            terminal_activation_count = (
                int(terminal["activation_count"]) if terminal is not None else -1
            )
            ready = (
                progress.get("busy") is False
                and ack_through >= event_count
                and delivered_through <= ack_through
                and activation_count > 0
                and terminal_settled
                and terminal_activation_count >= activation_count
            )
            signature = (
                event_count,
                activation_count,
                ack_through,
                delivered_through,
                operation_count,
                terminal_activation_count,
            )
            if not ready:
                stable_since = None
                stable_signature = None
                time.sleep(0.05)
                continue
            if signature != stable_signature:
                stable_signature = signature
                stable_since = now
                time.sleep(0.05)
                continue
            assert stable_since is not None
            if now - stable_since < quiescence_s:
                time.sleep(0.05)
                continue

            self._settled_activation_count = max(
                self._settled_activation_count,
                terminal_activation_count,
            )
            self._last_settled_terminal = copy.deepcopy(dict(terminal))
            record.update(
                {
                    "barrier_mode": "activation_terminal_quiescence",
                    "barrier_settled": True,
                    "quiescence_s": quiescence_s,
                    **self._progress_observation(progress),
                    "terminal_record": copy.deepcopy(dict(terminal)),
                    "elapsed_s": round(now - started, 3),
                }
            )
            self._schedule_results.append(record)
            return None

    @staticmethod
    def _progress_observation(progress: Mapping[str, Any]) -> dict[str, Any]:
        return {
            "observed_event_count": progress.get("event_count"),
            "observed_activation_count": progress.get("activation_count"),
            "observed_ack_through": progress.get("ack_through"),
            "observed_delivered_through": progress.get("delivered_through"),
            "observed_operation_count": progress.get("operation_count"),
            "observed_busy": progress.get("busy"),
        }

    def _read_terminal_record(
        self,
        *,
        expected_events: int,
        minimum_activation_count: int,
        expected_public_event: Mapping[str, Any] | None = None,
    ) -> Mapping[str, Any] | None:
        """Return the latest strict terminal record that settles this window."""

        try:
            lines = self._terminal_record_path.read_text(encoding="utf-8").splitlines()
        except OSError:
            return None
        for line in reversed(lines):
            try:
                raw = json.loads(line)
            except json.JSONDecodeError:
                continue
            if not isinstance(raw, Mapping):
                continue
            if raw.get("protocol") != "osnativeworld.activation_terminal.v1":
                continue
            if raw.get("task_id") != self.task.task_id:
                continue
            if raw.get("episode_id") != self.manifest.episode_id:
                continue
            ack = raw.get("event_ack_through")
            if isinstance(ack, bool) or not isinstance(ack, int) or ack < expected_events:
                continue
            activation_count = raw.get("activation_count")
            if (
                isinstance(activation_count, bool)
                or not isinstance(activation_count, int)
                or activation_count < minimum_activation_count
            ):
                continue
            if (
                expected_public_event is not None
                and not self._terminal_matches_public_event(
                    raw,
                    expected_public_event,
                    source_aliases=self._public_source_aliases(
                        str(expected_public_event.get("source", ""))
                    ),
                )
            ):
                continue
            return raw
        return None

    def _public_source_aliases(self, source: str) -> tuple[str, ...]:
        """Return equivalent public identities for one Android event source.

        Scenario manifests use concrete package names because the evaluator
        injects Android broadcasts.  Event ingress intentionally presents the
        model with stable semantic App ids instead.  The terminal barrier must
        accept either representation without weakening any other part of the
        event identity check.
        """

        normalized = source.strip()
        aliases = {normalized} if normalized else set()
        for app_id, descriptor in self.catalog.apps.items():
            package = str(descriptor.get("package", "")).strip()
            app_aliases = {
                str(item).strip()
                for item in descriptor.get("aliases", [])
                if isinstance(item, str) and item.strip()
            }
            identities = {app_id, package, *app_aliases}
            if normalized in identities:
                aliases.update(identity for identity in identities if identity)
        return tuple(sorted(aliases))

    def _latest_public_event(self) -> Mapping[str, Any] | None:
        """Return the evaluator event whose activation this window awaits."""

        path = self.runner.public_events_path
        if path is None:
            return None
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except OSError:
            return None
        for line in reversed(lines):
            try:
                raw = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(raw, Mapping) and raw.get("record_type") == "public_world_event":
                payload = raw.get("payload", {})
                if not isinstance(payload, Mapping):
                    payload = {}
                return {
                    "event_id": raw.get("event_id"),
                    "event_type": raw.get("event_type"),
                    "source": raw.get("source"),
                    "title": payload.get("title", ""),
                    "text": payload.get("text", ""),
                }
        return None

    @staticmethod
    def _terminal_matches_public_event(
        terminal: Mapping[str, Any],
        expected: Mapping[str, Any],
        *,
        source_aliases: Sequence[str] = (),
    ) -> bool:
        """Match one terminal activation to the actual public world event.

        Agent/App effects may emit additional notifications between evaluator
        transitions.  ACK and activation counts therefore cannot identify the
        window by themselves.  The current Agent includes its public trigger
        event projection in the terminal record so the evaluator can wait for
        the relevant notification rather than an unrelated effect callback.
        """

        trigger_events = terminal.get("trigger_events")
        if not isinstance(trigger_events, list):
            return False
        expected_type = str(expected.get("event_type", "")).strip()
        if expected_type == "notification_posted":
            expected_type = "notification"
        expected_source = str(expected.get("source", "")).strip()
        accepted_sources = {
            source.strip()
            for source in (expected_source, *source_aliases)
            if isinstance(source, str) and source.strip()
        }
        expected_title = str(expected.get("title", "")).strip()
        expected_text = str(expected.get("text", "")).strip()
        for trigger in trigger_events:
            if not isinstance(trigger, Mapping):
                continue
            trigger_type = str(trigger.get("event_type", "")).strip()
            trigger_source = str(trigger.get("source", "")).strip()
            trigger_title = str(trigger.get("title", "")).strip()
            trigger_text = str(trigger.get("text", "")).strip()
            if expected_type and trigger_type != expected_type:
                continue
            if accepted_sources and trigger_source not in accepted_sources:
                continue
            if expected_title and trigger_title != expected_title:
                continue
            if expected_text and trigger_text != expected_text:
                continue
            return True
        return False

    def _read_agent_progress(self) -> Mapping[str, Any] | None:
        try:
            raw = json.loads(self._agent_progress_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return None
        if not isinstance(raw, Mapping):
            return None
        if raw.get("protocol") != "osnativeworld.agent_progress.v1":
            return None
        if raw.get("task_id") != self.task.task_id:
            return None
        if raw.get("episode_id") != self.manifest.episode_id:
            return None
        return raw

    def _evaluate_outcome(self, *, world_error: str | None) -> dict[str, Any]:
        try:
            final_snapshot = self.adapter.snapshot()
            self._write_json(
                self.world_dir / "canonical_final_state.json",
                final_snapshot,
            )
            state_mismatches = self._predicate_mismatches_from_snapshot(
                self.task.outcome_predicates,
                final_snapshot,
            )
            canonical_state_hash = hashlib.sha256(
                json.dumps(
                    final_snapshot,
                    ensure_ascii=False,
                    separators=(",", ":"),
                    sort_keys=True,
                ).encode("utf-8")
            ).hexdigest()
        except Exception as exc:
            state_mismatches = [{"error": f"outcome_snapshot_failed:{type(exc).__name__}:{exc}"}]
            canonical_state_hash = None
        checkpoint_map = {
            result.checkpoint_id: result for result in self.runner.checkpoint_results
        }
        checkpoint_failures = []
        for checkpoint_id in self.task.required_world_checkpoints:
            result = checkpoint_map.get(checkpoint_id)
            if result is None:
                checkpoint_failures.append({"checkpoint_id": checkpoint_id, "reason": "missing"})
            elif not result.passed:
                checkpoint_failures.append(
                    {
                        "checkpoint_id": checkpoint_id,
                        "reason": "failed",
                        "mismatches": list(result.mismatches),
                    }
                )
        guard_failures = [
            item
            for item in self._schedule_results
            if item["kind"] in {"assert_state", "assert_intervention"}
            and not item.get("passed", False)
        ]
        intervention_snapshot = self._intervention_snapshot()
        intervention_mismatches = self._predicate_mismatches_from_snapshot(
            self.task.intervention_predicates,
            intervention_snapshot,
        )
        passed = (
            world_error is None
            and self.runner.status != WorldStatus.FAILED
            and not state_mismatches
            and not checkpoint_failures
            and not guard_failures
            and not intervention_mismatches
        )
        return {
            "passed": passed,
            "world_error": world_error,
            "state_mismatches": state_mismatches,
            "canonical_state_hash": canonical_state_hash,
            "checkpoint_failures": checkpoint_failures,
            "guard_failures": guard_failures,
            "intervention_snapshot": intervention_snapshot,
            "intervention_mismatches": intervention_mismatches,
        }

    def _intervention_snapshot(self) -> dict[str, Any]:
        """Return evaluator-only counts of observable activation outcomes.

        OS-native runs publish the strict terminal ledger.  The GUI polling
        baseline intentionally has no OS terminal commit, so it is evaluated
        from the same runtime's ``activation_result`` trace records.  Choosing
        one source avoids double-counting OS-native activations, whose result
        is present in both artifacts.
        """

        trace_records: list[dict[str, Any]] = []
        for path in sorted(self.agent_dir.glob("*/model_trace/*.jsonl")):
            trace_records.extend(self._read_jsonl_records(path))

        terminal_records = self._read_jsonl_records(self._terminal_record_path)
        valid_terminals = [
            item
            for item in terminal_records
            if item.get("protocol") == "osnativeworld.activation_terminal.v1"
            and item.get("task_id") == self.task.task_id
            and item.get("episode_id") == self.manifest.episode_id
            and item.get("status") == "terminal"
        ]
        if valid_terminals:
            records = valid_terminals
            source = "activation_terminal_ledger"
        else:
            records = [
                item
                for item in trace_records
                if item.get("record_type") == "activation_result"
            ]
            source = "runtime_trace" if records else "none"

        counts = {
            "silent": 0,
            "advice": 0,
            "ask": 0,
            "act": 0,
            "unknown": 0,
            "total": len(records),
            "action_attempted": 0,
        }
        for record in records:
            outcome = str(
                record.get("intervention_class")
                or record.get("decision")
                or "unknown"
            )
            if outcome not in {"silent", "advice", "ask", "act"}:
                outcome = "unknown"
            counts[outcome] += 1
            if (
                record.get("action_attempted") is True
                or (
                    "action_attempted" not in record
                    and outcome == "act"
                )
            ):
                counts["action_attempted"] += 1
        successful_tool_calls: dict[tuple[str, str], Mapping[str, Any]] = {}
        for record in trace_records:
            if record.get("record_type") != "tool_batch_result":
                continue
            calls = record.get("calls", [])
            if not isinstance(calls, list):
                continue
            for call in calls:
                if not isinstance(call, Mapping) or call.get("status") != "succeeded":
                    continue
                tool_name = str(call.get("tool_name", ""))
                if tool_name not in {"user_notify", "user_ask"}:
                    continue
                call_id = str(call.get("call_id", ""))
                successful_tool_calls.setdefault((tool_name, call_id), call)
        notify_calls = [
            call
            for (tool_name, _), call in successful_tool_calls.items()
            if tool_name == "user_notify"
        ]
        ask_calls = [
            call
            for (tool_name, _), call in successful_tool_calls.items()
            if tool_name == "user_ask"
        ]

        def successful_texts(calls: Sequence[Mapping[str, Any]]) -> list[str]:
            texts: list[str] = []
            for call in calls:
                arguments = call.get("arguments", {})
                if not isinstance(arguments, Mapping):
                    continue
                text = arguments.get("text")
                if isinstance(text, str) and text.strip():
                    texts.append(text.strip())
            return texts

        return {
            "interventions": {**counts, "source": source},
            "tools": {
                "user_notify_succeeded": len(notify_calls),
                "user_ask_succeeded": len(ask_calls),
                # Evaluator-only evidence from successful calls. Expected
                # clauses stay in the private TaskSpec and never enter
                # ``public/task.json`` or the Agent prompt.
                "user_notify_texts": successful_texts(notify_calls),
                "user_ask_texts": successful_texts(ask_calls),
            },
        }

    @staticmethod
    def _read_jsonl_records(path: Path) -> list[dict[str, Any]]:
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

    def _predicate_mismatches(self, predicates: Sequence[StatePredicate]) -> list[dict[str, Any]]:
        snapshot = self.adapter.snapshot()
        return self._predicate_mismatches_from_snapshot(predicates, snapshot)

    @staticmethod
    def _predicate_mismatches_from_snapshot(
        predicates: Sequence[StatePredicate],
        snapshot: Mapping[str, Any],
    ) -> list[dict[str, Any]]:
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

    @staticmethod
    def _terminate_process(process: subprocess.Popen[Any]) -> None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)

    @staticmethod
    def _write_json(path: Path, payload: Mapping[str, Any]) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_suffix(path.suffix + ".tmp")
        temporary.write_text(
            json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        temporary.replace(path)
