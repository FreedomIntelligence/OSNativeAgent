from __future__ import annotations

import json
import os
import time
from dataclasses import replace
from pathlib import Path
from typing import Any, Mapping

from osnativeworld.benchmark.budget import EpisodeBudgetExceeded, EpisodeBudgetLedger
from osnativeworld.benchmark.experiment import (
    declaration_path_from_env,
    write_agent_declaration,
)
from osnativeworld.benchmark.scenario_clock import read_scenario_clock
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.mobileclaw import (
    MOBILECLAW_ACTION_MANIFEST,
    MOBILECLAW_ADAPTER_VERSION,
    MOBILECLAW_COORDINATE_SCALE_MODE,
    MOBILECLAW_MODEL,
    MOBILECLAW_SCREENSHOT_LONGEST_SIDE,
    MobileClawHarness,
    inspect_external_mobileclaw,
)

from .current_gui_polling import (
    DEFAULT_GUI_POLL_INTERVAL_SECONDS,
    GuiPollingSchedule,
    _compressed_poll_cadence_seconds,
    _next_poll_after_completion,
    _poll_progress,
    _read_periodic_poll_gate,
    _read_world_mutation_barrier,
)
from .current_osnative import (
    _activation_step_budget,
    _episode_status,
    _initialize_harness,
    _load_public_task,
    _normalize_foreground_to_home,
    _process_generation,
    _project_root,
    _required_env,
    _resume_harness,
)


MOBILECLAW_AGENT_VERSION = MOBILECLAW_ADAPTER_VERSION


def _mobileclaw_model_config(dotenv_path: Path) -> ModelConfig:
    # The harness identity fixes the model while credentials may come from the
    # normal dotenv file or the launching process. Only model-related keys are
    # forwarded; unrelated host environment is not parsed as model config.
    forwarded = {
        key: os.environ[key]
        for key in (
            "OPENAI_BASE_URL",
            "OPENAI_API_KEY",
            "OPENAI_API_FORMAT",
            "OSNATIVEWORLD_MODEL_TIMEOUT",
            "OSNATIVEWORLD_MODEL_RETRIES",
        )
        if os.environ.get(key, "").strip()
    }
    forwarded["OPENAI_MODEL"] = MOBILECLAW_MODEL
    return replace(
        ModelConfig.from_env(dotenv_path=dotenv_path, environ=forwarded),
        model=MOBILECLAW_MODEL,
        api_format="chat_completions",
        max_tokens=None,
    )


def _mobileclaw_root(project_root: Path) -> Path:
    configured = os.environ.get("OSNATIVEWORLD_MOBILECLAW_ROOT", "").strip()
    return (
        Path(configured).expanduser().resolve()
        if configured
        else (project_root / "relatedwork" / "MobileClaw").resolve()
    )


def _prompt_manifest(info: Mapping[str, Any]) -> dict[str, Any]:
    return {
        "adapter": MOBILECLAW_AGENT_VERSION,
        "upstream": "MobileClaw",
        "upstream_revision": info["revision"],
        "upstream_task_and_device_prompt_sha256": info["task_prompt_sha256"],
        "outer_loop": "MobileClaw AutoAgent.task_step",
        "gui_loop": "MobileClaw DeviceControllerBase.device_use_step",
        "benchmark_task_wrapper": "osdynamicworld.longitudinal_poll.v1",
        "poll_interval_contract": "first_invocation_working_memory_file.v1",
        "default_logical_poll_interval_seconds": DEFAULT_GUI_POLL_INTERVAL_SECONDS,
    }


def main() -> int:
    task_path = Path(_required_env("OSNATIVEWORLD_TASK_FILE")).resolve()
    artifact_root = Path(_required_env("OSNATIVEWORLD_ARTIFACT_DIR")).resolve()
    episode_id = _required_env("OSNATIVEWORLD_EPISODE_ID")
    serial = _required_env("ADB_SERIAL")
    task = _load_public_task(task_path)
    task_id = str(task.get("task_id", "benchmark_task")).strip() or "benchmark_task"
    process_generation = _process_generation()
    task_budget = task.get("agent_budget", {})
    configured_model_calls = int(
        task_budget.get("max_steps", 100)
        if isinstance(task_budget, Mapping)
        else 100
    )
    max_steps_per_invocation = min(
        30,
        _activation_step_budget(configured_model_calls),
    )
    episode_watchdog_s = float(
        os.environ.get("OSNATIVEWORLD_EPISODE_WATCHDOG_S", "3600")
    )
    if episode_watchdog_s <= 0:
        raise RuntimeError("OSNATIVEWORLD_EPISODE_WATCHDOG_S_must_be_positive")

    default_poll_interval_s = GuiPollingSchedule._validated_interval(
        float(
            os.environ.get(
                "OSNATIVEWORLD_GUI_DEFAULT_POLL_INTERVAL_S",
                os.environ.get("OSNATIVEWORLD_GUI_POLL_INTERVAL_S", "300"),
            )
        ),
        field="default_poll_interval_seconds",
    )
    default_poll_cadence_s = float(
        os.environ.get("OSNATIVEWORLD_GUI_POLL_CADENCE_S", "0.25")
    )
    if default_poll_cadence_s <= 0:
        raise RuntimeError("OSNATIVEWORLD_GUI_POLL_CADENCE_S_must_be_positive")

    run_dir = artifact_root / "agent" / "mobileclaw"
    run_dir.mkdir(parents=True, exist_ok=True)
    progress_value = os.environ.get("OSNATIVEWORLD_AGENT_PROGRESS_FILE", "").strip()
    progress_path = Path(progress_value).resolve() if progress_value else None
    world_barrier_value = os.environ.get(
        "OSNATIVEWORLD_WORLD_MUTATION_BARRIER_FILE", ""
    ).strip()
    world_barrier_path = (
        Path(world_barrier_value).resolve() if world_barrier_value else None
    )
    world_barrier_supported = world_barrier_path is not None
    polling_gate_value = os.environ.get(
        "OSNATIVEWORLD_GUI_POLL_GATE_FILE",
        os.environ.get("OSNATIVEWORLD_FIXED_POLL_GATE_FILE", ""),
    ).strip()
    polling_gate_path = (
        Path(polling_gate_value).resolve() if polling_gate_value else None
    )
    polling_gate_supported = polling_gate_path is not None
    status_path = Path(
        os.environ.get(
            "OSNATIVEWORLD_EPISODE_STATUS_FILE",
            task_path.parent / "episode_status.json",
        )
    ).resolve()
    project_root = _project_root()
    dotenv_path = Path(
        os.environ.get("OSNATIVEWORLD_DOTENV", project_root / ".env")
    ).resolve()
    model = _mobileclaw_model_config(dotenv_path)
    mobileclaw_root = _mobileclaw_root(project_root)
    upstream_info = inspect_external_mobileclaw(mobileclaw_root)
    adb = os.environ.get("OSNATIVEWORLD_ADB", "").strip() or "adb"

    budget_path = Path(
        os.environ.get(
            "OSNATIVEWORLD_BUDGET_LEDGER_FILE",
            str(artifact_root / "agent" / "episode_budget.json"),
        )
    ).resolve()
    budget_ledger = EpisodeBudgetLedger(
        budget_path,
        system="mobileclaw",
        limits={"max_model_calls": configured_model_calls},
        resume_existing=True,
    )
    budget_snapshot = budget_ledger.snapshot()
    poll_count = int(budget_snapshot["counters"]["polls"])
    completed_poll_count = int(budget_snapshot["counters"]["activations"])
    polling_schedule = GuiPollingSchedule(
        default_interval_seconds=default_poll_interval_s,
        path=run_dir / "polling_schedule.json",
    )
    if poll_count > 0 and not polling_schedule.locked:
        polling_schedule.finalize_initial_turn(poll_count=1)

    def poll_cadence_seconds() -> float:
        return _compressed_poll_cadence_seconds(
            poll_interval_seconds=polling_schedule.interval_seconds,
            default_poll_interval_seconds=default_poll_interval_s,
            default_poll_cadence_seconds=default_poll_cadence_s,
        )

    declaration_path = declaration_path_from_env(run_dir / "experiment_agent.json")
    compatibility = upstream_info.public_dict()

    def publish_agent_declaration() -> None:
        write_agent_declaration(
            declaration_path,
            system="mobileclaw",
            model=model.public_dict(),
            prompt_manifest=_prompt_manifest(compatibility),
            tool_manifest=MOBILECLAW_ACTION_MANIFEST,
            poll_interval_seconds=polling_schedule.interval_seconds,
            default_poll_interval_seconds=default_poll_interval_s,
            runtime={
                "agent": MOBILECLAW_AGENT_VERSION,
                "model_config_source": "dotenv_or_process_credentials_fixed_model",
                "activation": "initial_task_then_periodic_harness_poll",
                "loop": "mobileclaw.autoagent+device_use_step.v0.3.1",
                "polling_policy": "agent_configured_periodic_polling",
                "logical_poll_gate": "evaluator_private_periodic_poll_gate.v1",
                "upstream_revision": compatibility["revision"],
                "device_transport": "mobileclaw_adb",
                "generated_python_execution": True,
                "coordinate_scale_mode": MOBILECLAW_COORDINATE_SCALE_MODE,
                "screenshot_longest_side": MOBILECLAW_SCREENSHOT_LONGEST_SIDE,
                "budget_accounting": "model_usage+adb_gui_actions",
                "default_logical_poll_interval_seconds": default_poll_interval_s,
                "logical_poll_interval_seconds": polling_schedule.interval_seconds,
                "poll_interval_source": polling_schedule.source,
                "poll_schedule_locked": polling_schedule.locked,
            },
        )

    publish_agent_declaration()
    started = time.monotonic()
    next_poll_at = started
    paused_world_generation: int | None = None
    world_barrier_generation = 0
    polling_gate_generation = 0
    permitted_poll_count: int | None = None
    logical_elapsed_seconds: float | None = None
    last_poll_completed_at_ms: int | None = None
    poll_summaries: list[dict[str, Any]] = []
    harness: MobileClawHarness | None = None
    _poll_progress(
        progress_path,
        task_id=task_id,
        episode_id=episode_id,
        status="starting",
        busy=True,
        poll_count=poll_count,
        model_activation_count=completed_poll_count,
        operation_count=0,
        poll_interval_seconds=polling_schedule.interval_seconds,
        default_poll_interval_seconds=default_poll_interval_s,
        poll_interval_source=polling_schedule.source,
        poll_schedule_locked=polling_schedule.locked,
        poll_cadence_seconds=poll_cadence_seconds(),
        world_mutation_barrier_supported=world_barrier_supported,
        polling_gate_supported=polling_gate_supported,
    )
    try:
        reset_token = f"benchmark_mobileclaw_{episode_id}_{task_id}"
        if process_generation == 1:
            _initialize_harness(adb, serial, reset_token)
            _normalize_foreground_to_home(adb, serial)
        else:
            _resume_harness(adb, serial, reset_token)
        harness = MobileClawHarness(
            mobileclaw_root=mobileclaw_root,
            model_config=model,
            serial=serial,
            adb=adb,
            run_dir=run_dir,
            budget_ledger=budget_ledger,
            max_steps=max_steps_per_invocation,
        )
        _poll_progress(
            progress_path,
            task_id=task_id,
            episode_id=episode_id,
            status="idle",
            busy=False,
            poll_count=poll_count,
            model_activation_count=completed_poll_count,
            operation_count=0,
            poll_interval_seconds=polling_schedule.interval_seconds,
            default_poll_interval_seconds=default_poll_interval_s,
            poll_interval_source=polling_schedule.source,
            poll_schedule_locked=polling_schedule.locked,
            poll_cadence_seconds=poll_cadence_seconds(),
            world_mutation_barrier_supported=world_barrier_supported,
            polling_gate_supported=polling_gate_supported,
        )
        while time.monotonic() - started < episode_watchdog_s:
            if _episode_status(status_path) == "schedule_complete":
                break
            if polling_gate_supported:
                polling_gate = _read_periodic_poll_gate(polling_gate_path)
                if polling_gate is None:
                    raise RuntimeError("benchmark_mobileclaw_periodic_poll_gate_invalid")
                gate_interval = float(polling_gate["poll_interval_seconds"])
                if abs(gate_interval - polling_schedule.interval_seconds) > 1e-9:
                    if poll_count <= 1 and polling_schedule.locked:
                        time.sleep(0.05)
                        continue
                    raise RuntimeError(
                        "benchmark_mobileclaw_periodic_poll_gate_interval_mismatch"
                    )
                gate_generation = int(polling_gate["generation"])
                if gate_generation < polling_gate_generation:
                    raise RuntimeError(
                        "benchmark_mobileclaw_periodic_poll_gate_generation_regressed"
                    )
                polling_gate_generation = gate_generation
                permitted_poll_count = int(polling_gate["permitted_poll_count"])
                logical_elapsed_seconds = float(
                    polling_gate["logical_elapsed_seconds"]
                )
                if poll_count > permitted_poll_count:
                    raise RuntimeError("benchmark_mobileclaw_periodic_poll_gate_overrun")

            world_barrier = _read_world_mutation_barrier(world_barrier_path)
            if world_barrier is not None:
                barrier_generation = int(world_barrier["generation"])
                if world_barrier["status"] == "pause":
                    world_barrier_generation = barrier_generation
                    if paused_world_generation != barrier_generation:
                        _poll_progress(
                            progress_path,
                            task_id=task_id,
                            episode_id=episode_id,
                            status="paused_for_world_mutation",
                            busy=False,
                            poll_count=poll_count,
                            model_activation_count=completed_poll_count,
                            operation_count=0,
                            poll_interval_seconds=polling_schedule.interval_seconds,
                            default_poll_interval_seconds=default_poll_interval_s,
                            poll_interval_source=polling_schedule.source,
                            poll_schedule_locked=polling_schedule.locked,
                            poll_cadence_seconds=poll_cadence_seconds(),
                            world_mutation_barrier_supported=world_barrier_supported,
                            world_mutation_barrier_generation=world_barrier_generation,
                            polling_gate_supported=polling_gate_supported,
                            polling_gate_generation=polling_gate_generation,
                            permitted_poll_count=permitted_poll_count,
                            logical_elapsed_seconds=logical_elapsed_seconds,
                            last_poll_completed_at_ms=last_poll_completed_at_ms,
                        )
                        paused_world_generation = barrier_generation
                    time.sleep(0.05)
                    continue
                if paused_world_generation is not None:
                    world_barrier_generation = barrier_generation
                    paused_world_generation = None
                    next_poll_at = _next_poll_after_completion(
                        time.monotonic(), poll_cadence_seconds()
                    )
                    _poll_progress(
                        progress_path,
                        task_id=task_id,
                        episode_id=episode_id,
                        status="idle",
                        busy=False,
                        poll_count=poll_count,
                        model_activation_count=completed_poll_count,
                        operation_count=0,
                        poll_interval_seconds=polling_schedule.interval_seconds,
                        default_poll_interval_seconds=default_poll_interval_s,
                        poll_interval_source=polling_schedule.source,
                        poll_schedule_locked=polling_schedule.locked,
                        poll_cadence_seconds=poll_cadence_seconds(),
                        world_mutation_barrier_supported=world_barrier_supported,
                        world_mutation_barrier_generation=world_barrier_generation,
                        polling_gate_supported=polling_gate_supported,
                        polling_gate_generation=polling_gate_generation,
                        permitted_poll_count=permitted_poll_count,
                        logical_elapsed_seconds=logical_elapsed_seconds,
                        last_poll_completed_at_ms=last_poll_completed_at_ms,
                    )
                    continue

            if (
                polling_gate_supported
                and permitted_poll_count is not None
                and poll_count >= permitted_poll_count
            ):
                time.sleep(0.05)
                continue
            now = time.monotonic()
            if now < next_poll_at:
                time.sleep(min(0.1, next_poll_at - now))
                continue
            current_poll_cadence_s = poll_cadence_seconds()
            next_poll_at = max(
                next_poll_at + current_poll_cadence_s,
                now + current_poll_cadence_s,
            )
            poll_count = budget_ledger.record_poll()
            activation_id = f"mobileclaw_poll_{poll_count:06d}"
            budget_ledger.record_activation(activation_id)
            _poll_progress(
                progress_path,
                task_id=task_id,
                episode_id=episode_id,
                status="polling",
                busy=True,
                poll_count=poll_count,
                model_activation_count=completed_poll_count,
                operation_count=0,
                poll_interval_seconds=polling_schedule.interval_seconds,
                default_poll_interval_seconds=default_poll_interval_s,
                poll_interval_source=polling_schedule.source,
                poll_schedule_locked=polling_schedule.locked,
                poll_cadence_seconds=current_poll_cadence_s,
                world_mutation_barrier_supported=world_barrier_supported,
                world_mutation_barrier_generation=world_barrier_generation,
                polling_gate_supported=polling_gate_supported,
                polling_gate_generation=polling_gate_generation,
                permitted_poll_count=permitted_poll_count,
                logical_elapsed_seconds=logical_elapsed_seconds,
                last_poll_completed_at_ms=last_poll_completed_at_ms,
            )
            before_calls = int(
                budget_ledger.snapshot()["counters"]["model_calls"]
            )
            actions = harness.execute_poll(
                str(task["instruction"]),
                task_time=read_scenario_clock(
                    Path(_required_env("OSNATIVEWORLD_SCENARIO_CLOCK_FILE")).resolve()
                ),
                poll_count=poll_count,
            )
            after_calls = int(
                budget_ledger.snapshot()["counters"]["model_calls"]
            )
            completed_poll_count += 1
            poll_summaries.append(
                {
                    "poll_count": poll_count,
                    "model_calls": after_calls - before_calls,
                    "history_items": len(actions),
                }
            )
            if poll_count == 1 and not polling_schedule.locked:
                selected_interval = harness.requested_poll_interval()
                if selected_interval is not None:
                    polling_schedule.configure(selected_interval, poll_count=1)
                polling_schedule.finalize_initial_turn(poll_count=1)
                publish_agent_declaration()
            last_poll_completed_at_ms = int(time.time() * 1000)
            _poll_progress(
                progress_path,
                task_id=task_id,
                episode_id=episode_id,
                status="idle",
                busy=False,
                poll_count=poll_count,
                model_activation_count=completed_poll_count,
                operation_count=0,
                poll_interval_seconds=polling_schedule.interval_seconds,
                default_poll_interval_seconds=default_poll_interval_s,
                poll_interval_source=polling_schedule.source,
                poll_schedule_locked=polling_schedule.locked,
                poll_cadence_seconds=poll_cadence_seconds(),
                world_mutation_barrier_supported=world_barrier_supported,
                world_mutation_barrier_generation=world_barrier_generation,
                polling_gate_supported=polling_gate_supported,
                polling_gate_generation=polling_gate_generation,
                permitted_poll_count=permitted_poll_count,
                logical_elapsed_seconds=logical_elapsed_seconds,
                last_poll_completed_at_ms=last_poll_completed_at_ms,
            )
            next_poll_at = _next_poll_after_completion(
                time.monotonic(), poll_cadence_seconds()
            )

        summary = {
            "schema_version": 1,
            "ok": _episode_status(status_path) == "schedule_complete",
            "task_id": task_id,
            "episode_id": episode_id,
            "serial": serial,
            "system": "mobileclaw",
            "model": model.public_dict(),
            "adapter": harness.compatibility_report(),
            "default_poll_interval_seconds": default_poll_interval_s,
            "poll_interval_seconds": polling_schedule.interval_seconds,
            "poll_interval_source": polling_schedule.source,
            "poll_schedule_locked": polling_schedule.locked,
            "poll_count": poll_count,
            "activation_count": completed_poll_count,
            "polls": poll_summaries,
            "budget": budget_ledger.snapshot(),
            "duration_s": round(time.monotonic() - started, 3),
        }
        (run_dir / "summary.json").write_text(
            json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        _poll_progress(
            progress_path,
            task_id=task_id,
            episode_id=episode_id,
            status="complete",
            busy=False,
            poll_count=poll_count,
            model_activation_count=completed_poll_count,
            operation_count=0,
            poll_interval_seconds=polling_schedule.interval_seconds,
            default_poll_interval_seconds=default_poll_interval_s,
            poll_interval_source=polling_schedule.source,
            poll_schedule_locked=polling_schedule.locked,
            poll_cadence_seconds=poll_cadence_seconds(),
            world_mutation_barrier_supported=world_barrier_supported,
            world_mutation_barrier_generation=world_barrier_generation,
            polling_gate_supported=polling_gate_supported,
            polling_gate_generation=polling_gate_generation,
            permitted_poll_count=permitted_poll_count,
            logical_elapsed_seconds=logical_elapsed_seconds,
            last_poll_completed_at_ms=last_poll_completed_at_ms,
        )
        print(json.dumps(summary, ensure_ascii=False, sort_keys=True), flush=True)
        return 0 if summary["ok"] else 1
    except EpisodeBudgetExceeded as exc:
        print(json.dumps({"ok": False, "error": str(exc)}), flush=True)
        return 2
    finally:
        if harness is not None:
            harness.stop()
        budget_ledger.finish()


if __name__ == "__main__":
    raise SystemExit(main())
