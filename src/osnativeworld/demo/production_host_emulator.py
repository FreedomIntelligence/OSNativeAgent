from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import time
import uuid
from dataclasses import asdict
from pathlib import Path
from typing import Any, Callable

from osnativeworld.android_bridge import AndroidEventStream, AndroidSystemBridge
from osnativeworld.core import IntentStore
from osnativeworld.demo.android_instruction_ingress import (
    ACTIVITY,
    INPUT_ID,
    SAVED_TEXT,
    STATUS_ID,
    SUBMIT_ID,
    _capture_screen,
    _dump_ui,
    _node_by_id,
    _shell,
    _tap_node,
    _wait_for,
)
from osnativeworld.model_config import ModelConfig
from osnativeworld.production_host import (
    AndroidProductionConfig,
    build_android_production_runner,
)


DEFAULT_INSTRUCTION = (
    "Watch the real battery across restarts and stay silent while only inspecting state"
)
SAFE_MODEL_TOOLS = (
    "intent_list",
    "intent_get",
    "intent_update_notes",
    "os_get_time",
    "os_get_network_state",
    "os_get_battery_state",
    "os_get_permission_state",
    "os_get_focus_state",
)


def _run(
    adb: str,
    serial: str,
    *args: str,
    timeout: float = 30.0,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [adb, "-s", serial, *args],
        check=True,
        capture_output=True,
        text=True,
        timeout=timeout,
    )


def _reset_harness(
    adb: str,
    serial: str,
    status: AndroidEventStream,
    token: str,
) -> dict[str, Any]:
    _shell(
        adb,
        serial,
        "am",
        "broadcast",
        "-n",
        "com.dynamicworld.harness/.HarnessCommandReceiver",
        "-a",
        "com.dynamicworld.harness.RESET",
        "--es",
        "reset_token",
        token,
    )
    return _wait_for(
        lambda: (
            state
            if (state := status.reset_status()).get("reset_generation") == token
            else None
        ),
        f"Harness reset {token}",
    )


def _start_monitor(
    adb: str,
    serial: str,
    system: AndroidSystemBridge,
) -> dict[str, Any]:
    del adb, serial
    started = system.monitor_start()
    if started.get("ok") is not True:
        raise RuntimeError(f"framework_monitor_start_failed:{started}")
    return _wait_for(
        lambda: (
            state
            if (
                (state := system.monitor_status()).get("running") is True
                and state.get("receiver_registered") is True
            )
            else None
        ),
        "framework system-state monitor",
    )


def _wait_for_battery(
    system: AndroidSystemBridge,
    expected_level: int,
) -> dict[str, Any]:
    return _wait_for(
        lambda: (
            state
            if (
                (state := system.get_state()).get("ok") is True
                and state.get("battery_level") == expected_level
                and state.get("battery_charging") is False
            )
            else None
        ),
        f"framework battery level {expected_level}",
    )


def _submit_visible_instruction(
    adb: str,
    serial: str,
    instruction: str,
    output_dir: Path,
) -> bool:
    if not instruction or any(
        not (character.isascii() and (character.isalnum() or character == " "))
        for character in instruction
    ):
        raise ValueError("production smoke instruction must use ASCII letters and spaces")

    _shell(adb, serial, "am", "start", "-W", "-n", ACTIVITY)
    initial_path = output_dir / "instruction_initial.xml"
    filled_path = output_dir / "instruction_filled.xml"
    saved_path = output_dir / "instruction_saved.xml"
    initial = _wait_for(
        lambda: (
            root
            if _node_by_id(root := _dump_ui(adb, serial, initial_path), INPUT_ID)
            is not None
            else None
        ),
        "visible production instruction Activity",
    )
    input_node = _node_by_id(initial, INPUT_ID)
    if input_node is None:
        raise RuntimeError("production_instruction_input_missing")
    _tap_node(adb, serial, input_node)
    _shell(adb, serial, "input", "text", instruction.replace(" ", "%s"))
    _shell(adb, serial, "input", "keyevent", "KEYCODE_BACK")
    filled = _dump_ui(adb, serial, filled_path)
    filled_input = _node_by_id(filled, INPUT_ID)
    if filled_input is None or filled_input.attrib.get("text") != instruction:
        raise RuntimeError("production_instruction_visible_text_mismatch")
    submit = _node_by_id(filled, SUBMIT_ID)
    if submit is None or submit.attrib.get("clickable") != "true":
        raise RuntimeError("production_instruction_submit_unavailable")
    _tap_node(adb, serial, submit)
    _wait_for(
        lambda: (
            root
            if (
                (node := _node_by_id(
                    root := _dump_ui(adb, serial, saved_path),
                    STATUS_ID,
                )) is not None
                and node.attrib.get("text") == SAVED_TEXT
            )
            else None
        ),
        "durable visible production instruction receipt",
    )
    return _capture_screen(adb, serial, output_dir / "instruction_saved.png")


def _git_provenance(project_root: Path) -> tuple[str, bool]:
    commit = subprocess.run(
        ["git", "rev-parse", "HEAD"],
        cwd=project_root,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    dirty = bool(subprocess.run(
        ["git", "status", "--porcelain"],
        cwd=project_root,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip())
    return commit, dirty


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _with_runner(
    config: AndroidProductionConfig,
    model: ModelConfig,
    operation: Callable[[Any], Any],
) -> Any:
    runner = build_android_production_runner(config, model_config=model)
    try:
        return operation(runner)
    finally:
        runner.close()


def run(args: argparse.Namespace) -> dict[str, Any]:
    project_root = Path(args.project_root).expanduser().resolve()
    run_id = time.strftime("%Y%m%d_%H%M%S") + "_" + uuid.uuid4().hex[:8]
    output_dir = Path(args.output_dir).expanduser().resolve() / run_id
    output_dir.mkdir(parents=True, exist_ok=False)
    status = AndroidEventStream(adb=args.adb, serial=args.serial)
    system = AndroidSystemBridge(adb=args.adb, serial=args.serial)
    model = ModelConfig.from_env(dotenv_path=project_root / ".env")
    db_path = output_dir / "production_core.db"
    config = AndroidProductionConfig(
        db_path=db_path,
        dotenv_path=project_root / ".env",
        primary_session_id="android_primary_session_v1",
        deployment_id=f"emulator-smoke-{run_id}",
        serial=args.serial,
        adb=args.adb,
        poll_interval_seconds=0,
        step_budget=args.step_budget,
        deadline_ms=args.deadline_ms,
        max_consecutive_error_cycles=3,
        allowed_tools=SAFE_MODEL_TOOLS,
    )

    _run(args.adb, args.serial, "get-state")
    _shell(args.adb, args.serial, "am", "force-stop", "com.dynamicworld.harness")
    battery_overridden = False
    cleanup_complete = False
    try:
        battery_overridden = True
        _shell(args.adb, args.serial, "dumpsys", "battery", "unplug")
        # Android 14 emulator images may retain the AC/status fields after
        # `unplug`; set every charging transport and the discharge status
        # explicitly so the framework callback has one deterministic shape.
        _shell(args.adb, args.serial, "dumpsys", "battery", "set", "ac", "0")
        _shell(args.adb, args.serial, "dumpsys", "battery", "set", "usb", "0")
        _shell(args.adb, args.serial, "dumpsys", "battery", "set", "wireless", "0")
        _shell(args.adb, args.serial, "dumpsys", "battery", "set", "status", "3")
        _shell(args.adb, args.serial, "dumpsys", "battery", "set", "level", "100")
        _start_monitor(args.adb, args.serial, system)
        _wait_for_battery(system, 100)
        # Let the sticky framework callback settle, then clear its baseline row.
        time.sleep(1.0)
        reset = _reset_harness(
            args.adb,
            args.serial,
            status,
            f"production_host_start_{run_id}",
        )
        monitor_after_reset = system.monitor_status()
        if (
            monitor_after_reset.get("running") is not True
            or monitor_after_reset.get("receiver_registered") is not True
        ):
            raise RuntimeError("framework_monitor_not_stable_after_reset")

        screenshot = _submit_visible_instruction(
            args.adb,
            args.serial,
            args.instruction,
            output_dir,
        )

        first_report = _with_runner(
            config,
            model,
            lambda runner: runner.run(max_cycles=1),
        )
        if first_report.error_count or first_report.activations != 1:
            raise RuntimeError(f"initial_production_activation_failed:{first_report}")

        restart_report = _with_runner(
            config,
            model,
            lambda runner: runner.run(max_cycles=1),
        )
        if restart_report.error_count:
            raise RuntimeError(f"production_restart_failed:{restart_report}")

        _shell(
            args.adb,
            args.serial,
            "dumpsys",
            "battery",
            "set",
            "level",
            str(args.low_battery_level),
        )
        _wait_for_battery(system, args.low_battery_level)

        def run_world(runner: Any) -> Any:
            return runner.run(max_cycles=args.world_cycles)

        world_report = _with_runner(config, model, run_world)
        if world_report.error_count or world_report.activations < 1:
            raise RuntimeError(f"production_world_activation_failed:{world_report}")

        # One final startup validates that both Android cursor identities resume
        # against the same durable Core/reset epoch after world ACK progress.
        _with_runner(config, model, lambda runner: runner.start())

        store = IntentStore(db_path)
        try:
            session_id = config.primary_session_id
            intents = store.list_intents(session_id)
            events = store.list_events(session_id)
            runs = store.list_run_results(session_id)
            target_events = [
                event
                for event in events
                if (
                    event.event_type == "system_state_changed"
                    and event.source == "android.framework.battery"
                    and isinstance(event.fields.get("payload"), dict)
                    and event.fields["payload"].get("battery_level")
                    == args.low_battery_level
                )
            ]
            if len(intents) != 1 or not target_events:
                raise RuntimeError("production_core_state_missing_instruction_or_world_event")
            target_event_ids = {event.event_id for event in target_events}
            world_activation_ids: list[str] = []
            instruction_activation_ids: list[str] = []
            for item in runs:
                snapshot = store.load_snapshot(session_id, str(item["activation_id"]))
                if snapshot is None:
                    raise RuntimeError("production_run_missing_snapshot")
                snapshot_events = [
                    event
                    for event in snapshot.get("events", [])
                    if isinstance(event, dict)
                ]
                if any(
                    event.get("event_type") == "user_instruction"
                    for event in snapshot_events
                ):
                    instruction_activation_ids.append(str(item["activation_id"]))
                if any(
                    event.get("event_id") in target_event_ids
                    for event in snapshot_events
                ):
                    world_activation_ids.append(str(item["activation_id"]))
            if not world_activation_ids:
                raise RuntimeError("production_world_event_missing_run")
            if len(set(instruction_activation_ids)) != 1:
                raise RuntimeError("production_instruction_replayed_after_restart")
            if store.list_questions(session_id) or store.list_operations(session_id):
                raise RuntimeError("read_only_production_smoke_created_external_effect")
            bindings = store.list_android_transport_bindings()
            if len(bindings) != 2:
                raise RuntimeError("production_transport_epoch_not_bound")
            dead_letters = store.list_android_user_dead_letters()
            world_dead_letters = store.list_android_world_dead_letters()
            if dead_letters or world_dead_letters:
                raise RuntimeError("production_smoke_created_unexpected_dead_letter")
            ingress_barriers = store.list_android_world_ingress_barriers()
            target_barriers = [
                item
                for item in ingress_barriers
                if item["world_event_id"] in target_event_ids
            ]
            if len(target_barriers) != 1:
                raise RuntimeError("production_world_event_missing_frozen_barrier")
            if any(item["status"] != "core_settled" for item in ingress_barriers):
                raise RuntimeError("production_world_barrier_not_core_settled")
            if int(target_barriers[0]["frozen_user_sequence"]) < 1:
                raise RuntimeError("production_world_barrier_missed_instruction_watermark")
            core_cursor = store.get_event_cursor(session_id, config.core_cursor_id)
            core_state = {
                "intent_id": intents[0].intent_id,
                "intent_lifecycle": intents[0].lifecycle.value,
                "event_count": len(events),
                "event_types": [event.event_type for event in events],
                "run_count": len(runs),
                "run_statuses": [item["status"] for item in runs],
                "run_decisions": [item["decision"] for item in runs],
                "instruction_activation_ids": sorted(set(instruction_activation_ids)),
                "world_event_ids": sorted(target_event_ids),
                "world_activation_ids": world_activation_ids,
                "core_cursor": core_cursor,
                "transport_bindings": bindings,
                "world_ingress_barrier_count": len(ingress_barriers),
                "world_ingress_barriers": ingress_barriers,
                "target_world_frozen_user_sequence": int(
                    target_barriers[0]["frozen_user_sequence"]
                ),
                "user_dead_letter_count": len(dead_letters),
                "world_dead_letter_count": len(world_dead_letters),
            }
        finally:
            store.close()

        git_commit, git_dirty = _git_provenance(project_root)
        fingerprint = _shell(args.adb, args.serial, "getprop", "ro.build.fingerprint")
        summary = {
            "ok": True,
            "real_android": True,
            "real_model": True,
            "run_id": run_id,
            "artifact_dir": str(output_dir),
            "instruction_transport": "visible_explicit_activity_edittext",
            "hidden_intent_text_extras_used": False,
            "instruction": args.instruction,
            "safe_model_tools": list(SAFE_MODEL_TOOLS),
            "initial_report": asdict(first_report),
            "restart_report": asdict(restart_report),
            "world_report": asdict(world_report),
            "core": core_state,
            "model": model.public_dict(),
            "reset_generation": reset["reset_generation"],
            "reset_epoch": reset["reset_epoch"],
            "instruction_screenshot_captured": screenshot,
            "battery_baseline": 100,
            "battery_trigger": args.low_battery_level,
            "external_effect_count": 0,
            "git_commit": git_commit,
            "git_dirty": git_dirty,
            "android_build_fingerprint": fingerprint,
            "core_db_sha256": _sha256(db_path),
        }

        _shell(args.adb, args.serial, "dumpsys", "battery", "reset")
        battery_overridden = False
        time.sleep(1.0)
        cleanup = _reset_harness(
            args.adb,
            args.serial,
            status,
            f"production_host_cleanup_{run_id}",
        )
        cleanup_monitor = _start_monitor(args.adb, args.serial, system)
        summary.update({
            "cleanup_reset_generation": cleanup["reset_generation"],
            "cleanup_reset_epoch": cleanup["reset_epoch"],
            "cleanup_monitor_running": cleanup_monitor.get("running") is True,
        })
        cleanup_complete = True
        (output_dir / "summary.json").write_text(
            json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True))
        return summary
    finally:
        if battery_overridden:
            try:
                _shell(args.adb, args.serial, "dumpsys", "battery", "reset")
            except Exception:
                pass
        if not cleanup_complete:
            try:
                _shell(
                    args.adb,
                    args.serial,
                    "am",
                    "force-stop",
                    "com.dynamicworld.harness",
                )
                _start_monitor(args.adb, args.serial, system)
            except Exception:
                pass


def main() -> None:
    parser = argparse.ArgumentParser(
        description=(
            "Visible Android instruction -> persistent production host -> "
            "restart -> real framework event -> fresh model activation"
        ),
    )
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--project-root", default=".")
    parser.add_argument(
        "--output-dir",
        default=".agent/demos/production_host_emulator",
    )
    parser.add_argument("--instruction", default=DEFAULT_INSTRUCTION)
    parser.add_argument("--low-battery-level", type=int, default=17)
    parser.add_argument("--world-cycles", type=int, default=5)
    parser.add_argument("--step-budget", type=int, default=6)
    parser.add_argument("--deadline-ms", type=int, default=90_000)
    args = parser.parse_args()
    if not 1 <= args.low_battery_level <= 99:
        raise ValueError("low_battery_level_must_be_between_1_and_99")
    if args.world_cycles < 1:
        raise ValueError("world_cycles_must_be_positive")
    run(args)


if __name__ == "__main__":
    main()
