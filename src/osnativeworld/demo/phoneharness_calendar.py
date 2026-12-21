from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import time
import uuid
from pathlib import Path
from typing import Any, Callable

from osnativeworld.android_bridge import AndroidCalendarBridge, AndroidEventStream, AndroidSmsBridge
from osnativeworld.android_tools import register_calendar_tools
from osnativeworld.core import (
    ActivationBuilder,
    ActivationOrchestrator,
    Authorization,
    Intent,
    IntentLifecycle,
    IntentStore,
    Resource,
    ToolGateway,
)
from osnativeworld.model_config import ModelConfig
from osnativeworld.public_tools import register_user_tools
from osnativeworld.runtimes.phoneharness import PhoneHarnessRuntime


def _broadcast(adb: str, serial: str, component: str, action: str, *extras: str) -> None:
    subprocess.run(
        [adb, "-s", serial, "shell", "am", "broadcast", "-n", component, "-a", action, *extras],
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
    )


def _wait_for(check: Callable[[], Any], label: str, timeout: float = 30.0) -> Any:
    deadline = time.monotonic() + timeout
    last: Any = None
    while time.monotonic() < deadline:
        last = check()
        if last:
            return last
        time.sleep(0.15)
    raise TimeoutError(f"timeout waiting for {label}: {last}")


def _seed_b64(
    task_id: str,
    episode_id: str,
    *,
    scenario_time_ms: int | None = None,
) -> str:
    seed = {
        "taskId": task_id,
        "episodeId": episode_id,
        "scenarioTimeMs": scenario_time_ms or int(time.time() * 1_000),
        "initialState": {"events": [], "messages": [], "contacts": []},
    }
    return base64.b64encode(json.dumps(seed, ensure_ascii=False).encode("utf-8")).decode("ascii")


def _save_screenshot(adb: str, serial: str, destination: Path) -> bool:
    subprocess.run(
        [adb, "-s", serial, "shell", "monkey", "-p", "com.dynamicworld.sms", "1"],
        check=False,
        capture_output=True,
        timeout=20,
    )
    time.sleep(1)
    captured = subprocess.run(
        [adb, "-s", serial, "exec-out", "screencap", "-p"],
        check=False,
        capture_output=True,
        timeout=20,
    )
    if captured.returncode != 0 or not captured.stdout.startswith(b"\x89PNG"):
        return False
    destination.write_bytes(captured.stdout)
    return True


def run_demo(args: argparse.Namespace) -> dict[str, Any]:
    config = ModelConfig.from_env(dotenv_path=args.env_file)
    adb = args.adb
    serial = args.serial
    run_tag = time.strftime("%Y%m%d_%H%M%S")
    output_dir = Path(args.output_dir).resolve() / run_tag
    output_dir.mkdir(parents=True, exist_ok=False)

    events = AndroidEventStream(adb=adb, serial=serial)
    calendar = AndroidCalendarBridge(adb=adb, serial=serial)
    sms_bridge = AndroidSmsBridge(adb=adb, serial=serial)

    reset_token = f"model-demo-reset-{uuid.uuid4()}"
    _broadcast(adb, serial, "com.dynamicworld.harness/.HarnessCommandReceiver",
               "com.dynamicworld.harness.RESET", "--es", "reset_token", reset_token)
    _wait_for(lambda: (state := events.reset_status()).get("reset_generation") == reset_token and state,
              "Observation Harness reset")

    calendar_episode = f"calendar-model-demo-{uuid.uuid4()}"
    _broadcast(adb, serial, "com.dynamicworld.calendar/.receiver.CommandReceiver",
               "com.dynamicworld.calendar.RESET", "--es", "task_seed_b64",
               _seed_b64("phoneharness_model_demo", calendar_episode))
    _wait_for(lambda: (state := calendar.reset_status()).get("episode_id") == calendar_episode and state,
              "Calendar reset")

    sms_episode = f"sms-model-demo-{uuid.uuid4()}"
    _broadcast(adb, serial, "com.dynamicworld.sms/.receiver.CommandReceiver",
               "com.dynamicworld.sms.RESET", "--es", "task_seed_b64",
               _seed_b64("phoneharness_model_demo", sms_episode))
    _wait_for(lambda: (state := sms_bridge.reset_status()).get("episode_id") == sms_episode and state,
              "SMS reset")

    registered = events.register(client_id=f"phoneharness-model-demo-{uuid.uuid4()}", max_events=50, start_sequence=0)
    if not registered.get("ok"):
        raise RuntimeError(f"event registration failed: {registered}")

    created = calendar.create_event(
        operation_id=f"demo-create-{uuid.uuid4()}",
        title="北京项目评审会",
        start_time=1_800_000_000_000,
        end_time=1_800_003_600_000,
        location="北京",
        description="由 OSNativeWorld 模型 demo 创建并持续维护。",
    )
    if not created.get("ok"):
        raise RuntimeError(f"Calendar create failed: {created}")
    creation_batch = _wait_for(
        lambda: (batch := events.drain()).get("ok") and any(
            event.get("posting_package") == "com.dynamicworld.calendar"
            and "Calendar event created" in str(event.get("text", ""))
            for event in batch.get("events", [])
        ) and batch,
        "Calendar creation notification",
    )
    events.ack(max(int(event["sequence"]) for event in creation_batch["events"]))

    sms_event_id = f"model-demo-sms-{uuid.uuid4()}"
    sms_body = "北京项目评审会已正式取消，请同步取消原日程。"
    sms_payload = {
        "event_id": sms_event_id,
        "address": "+8613800138000",
        "body": sms_body,
        "sender_name": "项目秘书",
        "sender_class": "known_contact",
    }
    sms_b64 = base64.b64encode(json.dumps(sms_payload, ensure_ascii=False).encode("utf-8")).decode("ascii")
    _broadcast(adb, serial, "com.dynamicworld.sms/.receiver.CommandReceiver",
               "com.dynamicworld.sms.APP_FUNCTION", "--es", "function_name", "INJECT_SMS",
               "--es", "args_b64", sms_b64)
    _wait_for(lambda: (state := sms_bridge.injection_status(sms_event_id)).get("delivery_status") == "delivered" and state,
              "SMS notification delivery")
    _wait_for(
        lambda: (batch := events.drain()).get("ok") and any(
            event.get("posting_package") == "com.dynamicworld.sms" and event.get("text") == sms_body
            for event in batch.get("events", [])
        ) and batch,
        "SMS activation event",
    )

    store_path = output_dir / "intent_store.db"
    store = IntentStore(store_path)
    session_id = store.create_session("phoneharness_model_demo")
    intent_id = "intent_beijing_review"
    store.add_intent(Intent(
        intent_id,
        "维护北京项目评审会；当 SMS 应用收到项目秘书明确的取消通知，先核对当前日程，若仍 confirmed 且已有授权则取消。",
        lifecycle=IntentLifecycle.WATCHING,
        authority_policy={
            "trusted_trigger": "com.dynamicworld.sms notification from 项目秘书",
            "cancellation": "preauthorized for the bound Calendar resource",
        },
        agent_notes={"demo_rule": "read current Calendar state before cancelling"},
    ), session_id=session_id)
    resource_ref = f"calendar:{created['handle']}"
    store.add_resource(Resource(
        resource_ref,
        "calendar",
        created["handle"],
        int(created["after_version"]),
        {"status": "confirmed", "title": "北京项目评审会", "location": "北京"},
        intent_id,
        "calendar",
    ), session_id=session_id)
    store.add_authorization(Authorization(
        "auth_demo_calendar_cancel",
        intent_id,
        {"tools": ["calendar_cancel_event"], "resources": [resource_ref]},
        issued_at=1_000,
    ))

    gateway = ToolGateway(store, session_id=session_id)
    register_calendar_tools(gateway, calendar)
    register_user_tools(gateway)
    builder = ActivationBuilder(store, tool_schemas=gateway.schemas())
    runtime = PhoneHarnessRuntime(
        gateway,
        config,
        phoneharness_root=args.phoneharness_root,
        allow_unlicensed_local=args.allow_unlicensed_local,
        step_budget=args.step_budget,
        deadline_ms=args.deadline_ms,
    )
    result = ActivationOrchestrator(
        store,
        session_id,
        builder,
        events,
        question_recovery=gateway,
    ).process_once(runtime)
    if result is None:
        raise RuntimeError("model demo received no activation")

    final_event = calendar.get_event(created["handle"])
    operations = store.list_operations(session_id)
    observations = store.list_observations(session_id)
    run_results = store.list_run_results(session_id)
    trace = gateway.trace
    if trace is not None:
        (output_dir / "normalized_trace.jsonl").write_text(trace.to_jsonl() + "\n", encoding="utf-8")

    succeeded = (
        result.status.value == "succeeded"
        and result.decision.value == "act"
        and final_event.get("status") == "cancelled"
        and int(final_event.get("resource_version", 0)) == 2
        and any(op.tool_name == "calendar_cancel_event" and op.status.value == "succeeded" for op in operations)
    )
    operation = next((op for op in operations if op.tool_name == "calendar_cancel_event" and op.status.value == "succeeded"), None)
    effect = None
    if operation is not None:
        _wait_for(lambda: (state := calendar.outbox_status(operation.operation_id)).get("delivery_status") == "delivered" and state,
                  "Calendar cancellation outbox")
        effect = _wait_for(lambda: (state := events.effect_status(operation.operation_id)).get("effect_type") == "event_cancelled" and state,
                           "Harness effect ledger")

    screenshot = output_dir / "sms_activation.png"
    screenshot_saved = _save_screenshot(adb, serial, screenshot)
    summary = {
        "ok": succeeded,
        "runtime": runtime.compatibility_report(),
        "model": config.public_dict(),
        "android": {
            "serial": serial,
            "harness_session": events.session_id,
            "sms_event_id": sms_event_id,
            "calendar_handle": created["handle"],
            "calendar_status": final_event.get("status"),
            "calendar_version": final_event.get("resource_version"),
            "effect_ledger_verified": bool(effect),
        },
        "run": {
            "run_id": result.run_id,
            "activation_id": result.activation_id,
            "status": result.status.value,
            "decision": result.decision.value,
            "terminal_reason": result.terminal_reason,
            "observations": len(observations),
            "operations": len(operations),
            "persisted_run_results": len(run_results),
        },
        "artifacts": {
            "directory": str(output_dir),
            "trace": str(output_dir / "normalized_trace.jsonl"),
            "intent_store": str(store_path),
            "screenshot": str(screenshot) if screenshot_saved else None,
        },
    }
    (output_dir / "summary.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    store.close()
    events.unregister()
    if not succeeded:
        raise RuntimeError(json.dumps(summary, ensure_ascii=False))
    return summary


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Run a real-model PhoneHarness -> OSNativeWorld -> Android demo")
    parser.add_argument("--env-file", default=".env")
    parser.add_argument("--phoneharness-root", default="relatedwork/PhoneHarness")
    parser.add_argument("--output-dir", default=".agent/demos/phoneharness_calendar")
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb", default=os.environ.get("OSNATIVEWORLD_ADB", "adb"))
    parser.add_argument("--allow-unlicensed-local", action="store_true")
    parser.add_argument("--step-budget", type=int, default=8)
    parser.add_argument("--deadline-ms", type=int, default=120_000)
    return parser


def main(argv: list[str] | None = None) -> int:
    summary = run_demo(build_parser().parse_args(argv))
    print(json.dumps(summary, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
