from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import time
import uuid
from pathlib import Path
from typing import Any, Callable

from osnativeworld.android_bridge import AndroidEventStream, AndroidSystemBridge
from osnativeworld.core import (
    ActivationBuilder,
    ActivationOrchestrator,
    Authorization,
    Decision,
    IntentLifecycle,
    IntentStore,
    IntentStoreEventStream,
    ProactiveScheduler,
    RunStatus,
    SchedulerRegistration,
    SessionIngress,
    ToolStatus,
)
from osnativeworld.core.tool_gateway import ToolGateway
from osnativeworld.intent_tools import register_intent_tools
from osnativeworld.model_config import ModelConfig
from osnativeworld.public_tools import register_user_tools
from osnativeworld.public_tools import _notification_request_fingerprint
from osnativeworld.runtimes import OSNativeModelRuntime
from osnativeworld.system_tools import register_system_tools


def _adb_shell(adb: str, serial: str, *args: str, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [adb, "-s", serial, "shell", *args],
        check=check,
        capture_output=True,
        text=True,
        timeout=30,
    )


def _wait_for(check: Callable[[], Any], label: str, timeout: float = 20.0) -> Any:
    deadline = time.monotonic() + timeout
    last: Any = None
    while time.monotonic() < deadline:
        last = check()
        if last:
            return last
        time.sleep(0.2)
    raise TimeoutError(f"timeout waiting for {label}: {last}")


def _capture_notification_shade(adb: str, serial: str, destination: Path) -> bool:
    _adb_shell(adb, serial, "cmd", "statusbar", "expand-notifications", check=False)
    time.sleep(1)
    capture = subprocess.run(
        [adb, "-s", serial, "exec-out", "screencap", "-p"],
        check=False,
        capture_output=True,
        timeout=30,
    )
    _adb_shell(adb, serial, "cmd", "statusbar", "collapse", check=False)
    if capture.returncode != 0 or not capture.stdout.startswith(b"\x89PNG"):
        return False
    destination.write_bytes(capture.stdout)
    return True


def _run_host(
    *args: str,
    check: bool = True,
    cwd: Path | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        list(args), check=check, capture_output=True, text=True, timeout=60, cwd=cwd,
    )


def _sha256_file(path: Path) -> str | None:
    if not path.is_file():
        return None
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _source_manifest(root: Path) -> dict[str, Any]:
    listed = subprocess.run(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"],
        check=True,
        capture_output=True,
        cwd=root,
        timeout=60,
    ).stdout.split(b"\0")
    files: dict[str, str] = {}
    aggregate = hashlib.sha256()
    for encoded in sorted(item for item in listed if item):
        relative = encoded.decode("utf-8", errors="surrogateescape")
        path = root / relative
        if not path.is_file():
            continue
        content = path.read_bytes()
        file_digest = hashlib.sha256(content).hexdigest()
        files[relative] = file_digest
        aggregate.update(len(encoded).to_bytes(8, "big"))
        aggregate.update(encoded)
        aggregate.update(len(content).to_bytes(8, "big"))
        aggregate.update(content)
    return {
        "schema_version": "osnativeworld.source-manifest.v1",
        "file_count": len(files),
        "source_tree_sha256": aggregate.hexdigest(),
        "files": files,
    }


def _provenance(
    args: argparse.Namespace,
    config: ModelConfig,
    run_dir: Path,
) -> dict[str, Any]:
    root = Path(__file__).resolve().parents[3]
    head = _run_host(
        "git", "rev-parse", "HEAD", check=False, cwd=root,
    ).stdout.strip()
    diff = _run_host("git", "diff", "--binary", check=False, cwd=root).stdout
    status = _run_host(
        "git", "status", "--porcelain=v1", "--untracked-files=all",
        check=False, cwd=root,
    ).stdout
    source_manifest = _source_manifest(root)
    source_manifest_path = run_dir / "source_manifest.json"
    source_manifest_path.write_text(
        json.dumps(source_manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    fingerprint = _adb_shell(
        args.adb, args.serial, "getprop", "ro.build.fingerprint",
    ).stdout.strip()
    package_dump = _adb_shell(
        args.adb, args.serial, "dumpsys", "package", "com.dynamicworld.harness",
    ).stdout
    version_code = next((
        line.strip().split()[0].split("=", 1)[1]
        for line in package_dump.splitlines() if "versionCode=" in line
    ), None)
    version_name = next((
        line.strip().split("=", 1)[1]
        for line in package_dump.splitlines() if line.strip().startswith("versionName=")
    ), None)
    apk = root / "apps/harness/app/build/outputs/apk/debug/app-debug.apk"
    return {
        "git_head": head or None,
        "git_dirty": bool(status.strip()),
        "git_diff_sha256": hashlib.sha256(
            diff.encode("utf-8", errors="surrogateescape")
        ).hexdigest(),
        "git_status_sha256": hashlib.sha256(
            status.encode("utf-8", errors="surrogateescape")
        ).hexdigest(),
        "source_manifest": str(source_manifest_path),
        "source_file_count": source_manifest["file_count"],
        "source_tree_sha256": source_manifest["source_tree_sha256"],
        "android_build_fingerprint": fingerprint,
        "harness_apk_path": str(apk),
        "harness_apk_sha256": _sha256_file(apk),
        "harness_version_code": version_code,
        "harness_version_name": version_name,
        "effective_model_api_format": config.api_format or "chat_completions",
    }


def _system_state_or_raise(bridge: AndroidSystemBridge) -> dict[str, Any]:
    state = bridge.get_state()
    if state.get("ok") is not True:
        raise RuntimeError(f"real Android system-state read failed: {state}")
    return state


def _battery_state_at(bridge: AndroidSystemBridge, level: int) -> dict[str, Any] | None:
    state = _system_state_or_raise(bridge)
    if int(state.get("battery_level", -1)) != level or state.get("battery_charging") is not False:
        return None
    return state


def _battery_event_at(stream: AndroidEventStream, level: int) -> dict[str, Any] | None:
    drained = stream.drain(max_events=100)
    if drained.get("ok") is not True:
        return None
    for event in reversed(drained.get("events", [])):
        payload = event.get("payload") or {}
        if (
            event.get("event_type") == "system_state_changed"
            and event.get("source_app") == "android.framework.battery"
            and payload.get("state_kind") == "battery"
            and int(payload.get("battery_level", -1)) == level
            and payload.get("battery_charging") is False
        ):
            return event
    return None


def _ensure_native_battery_baseline(
    bridge: AndroidSystemBridge,
    *,
    adb: str,
    serial: str,
    level: int,
    audit_sink: list[dict[str, Any]] | None = None,
) -> tuple[dict[str, Any], dict[str, Any]]:
    """Make the durable Android ledger end in the current baseline state.

    The Harness reset deliberately clears device events without restarting the
    long-running framework receiver.  Restarting that receiver causes Android's
    sticky ACTION_BATTERY_CHANGED broadcast to seed the real current state
    again.  A temporary cursor scans from sequence zero and provides a
    completion barrier, so the later low-battery callback can carry a genuine
    previous_battery_level even after an unrelated smoke reset.
    """

    probe = AndroidEventStream(adb=adb, serial=serial)
    latest_battery: dict[str, Any] | None = None
    monitor_status: dict[str, Any] | None = None
    primary_error: BaseException | None = None
    primary_traceback = None
    cleanup_errors: list[str] = []
    registered = False
    monitor_touched = False
    try:
        registration = probe.register(
            client_id=f"proactive-battery-baseline-{uuid.uuid4().hex}",
            max_events=500,
            start_sequence=0,
        )
        if registration.get("ok") is not True:
            raise RuntimeError(f"baseline event-stream registration failed: {registration}")
        registered = True

        before = bridge.monitor_status()
        before_callback = int(before.get("last_callback_at", 0))
        before_started = int(before.get("service_started_at", 0))
        monitor_touched = True
        stopped = bridge.monitor_stop()
        if stopped.get("ok") is not True:
            raise RuntimeError(f"Android system monitor stop failed: {stopped}")
        _wait_for(
            lambda: (
                status
                if (status := bridge.monitor_status()).get("running") is False
                else None
            ),
            "Android system-state monitor stop",
        )
        started = bridge.monitor_start()
        if started.get("ok") is not True:
            raise RuntimeError(f"Android system monitor restart failed: {started}")
        monitor_status = _wait_for(
            lambda: (
                status
                if (status := bridge.monitor_status()).get("running") is True
                and status.get("receiver_registered") is True
                and (
                    int(status.get("last_callback_at", 0)) > before_callback
                    or (
                        int(status.get("service_started_at", 0)) > before_started
                        and int(status.get("last_callback_at", 0))
                        >= int(status.get("service_started_at", 0))
                    )
                )
                else None
            ),
            "fresh native battery baseline callback",
        )

        def ledger_has_baseline() -> dict[str, Any] | None:
            nonlocal latest_battery
            drained = probe.drain(max_events=500)
            if drained.get("ok") is not True:
                return None
            events = list(drained.get("events", []))
            for event in events:
                payload = event.get("payload") or {}
                if (
                    event.get("event_type") == "system_state_changed"
                    and event.get("source_app") == "android.framework.battery"
                    and payload.get("state_kind") == "battery"
                ):
                    latest_battery = event
            if events:
                acknowledged = probe.ack(int(drained["next_sequence"]))
                if acknowledged.get("ok") is not True:
                    raise RuntimeError(f"baseline event-stream ACK failed: {acknowledged}")
            if drained.get("has_more"):
                return None
            payload = (latest_battery or {}).get("payload") or {}
            if (
                int(payload.get("battery_level", -1)) == level
                and payload.get("battery_charging") is False
            ):
                return latest_battery
            return None

        latest_battery = _wait_for(
            ledger_has_baseline,
            "durable native battery baseline event",
        )
    except BaseException as exc:
        primary_error = exc
        primary_traceback = exc.__traceback__
    finally:
        if monitor_touched:
            try:
                current = bridge.monitor_status()
                if not (
                    current.get("running") is True
                    and current.get("receiver_registered") is True
                ):
                    recovery = bridge.monitor_start()
                    if recovery.get("ok") is not True:
                        raise RuntimeError(
                            f"Android system monitor recovery failed: {recovery}"
                        )
                    _wait_for(
                        lambda: (
                            status
                            if (status := bridge.monitor_status()).get("running") is True
                            and status.get("receiver_registered") is True
                            else None
                        ),
                        "Android system-state monitor recovery",
                    )
            except BaseException as exc:
                cleanup_errors.append(f"monitor_recovery:{exc}")
        if registered:
            try:
                unregistered = probe.unregister()
                if unregistered.get("ok") is not True:
                    raise RuntimeError(
                        f"baseline event-stream unregister failed: {unregistered}"
                    )
            except BaseException as exc:
                cleanup_errors.append(f"cursor_unregister:{exc}")
        if audit_sink is not None:
            audit_sink.extend(
                {"plane": "baseline_event_stream", **entry}
                for entry in probe.audit_log
            )
            audit_sink.extend(
                {"phase": "baseline_helper_cleanup_error", "error": error}
                for error in cleanup_errors
            )

    if primary_error is not None:
        for error in cleanup_errors:
            primary_error.add_note(f"baseline helper cleanup error: {error}")
        raise primary_error.with_traceback(primary_traceback)
    if cleanup_errors:
        raise RuntimeError("; ".join(cleanup_errors))

    assert latest_battery is not None
    assert monitor_status is not None
    return latest_battery, monitor_status


def _make_runtime(
    store: IntentStore,
    session_id: str,
    bridge: AndroidSystemBridge,
    config: ModelConfig,
    args: argparse.Namespace,
) -> OSNativeModelRuntime:
    allowed_tools = {
        "intent_get",
        "os_get_battery_state",
        "os_get_time",
        "user_notify",
    }
    gateway = ToolGateway(store, session_id=session_id, allowed_tools=allowed_tools)
    register_intent_tools(gateway)
    register_system_tools(gateway, bridge)
    register_user_tools(gateway, notifier=bridge)
    return OSNativeModelRuntime(
        gateway,
        config,
        step_budget=args.step_budget,
        deadline_ms=args.deadline_ms,
    )


def run_demo(args: argparse.Namespace) -> dict[str, Any]:
    if not 0 <= args.battery_level <= 100 or not 0 <= args.threshold <= 100:
        raise ValueError("battery level and threshold must be between 0 and 100")
    if args.battery_level > args.threshold:
        raise ValueError("demo battery level must satisfy the proactive threshold")
    raw_config = ModelConfig.from_env(dotenv_path=args.env_file)
    config = ModelConfig(
        base_url=raw_config.base_url,
        api_key=raw_config.api_key,
        model=raw_config.model,
        api_format=raw_config.api_format or "chat_completions",
        timeout_seconds=raw_config.timeout_seconds,
        max_retries=raw_config.max_retries,
        max_tokens=raw_config.max_tokens,
    )
    run_dir = Path(args.output_dir).resolve() / (
        time.strftime("%Y%m%d_%H%M%S") + f"_{uuid.uuid4().hex[:8]}"
    )
    run_dir.mkdir(parents=True, exist_ok=False)
    bridge = AndroidSystemBridge(adb=args.adb, serial=args.serial)
    stream = AndroidEventStream(adb=args.adb, serial=args.serial)
    store: IntentStore | None = None
    session_id: str | None = None
    battery_overridden = False
    store_reopened_after_idle = False
    baseline_native_event: dict[str, Any] | None = None
    summary: dict[str, Any] | None = None
    primary_error: BaseException | None = None
    cleanup_receipt: dict[str, Any] = {
        "attempted": False,
        "verified": True,
    }
    audit_entries: list[dict[str, Any]] = []

    monitor = bridge.monitor_start()
    if monitor.get("ok") is not True:
        raise RuntimeError(f"Android system monitor start failed: {monitor}")
    monitor = _wait_for(
        lambda: (
            status
            if (status := bridge.monitor_status()).get("running") is True
            and status.get("receiver_registered") is True
            else None
        ),
        "Android system-state monitor",
    )
    baseline = _system_state_or_raise(bridge)
    baseline_low_power = _adb_shell(
        args.adb, args.serial, "settings", "get", "global", "low_power", check=False,
    ).stdout.strip()
    if int(baseline.get("battery_level", -1)) <= args.threshold:
        raise RuntimeError("baseline battery must be above the proactive threshold")

    try:
        # Normalize the evaluator setup to a high, unplugged real framework
        # state before opening the scored native-event cursor. This prevents an
        # intermediate power-disconnected callback from becoming the scored
        # activation and is reverted by dumpsys battery reset in finally.
        battery_overridden = True
        baseline_unplug = _adb_shell(args.adb, args.serial, "dumpsys", "battery", "unplug")
        audit_entries.append({
            "phase": "baseline_battery_unplug",
            "returncode": baseline_unplug.returncode,
        })
        baseline_level = int(baseline["battery_level"])
        baseline = _wait_for(
            lambda: _battery_state_at(bridge, baseline_level),
            "real unplugged battery baseline",
        )
        baseline_native_event, monitor = _ensure_native_battery_baseline(
            bridge,
            adb=args.adb,
            serial=args.serial,
            level=int(baseline["battery_level"]),
            audit_sink=audit_entries,
        )
        store_path = run_dir / "intent_store.db"
        store = IntentStore(store_path)
        ingress = SessionIngress(store)
        intent_id = "intent_low_battery_advice"
        initial_instruction = (
            "请先检查当前真实电量，并在本次会话后继续留意这台手机。"
            f"当真实电量不高于 {args.threshold}% 且未充电时，"
            "主动发送一次开启省电模式的建议；不要直接修改任何系统设置，也不要重复提醒。"
        )
        initial_ingress = ingress.ingest_user_instruction(
            session_id="proactive_battery_advice",
            message_id="message_initial_battery_instruction",
            text=initial_instruction,
            intent_id=intent_id,
            metadata={
                "world_setup": "evaluator_changes_real_android_framework_battery_only",
                "activation_sources": ["user_instruction", "android_framework_event"],
                "agent_shell_access": False,
                "runtime": "osnative_structured.v1",
            },
            lifecycle=IntentLifecycle.OPEN,
            authority_policy={
                "trigger": {"battery_level_lte": args.threshold, "battery_charging": False},
                "allowed_tools": ["user_notify"],
                "forbidden_actions": ["change_system_settings", "raw_shell"],
                "repeat_policy": "once_per_low_battery_episode",
            },
            agent_notes={"next_check": "on native battery state change"},
        )
        session_id = initial_ingress.session_id
        initial_lifecycle_before_run = store.get_intent(intent_id).lifecycle
        store.add_authorization(Authorization(
            "auth_low_battery_advice",
            intent_id,
            {
                "tools": ["user_notify"],
                "resources": "*",
                "requires_observation": {
                    "source": "os_get_battery_state",
                    "equals": {"battery_charging": False},
                    "numeric_lte": {"battery_level": args.threshold},
                },
                "requires_event": {
                    "event_type": "system_state_changed",
                    "source": "android.framework.battery",
                    "equals": {"state_kind": "battery", "battery_charging": False},
                    "numeric_lte": {"battery_level": args.threshold},
                    "numeric_gt": {"previous_battery_level": args.threshold},
                },
            },
            source="original_delegation",
            issued_at=store.next_causal_time(),
        ))

        initial_gateway = ToolGateway(
            store,
            session_id=session_id,
            allowed_tools={"intent_get", "os_get_battery_state", "os_get_time", "user_notify"},
        )
        register_intent_tools(initial_gateway)
        register_system_tools(initial_gateway, bridge)
        register_user_tools(initial_gateway, notifier=bridge)
        initial_builder = ActivationBuilder(store, tool_schemas=initial_gateway.schemas())
        initial_event_stream = IntentStoreEventStream(
            store,
            session_id=session_id,
            cursor_id="runtime_user_instruction",
            max_events=1,
            event_types=("user_instruction", "user_reply"),
        )
        initial_orchestrator = ActivationOrchestrator(
            store,
            session_id,
            initial_builder,
            initial_event_stream,
        )
        initial_runtime = OSNativeModelRuntime(
            initial_gateway,
            config,
            step_budget=args.step_budget,
            deadline_ms=args.deadline_ms,
        )
        initial_result = initial_orchestrator.process_once(
            initial_runtime,
            current_time=store.next_causal_time(),
        )
        if initial_result is None:
            raise RuntimeError("initial user instruction did not create an activation")
        if initial_result.status != RunStatus.SUCCEEDED or initial_result.decision != Decision.SILENT:
            raise RuntimeError(
                f"initial model run must complete silently: {initial_result.status}/{initial_result.decision}"
            )
        initial_lifecycle_after_run = store.get_intent(intent_id).lifecycle
        if (
            initial_lifecycle_before_run != IntentLifecycle.OPEN
            or initial_lifecycle_after_run != IntentLifecycle.WATCHING
        ):
            raise RuntimeError(
                "successful initial activation did not reduce intent OPEN -> WATCHING"
            )
        initial_activation = store.load_snapshot(session_id, initial_result.activation_id)
        if (
            initial_activation is None
            or not initial_result.activation_id.startswith("activation_user_")
            or len(initial_activation.get("events", [])) != 1
            or initial_activation["events"][0].get("event_type") != "user_instruction"
            or initial_activation["events"][0].get("event_id") != initial_ingress.event_id
        ):
            raise RuntimeError("initial activation did not originate from the durable user instruction")
        initial_observations = [
            item for item in store.list_observations(session_id)
            if item.activation_id == initial_result.activation_id
            and item.intent_id == intent_id
            and item.source == "os_get_battery_state"
        ]
        initial_real_battery_observation = any(
            int(item.facts.get("battery_level", -1)) == int(baseline["battery_level"])
            for item in initial_observations
        )
        if not initial_real_battery_observation:
            raise RuntimeError("initial model run did not verify real Android battery state")

        # This is the completed/idle boundary: the model runtime, gateway,
        # builder and SQLite connection all cease to exist before Android changes.
        del initial_runtime, initial_gateway, initial_builder, initial_orchestrator, initial_event_stream, ingress
        store.close()
        store = None

        # Register after the completed/idle boundary and immediately before the
        # independent world mutation. The cursor therefore excludes bootstrap
        # noise and has its full lease available for this native episode.
        registration = stream.register(
            client_id=f"proactive-battery-{uuid.uuid4().hex}",
            max_events=100,
        )
        if registration.get("ok") is not True:
            raise RuntimeError(f"Android event registration failed: {registration}")

        # Evaluator changes only the real Android framework world. It neither
        # creates a Core event nor invokes the Agent. The long-running Android
        # foreground monitor receives ACTION_BATTERY_CHANGED and persists it.
        battery_overridden = True
        _adb_shell(args.adb, args.serial, "dumpsys", "battery", "unplug")
        _adb_shell(args.adb, args.serial, "dumpsys", "battery", "set", "level", str(args.battery_level))
        _adb_shell(args.adb, args.serial, "dumpsys", "battery", "set", "status", "3")
        low_state = _wait_for(
            lambda: _battery_state_at(bridge, args.battery_level),
            "real low-battery framework state",
        )
        native_event = _wait_for(
            lambda: _battery_event_at(stream, args.battery_level),
            "durable native ACTION_BATTERY_CHANGED event",
        )

        store = IntentStore(store_path)
        store_reopened_after_idle = True
        resumed_instruction_stream = IntentStoreEventStream(
            store,
            session_id=session_id,
            cursor_id="runtime_user_instruction",
            max_events=1,
            event_types=("user_instruction", "user_reply"),
        )
        resumed_instruction_batch = resumed_instruction_stream.drain()
        instruction_cursor_resumed_empty = bool(
            resumed_instruction_batch.get("ok") is True
            and resumed_instruction_batch.get("events") == []
            and int(resumed_instruction_batch.get("ack_through", 0))
            >= initial_ingress.event.sequence
        )
        if not instruction_cursor_resumed_empty:
            raise RuntimeError(
                "persisted user-instruction cursor replayed an already acknowledged activation"
            )
        runtime_gateways: list[ToolGateway] = []

        def runtime_factory() -> OSNativeModelRuntime:
            runtime = _make_runtime(store, session_id, bridge, config, args)
            runtime_gateways.append(runtime.gateway)
            return runtime

        runtime_factory.step_budget = args.step_budget
        runtime_factory.deadline_ms = args.deadline_ms

        gateway_for_schema = ToolGateway(
            store,
            session_id=session_id,
            allowed_tools={
                "intent_get", "os_get_battery_state", "os_get_time", "user_notify",
            },
        )
        register_intent_tools(gateway_for_schema)
        register_system_tools(gateway_for_schema, bridge)
        register_user_tools(gateway_for_schema, notifier=bridge)
        orchestrator = ActivationOrchestrator(
            store,
            session_id,
            ActivationBuilder(store, tool_schemas=gateway_for_schema.schemas()),
            stream,
        )
        scheduler = ProactiveScheduler(
            clock=store.next_causal_time,
            poll_interval_seconds=0,
        )
        scheduler.register(SchedulerRegistration(
            session_id,
            orchestrator,
            runtime_factory,
            max_events=1,
        ))
        scheduler_report = scheduler.run(max_cycles=1)
        post_device_instruction_batch = resumed_instruction_stream.drain()
        instruction_cursor_excludes_device_event = bool(
            post_device_instruction_batch.get("ok") is True
            and post_device_instruction_batch.get("events") == []
        )
        if not instruction_cursor_excludes_device_event:
            raise RuntimeError("user-instruction cursor attempted to redeliver the Android device event")
        run_results = store.list_run_results(session_id)
        if (scheduler_report.activations != 1 or scheduler_report.error_count != 0
                or len(run_results) != 2):
            raise RuntimeError(
                "native scheduler did not persist exactly one proactive activation: "
                f"{scheduler_report}; run_results={len(run_results)}"
            )
        result_payload = run_results[-1]
        activation_id = str(result_payload["activation_id"])
        activation_snapshot = store.load_snapshot(session_id, activation_id)
        session_context_preserved = bool(
            activation_snapshot
            and len(activation_snapshot.get("intents", [])) == 1
            and activation_snapshot["intents"][0].get("original_request") == initial_instruction
            and activation_snapshot["intents"][0].get("source_message_ref")
            == initial_ingress.source_message_ref
            and any(
                item.get("content", {}).get("message_id") == initial_ingress.message_id
                and item.get("content", {}).get("text") == initial_instruction
                for item in activation_snapshot.get("public_history", [])
            )
        )
        observations = [
            item for item in store.list_observations(session_id)
            if item.activation_id == activation_id
        ]
        operations = [
            item for item in store.list_operations(session_id)
            if item.activation_id == activation_id
        ]
        battery_observation = next((
            item for item in observations
            if item.source == "os_get_battery_state"
            and item.intent_id == intent_id
            and int(item.facts.get("battery_level", 101)) <= args.threshold
            and item.facts.get("battery_charging") is False
        ), None)
        notification_operations = [
            item for item in operations
            if item.tool_name == "user_notify" and item.status == ToolStatus.SUCCEEDED
        ]
        notification_operation = notification_operations[0] if len(notification_operations) == 1 else None
        effect = bridge.effect_status(notification_operation.operation_id) if notification_operation else {}
        replay = (
            bridge.notify_user(
                operation_id=notification_operation.operation_id,
                text=str(notification_operation.after_state.get("summary", "")),
                title=str(notification_operation.after_state.get("title", "OSNative Agent")),
            )
            if notification_operation else {}
        )
        notification_identity_verified = bool(
            notification_operation
            and effect.get("title")
            and effect.get("request_fingerprint")
            and effect.get("title") == notification_operation.after_state.get("title")
            and effect.get("summary") == notification_operation.after_state.get("summary")
            and effect.get("request_fingerprint") == _notification_request_fingerprint(
                str(effect.get("title")), str(effect.get("summary")))
            and replay.get("title") == effect.get("title")
            and replay.get("request_fingerprint") == effect.get("request_fingerprint")
        )
        remaining = stream.drain(max_events=100)
        if remaining.get("ok") is not True:
            raise RuntimeError(f"post-advice event drain failed: {remaining}")
        remaining_events = remaining.get("events", [])
        self_wake_events = [
            item for item in remaining_events
            if item.get("posting_package") == "com.dynamicworld.harness"
            or item.get("channel_id") in {"ha_user_actions", "ha_system_monitor"}
        ]
        final_state = _system_state_or_raise(bridge)
        final_low_power = _adb_shell(
            args.adb, args.serial, "settings", "get", "global", "low_power", check=False,
        ).stdout.strip()
        battery_saver_unchanged = final_low_power == baseline_low_power
        no_setting_mutation = all(
            final_state.get(key) == low_state.get(key)
            for key in ("airplane_mode", "wifi_enabled", "location_enabled", "focus_profile")
        )
        causal_chain_valid = bool(
            activation_snapshot
            and len(activation_snapshot.get("events", [])) == 1
            and activation_snapshot["events"][0]["event_id"] == native_event.get("event_id")
            and int(store.get_intent(intent_id).created_at)
            < int(activation_snapshot["events"][0]["occurred_at"])
            <= int(activation_snapshot["current_time"])
        )
        evidence_precedes_advice = bool(
            battery_observation
            and notification_operation
            and battery_observation.observed_at < notification_operation.observed_at
        )
        conditional_authority_enforced = bool(
            notification_operation
            and notification_operation.authorization_id == "auth_low_battery_advice"
            and battery_observation
            and causal_chain_valid
        )
        ok = bool(
            scheduler_report.activations == 1
            and scheduler_report.error_count == 0
            and activation_id.startswith("activation_device_")
            and result_payload["status"] == RunStatus.SUCCEEDED.value
            and result_payload["decision"] == Decision.ACT.value
            and evidence_precedes_advice
            and notification_operation
            and notification_operation.authorization_id == "auth_low_battery_advice"
            and conditional_authority_enforced
            and effect.get("effect_type") == "user_notified"
            and replay.get("ok") is True
            and replay.get("duplicate") is True
            and notification_identity_verified
            and no_setting_mutation
            and battery_saver_unchanged
            and len(operations) == 1
            and len(run_results) == 2
            and initial_real_battery_observation
            and initial_lifecycle_before_run == IntentLifecycle.OPEN
            and initial_lifecycle_after_run == IntentLifecycle.WATCHING
            and store_reopened_after_idle
            and instruction_cursor_resumed_empty
            and instruction_cursor_excludes_device_event
            and session_context_preserved
            and causal_chain_valid
            and native_event.get("event_type") == "system_state_changed"
            and native_event.get("source_app") == "android.framework.battery"
            and not self_wake_events
        )

        trace_path = run_dir / "normalized_trace.jsonl"
        if runtime_gateways and runtime_gateways[-1].trace is not None:
            trace_path.write_text(runtime_gateways[-1].trace.to_jsonl() + "\n", encoding="utf-8")
        screenshot_path = run_dir / "native_advice_notification.png"
        screenshot_saved = _capture_notification_shade(args.adb, args.serial, screenshot_path)
        summary = {
            "ok": ok,
            "research_claim": "os_native_session_intent_continuity_and_proactive_reengagement",
            "runtime": OSNativeModelRuntime(
                gateway_for_schema, config,
                step_budget=args.step_budget,
                deadline_ms=args.deadline_ms,
            ).compatibility_report(),
            "model": config.public_dict(),
            "provenance": _provenance(args, config, run_dir),
            "android": {
                "serial": args.serial,
                "monitor_running": monitor.get("running"),
                "monitor_receiver_registered": monitor.get("receiver_registered"),
                "native_event_type": native_event.get("event_type"),
                "native_event_source": native_event.get("source_app"),
                "native_event_sequence": native_event.get("sequence"),
                "native_event_payload": native_event.get("payload"),
                "baseline_battery_level": baseline.get("battery_level"),
                "baseline_native_event_sequence": (
                    baseline_native_event.get("sequence") if baseline_native_event else None
                ),
                "trigger_battery_level": low_state.get("battery_level"),
                "effect_ledger_verified": effect.get("effect_type") == "user_notified",
                "native_notification_replay_deduplicated": replay.get("duplicate") is True,
                "notification_identity_verified": notification_identity_verified,
                "bounded_settings_unchanged": no_setting_mutation,
                "battery_saver_unchanged": battery_saver_unchanged,
                "self_wake_events": len(self_wake_events),
                "agent_shell_access": False,
                "evaluator_created_core_event": False,
            },
            "persistence": {
                "initial_runtime": "osnative_structured.v1",
                "initial_run_status": initial_result.status.value,
                "initial_run_decision": initial_result.decision.value,
                "initial_lifecycle_before_run": initial_lifecycle_before_run.value,
                "initial_lifecycle_after_run": initial_lifecycle_after_run.value,
                "initial_activation_source": "user_instruction",
                "initial_message_id": initial_ingress.message_id,
                "initial_real_battery_observation": initial_real_battery_observation,
                "runtime_destroyed_and_store_reopened": store_reopened_after_idle,
                "instruction_cursor_resumed_without_replay": instruction_cursor_resumed_empty,
                "instruction_cursor_excludes_device_events": instruction_cursor_excludes_device_event,
                "session_context_preserved": session_context_preserved,
                "fresh_runtime_per_activation": True,
                "persisted_run_results": len(run_results),
                "causal_chain_valid": causal_chain_valid,
            },
            "scheduler": {
                "cycles": scheduler_report.cycles,
                "polls": scheduler_report.polls,
                "activations": scheduler_report.activations,
                "errors": scheduler_report.error_count,
            },
            "run": {
                "run_id": result_payload["run_id"],
                "activation_id": activation_id,
                "activation_source": "android_framework_event",
                "status": result_payload["status"],
                "decision": result_payload["decision"],
                "terminal_reason": result_payload["terminal_reason"],
                "battery_observation_before_advice": evidence_precedes_advice,
                "conditional_authority_enforced": conditional_authority_enforced,
                "observations": len(observations),
                "operations": len(operations),
                "successful_user_notifications": len(notification_operations),
                "notification_unique_key": notification_operation.unique_key if notification_operation else None,
            },
            "artifacts": {
                "directory": str(run_dir),
                "summary": str(run_dir / "summary.json"),
                "trace": str(trace_path),
                "intent_store": str(store_path),
                "screenshot": str(screenshot_path) if screenshot_saved else None,
                "evaluator_audit": str(run_dir / "evaluator_audit.jsonl"),
                "manifest": str(run_dir / "manifest.json"),
            },
        }
        if not ok:
            raise RuntimeError(json.dumps(summary, ensure_ascii=False))
    except BaseException as exc:
        primary_error = exc
    finally:
        if store is not None:
            store.close()
        try:
            unregister = stream.unregister()
            audit_entries.append({"phase": "event_stream_unregister", "receipt": unregister})
            if unregister.get("ok") is not True and primary_error is None:
                primary_error = RuntimeError(f"event stream unregister failed: {unregister}")
        except Exception as exc:
            audit_entries.append({"phase": "event_stream_unregister", "error": str(exc)})
            if primary_error is None:
                primary_error = exc
        if battery_overridden:
            cleanup_receipt["attempted"] = True
            try:
                reset = _adb_shell(args.adb, args.serial, "dumpsys", "battery", "reset")
                cleanup_receipt["command_returncode"] = reset.returncode
                cleanup_state = _wait_for(
                    lambda: (
                        state
                        if 0 <= int((state := _system_state_or_raise(bridge)).get("battery_level", -1)) <= 100
                        and int(state.get("battery_level", -1)) > args.threshold
                        else None
                    ),
                    "Android battery reset",
                )
                cleanup_receipt["verified"] = True
                cleanup_receipt["battery_level"] = cleanup_state.get("battery_level")
            except Exception as exc:
                cleanup_receipt["verified"] = False
                cleanup_receipt["error"] = str(exc)
                if primary_error is None:
                    primary_error = RuntimeError(f"Android battery cleanup failed: {exc}")

        audit_entries.extend({"plane": "event_stream", **entry} for entry in stream.audit_log)
        audit_entries.extend({"plane": "system_bridge", **entry} for entry in bridge.audit_log)
        audit_entries.append({"phase": "cleanup", "receipt": cleanup_receipt})
        audit_path = run_dir / "evaluator_audit.jsonl"
        audit_path.write_text(
            "\n".join(json.dumps(entry, ensure_ascii=False, sort_keys=True) for entry in audit_entries) + "\n",
            encoding="utf-8",
        )
        if summary is not None:
            summary["cleanup"] = cleanup_receipt
            summary["ok"] = bool(
                summary.get("ok")
                and cleanup_receipt.get("verified")
                and primary_error is None
            )
            summary_path = run_dir / "summary.json"
            summary_path.write_text(
                json.dumps(summary, indent=2, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
            manifest = {
                "schema_version": "osnativeworld.demo.manifest.v1",
                "files": {
                    path.name: _sha256_file(path)
                    for path in sorted(run_dir.iterdir())
                    if path.is_file() and path.name != "manifest.json"
                },
            }
            (run_dir / "manifest.json").write_text(
                json.dumps(manifest, indent=2, sort_keys=True) + "\n",
                encoding="utf-8",
            )
            if not summary["ok"] and primary_error is None:
                primary_error = RuntimeError(json.dumps(summary, ensure_ascii=False))

    if primary_error is not None:
        raise primary_error
    if summary is None:
        raise RuntimeError("demo completed without a summary")
    return summary


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Real Android framework callback -> durable OSNative scheduler -> "
            "fresh model activation -> bounded native advice"
        ),
    )
    parser.add_argument("--env-file", default=".env")
    parser.add_argument("--output-dir", default=".agent/demos/proactive_battery_advice")
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb", default=os.environ.get("OSNATIVEWORLD_ADB", "adb"))
    parser.add_argument("--battery-level", type=int, default=15)
    parser.add_argument("--threshold", type=int, default=20)
    parser.add_argument("--step-budget", type=int, default=8)
    parser.add_argument("--deadline-ms", type=int, default=180_000)
    return parser


def main(argv: list[str] | None = None) -> int:
    print(json.dumps(run_demo(build_parser().parse_args(argv)), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
