from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import Any, Callable
from xml.etree import ElementTree

from osnativeworld.android_bridge import (
    AndroidCalendarBridge,
    AndroidEventStream,
    AndroidSystemBridge,
    AndroidUserMessageStream,
)
from osnativeworld.android_tools import register_calendar_tools
from osnativeworld.android_user_ingress import AndroidUserMessageIngress
from osnativeworld.core import (
    ActivationBuilder,
    ActivationOrchestrator,
    IntentLifecycle,
    IntentStore,
    IntentStoreEventStream,
    SessionIngress,
    ToolGateway,
)
from osnativeworld.public_tools import register_user_tools
from osnativeworld.runtimes.scripted import ScriptStep, ScriptedRuntime, call


def _adb_shell(adb: str, serial: str, *args: str, timeout: float = 30.0) -> str:
    return subprocess.run(
        [adb, "-s", serial, "shell", *args],
        check=True,
        capture_output=True,
        text=True,
        timeout=timeout,
    ).stdout.strip()


def _broadcast(
    adb: str,
    serial: str,
    component: str,
    action: str,
    *extras: str,
) -> None:
    _adb_shell(
        adb,
        serial,
        "am",
        "broadcast",
        "-n",
        component,
        "-a",
        action,
        *extras,
    )


def _wait_for(check: Callable[[], Any], label: str, timeout: float = 30.0) -> Any:
    deadline = time.monotonic() + timeout
    last: Any = None
    while time.monotonic() < deadline:
        last = check()
        if last:
            return last
        time.sleep(0.2)
    raise TimeoutError(f"timeout waiting for {label}: {last}")


def _seed_b64(
    task_id: str,
    episode_id: str,
    *,
    scenario_time_ms: int | None = None,
) -> str:
    payload = {
        "taskId": task_id,
        "episodeId": episode_id,
        "scenarioTimeMs": scenario_time_ms or int(time.time() * 1_000),
        "initialState": {"events": []},
    }
    return base64.b64encode(
        json.dumps(payload, ensure_ascii=False).encode("utf-8")
    ).decode("ascii")


def _bounds_center(bounds: str) -> tuple[int, int] | None:
    matched = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
    if matched is None:
        return None
    left, top, right, bottom = map(int, matched.groups())
    return (left + right) // 2, (top + bottom) // 2


def _dump_ui(adb: str, serial: str, destination: Path) -> ElementTree.Element:
    remote = "/sdcard/osnative_calendar_approval.xml"
    _adb_shell(adb, serial, "uiautomator", "dump", remote)
    raw = _adb_shell(adb, serial, "cat", remote)
    destination.write_text(raw, encoding="utf-8")
    return ElementTree.fromstring(raw)


def _capture_screen(adb: str, serial: str, destination: Path) -> bool:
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


def _click_question_action(
    adb: str,
    serial: str,
    *,
    action_text: str,
    prompt_text: str,
    ui_dump_path: Path,
    screenshot_path: Path,
    timeout: float = 30.0,
) -> tuple[int, int]:
    _adb_shell(adb, serial, "input", "keyevent", "KEYCODE_WAKEUP")
    _adb_shell(adb, serial, "wm", "dismiss-keyguard")
    _adb_shell(adb, serial, "cmd", "statusbar", "expand-notifications")
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        root = _dump_ui(adb, serial, ui_dump_path)
        action_candidates: list[tuple[int, tuple[int, int]]] = []
        target_expand_candidates: list[tuple[int, tuple[int, int]]] = []
        other_collapse_candidates: list[tuple[int, tuple[int, int]]] = []
        target_seen = False
        notification_rows = [
            node
            for node in root.iter("node")
            if node.attrib.get("resource-id") == "com.android.systemui:id/expandableNotificationRow"
        ]
        for row in notification_rows:
            descendants = list(row.iter("node"))
            is_target = any(
                prompt_text in descendant.attrib.get("text", "")
                for descendant in descendants
            )
            if is_target:
                target_seen = True
            for descendant in descendants:
                if (
                    is_target
                    and descendant.attrib.get("text") == action_text
                    and descendant.attrib.get("clickable") == "true"
                ):
                    center = _bounds_center(descendant.attrib.get("bounds", ""))
                    if center is not None and 0 < center[1] < 2_400:
                        action_candidates.append((len(descendants), center))
                if (
                    is_target
                    and descendant.attrib.get("content-desc") == "Expand"
                    and descendant.attrib.get("clickable") == "true"
                ):
                    center = _bounds_center(descendant.attrib.get("bounds", ""))
                    if center is not None:
                        target_expand_candidates.append((len(descendants), center))
                if (
                    not is_target
                    and descendant.attrib.get("content-desc") == "Collapse"
                    and descendant.attrib.get("clickable") == "true"
                ):
                    center = _bounds_center(descendant.attrib.get("bounds", ""))
                    if center is not None:
                        other_collapse_candidates.append((len(descendants), center))
        if action_candidates:
            _, center = min(action_candidates)
            _capture_screen(adb, serial, screenshot_path)
            _adb_shell(adb, serial, "input", "tap", str(center[0]), str(center[1]))
            return center
        if target_expand_candidates:
            _, center = min(target_expand_candidates)
            _adb_shell(adb, serial, "input", "tap", str(center[0]), str(center[1]))
            time.sleep(0.4)
            continue
        # A previous advice or app notification may be expanded above the
        # question and push the target actions below the viewport. Collapse
        # only non-target rows; never click an action outside the row that
        # contains the exact Core-rendered prompt.
        if other_collapse_candidates:
            _, center = min(other_collapse_candidates)
            _adb_shell(adb, serial, "input", "tap", str(center[0]), str(center[1]))
            time.sleep(0.4)
            continue
        # An expanded BigText question can be taller than the remaining shade.
        # Scroll the notification stack upward until its own action row becomes
        # visible. This remains a real SystemUI interaction, not a direct
        # PendingIntent/broadcast shortcut.
        if target_seen or notification_rows:
            _adb_shell(
                adb,
                serial,
                "input",
                "swipe",
                "540",
                "2050",
                "540",
                "1050",
                "300",
            )
            time.sleep(0.4)
            continue
        time.sleep(0.2)
    raise TimeoutError(f"Android notification action not found: {action_text}")


def _git_value(project_root: Path, *args: str) -> str:
    result = subprocess.run(
        ["git", *args],
        cwd=project_root,
        check=False,
        capture_output=True,
        text=True,
        timeout=10,
    )
    return result.stdout.strip() if result.returncode == 0 else ""


def _sha256(path: Path) -> str:
    digest_value = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest_value.update(chunk)
    return digest_value.hexdigest()


def _installed_apk_sha256(adb: str, serial: str, package_name: str) -> str:
    paths = [
        line.removeprefix("package:").strip()
        for line in _adb_shell(adb, serial, "pm", "path", package_name).splitlines()
        if line.startswith("package:")
    ]
    if len(paths) != 1:
        raise RuntimeError(f"expected one installed APK for {package_name}: {paths}")
    output = _adb_shell(adb, serial, "sha256sum", paths[0])
    digest_value = output.split(maxsplit=1)[0].strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", digest_value):
        raise RuntimeError(f"invalid installed APK hash for {package_name}: {output}")
    return digest_value


def run_demo(args: argparse.Namespace) -> dict[str, Any]:
    project_root = Path(args.project_root).resolve()
    output_root = Path(args.output_dir).resolve()
    run_tag = time.strftime("%Y%m%d_%H%M%S") + f"_{uuid.uuid4().hex[:8]}"
    output_dir = output_root / run_tag
    output_dir.mkdir(parents=True, exist_ok=False)
    summary_path = output_dir / "summary.json"
    store_path = output_dir / "intent_store.db"

    adb = args.adb
    serial = args.serial
    system = AndroidSystemBridge(adb=adb, serial=serial)
    calendar = AndroidCalendarBridge(adb=adb, serial=serial)
    user_stream = AndroidUserMessageStream(adb=adb, serial=serial)
    world_stream = AndroidEventStream(adb=adb, serial=serial)
    store: IntentStore | None = None
    user_registered = False
    world_registered = False
    cleanup_errors: list[str] = []
    summary: dict[str, Any] = {
        "ok": False,
        "run_tag": run_tag,
        "output_dir": str(output_dir),
        "serial": serial,
    }

    try:
        reset_token = f"calendar-approval-reset-{uuid.uuid4()}"
        _broadcast(
            adb,
            serial,
            "com.dynamicworld.harness/.HarnessCommandReceiver",
            "com.dynamicworld.harness.RESET",
            "--es",
            "reset_token",
            reset_token,
        )
        reset_state = _wait_for(
            lambda: (
                state
                if (state := world_stream.reset_status()).get("reset_generation") == reset_token
                else None
            ),
            "Observation Harness reset",
        )
        calendar_episode = f"calendar-approval-{uuid.uuid4()}"
        _broadcast(
            adb,
            serial,
            "com.dynamicworld.calendar/.receiver.CommandReceiver",
            "com.dynamicworld.calendar.RESET",
            "--es",
            "task_seed_b64",
            _seed_b64("proactive_calendar_approval", calendar_episode),
        )
        _wait_for(
            lambda: (
                state
                if (state := calendar.reset_status()).get("episode_id") == calendar_episode
                else None
            ),
            "Calendar reset",
        )

        user_registration = user_stream.register(
            client_id=f"calendar-approval-user-{uuid.uuid4()}",
            start_sequence=0,
        )
        if user_registration.get("ok") is not True:
            raise RuntimeError(f"user stream registration failed: {user_registration}")
        user_registered = True
        world_registration = world_stream.register(
            client_id=f"calendar-approval-world-{uuid.uuid4()}",
            start_sequence=0,
        )
        if world_registration.get("ok") is not True:
            raise RuntimeError(f"world stream registration failed: {world_registration}")
        world_registered = True

        store = IntentStore(store_path)
        session_id = "proactive_calendar_approval"
        intent_id = "intent_calendar_approval"
        ingress = SessionIngress(store)
        initial = ingress.ingest_user_message(
            session_id=session_id,
            message_id="instruction_create_calendar_after_approval",
            text="请先征得我的同意，再创建明天上午的项目复盘日程。",
            message_kind="new",
            intent_id=intent_id,
            source="trusted_host.demo_instruction",
        )
        initial_lifecycle = store.get_intent(intent_id).lifecycle

        gateway = ToolGateway(store, session_id=session_id)
        register_user_tools(gateway, notifier=system)
        register_calendar_tools(gateway, calendar)
        builder = ActivationBuilder(store, tool_schemas=gateway.schemas())
        core_events = IntentStoreEventStream(
            store,
            session_id=session_id,
            cursor_id="proactive-runtime",
            event_types=("user_instruction", "user_reply"),
        )
        orchestrator = ActivationOrchestrator(
            store,
            session_id,
            builder,
            core_events,
            question_recovery=gateway,
        )

        prompt = "是否允许我创建“项目复盘”日程？"
        calendar_arguments = {
            "title": "项目复盘",
            "start_time": 1_800_000_000_000,
            "end_time": 1_800_003_600_000,
            "location": "会议室 A",
            "description": "经用户显式批准创建",
        }
        proposed_action = {
            "tool_name": "calendar_create_event",
            "arguments": calendar_arguments,
            "valid_for_ms": 300_000,
        }
        required_scope = {
            "tools": ["calendar_create_event"],
            "resources": [],
            "arguments": calendar_arguments,
            "expected_version": None,
            "max_uses": 1,
            "valid_for_ms": 300_000,
        }
        first_result = orchestrator.process_once(ScriptedRuntime(gateway, [
            ScriptStep.of(call(
                "user_ask",
                call_id="ask_calendar_create",
                intent_id=intent_id,
                arguments={"text": prompt, "proposed_action": proposed_action},
            )),
        ]))
        if first_result is None:
            raise RuntimeError("initial user instruction did not activate the runtime")
        if (
            first_result.status.value != "awaiting_user"
            or first_result.decision.value != "ask"
        ):
            raise RuntimeError(f"unexpected first result: {first_result}")
        question_id = str(first_result.tool_results[0].data["question_id"])
        question_operation_id = str(first_result.tool_results[0].data["operation_id"])
        open_question = _wait_for(
            lambda: (
                state
                if (state := system.question_status(question_id=question_id)).get("status") == "open"
                else None
            ),
            "native question to become open",
        )
        lifecycle_after_ask = store.get_intent(intent_id).lifecycle
        world_before_reply = world_stream.drain()
        if world_before_reply.get("ok") is not True:
            raise RuntimeError(f"world stream drain failed: {world_before_reply}")
        question_self_wakes = [
            event
            for event in world_before_reply.get("events", [])
            if event.get("channel_id") == "ha_user_questions"
        ]
        if question_self_wakes:
            raise RuntimeError("user question notification re-entered the world-event stream")

        click_point = _click_question_action(
            adb,
            serial,
            action_text="Approve",
            prompt_text=prompt,
            ui_dump_path=output_dir / "question_ui.xml",
            screenshot_path=output_dir / "question_before_approve.png",
        )
        raw_reply_batch = _wait_for(
            lambda: (
                batch
                if (batch := user_stream.drain(max_messages=1)).get("messages")
                else None
            ),
            "Android Approve reply",
        )
        raw_reply = dict(raw_reply_batch["messages"][0])
        forbidden_reply_fields = {
            "scope", "required_scope", "authorization_scope", "authorization_id"
        } & set(raw_reply)
        if forbidden_reply_fields:
            raise RuntimeError(f"Android reply injected authority: {forbidden_reply_fields}")

        accepted_reply = AndroidUserMessageIngress(
            session_id,
            ingress,
            user_stream,
        ).process_once()
        if accepted_reply is None or accepted_reply.disposition.value != "approve":
            raise RuntimeError(f"unexpected accepted reply: {accepted_reply}")
        if not accepted_reply.ingress_result.authorization_id:
            raise RuntimeError("Approve did not create a scoped authorization")
        authorization = store.get_authorization(
            accepted_reply.ingress_result.authorization_id
        )
        if dict(authorization.scope) != required_scope:
            raise RuntimeError("reply authorization did not copy Question.required_scope exactly")
        lifecycle_after_reply = store.get_intent(intent_id).lifecycle

        second_result = orchestrator.process_once(ScriptedRuntime(gateway, [
            ScriptStep.of(call(
                "calendar_create_event",
                call_id="create_approved_calendar_event",
                intent_id=intent_id,
                arguments=calendar_arguments,
            )),
        ]))
        if second_result is None:
            raise RuntimeError("user reply did not activate the runtime")
        if (
            second_result.status.value != "succeeded"
            or second_result.decision.value != "act"
        ):
            raise RuntimeError(f"unexpected second result: {second_result}")

        operations = store.list_operations(session_id)
        create_operations = [
            operation
            for operation in operations
            if operation.tool_name == "calendar_create_event"
            and operation.status.value == "succeeded"
        ]
        if len(create_operations) != 1:
            raise RuntimeError(f"expected one successful Calendar create: {create_operations}")
        operation = create_operations[0]
        if operation.authorization_id != authorization.authorization_id:
            raise RuntimeError("Calendar create did not use the reply authorization")
        authorization_after_effect = store.get_authorization(authorization.authorization_id)
        if authorization_after_effect.status != "consumed":
            raise RuntimeError("one-shot reply authorization was not consumed atomically")
        if not operation.resource_ref:
            raise RuntimeError("Calendar create receipt lost its created resource")
        resource = store.get_resource(operation.resource_ref)
        if resource.owner_intent_id != intent_id:
            raise RuntimeError("created Calendar resource lost causal ownership")
        live_event = calendar.get_event(resource.handle)
        if (
            live_event.get("ok") is not True
            or live_event.get("title") != "项目复盘"
            or live_event.get("status") != "confirmed"
        ):
            raise RuntimeError(f"real Android Calendar state diverged: {live_event}")
        calendar_outbox = _wait_for(
            lambda: (
                state
                if (state := calendar.outbox_status(operation.operation_id)).get("delivery_status")
                == "delivered"
                else None
            ),
            "Calendar create outbox",
        )
        effect_receipt = _wait_for(
            lambda: (
                state
                if (state := world_stream.effect_status(operation.operation_id)).get("effect_type")
                == "event_created"
                else None
            ),
            "Harness Calendar effect receipt",
        )
        answered_question = system.question_status(question_id=question_id)
        if answered_question.get("status") != "answered":
            raise RuntimeError(f"Android question was not answered: {answered_question}")
        user_stream_status = user_stream.status()
        if int(user_stream_status.get("ack_through", -1)) != accepted_reply.sequence:
            raise RuntimeError(f"Android reply ACK did not converge: {user_stream_status}")
        run_results = store.list_run_results(session_id)
        if len(run_results) != 2:
            raise RuntimeError(f"expected exactly two fresh activations: {run_results}")
        final_lifecycle = store.get_intent(intent_id).lifecycle

        harness_apk = project_root / "apps/harness/app/build/outputs/apk/debug/app-debug.apk"
        calendar_apk = project_root / "apps/calendar/app/build/outputs/apk/debug/app-debug.apk"
        if not harness_apk.exists() or not calendar_apk.exists():
            raise RuntimeError("local Harness/Calendar APK evidence is missing")
        harness_local_hash = _sha256(harness_apk)
        calendar_local_hash = _sha256(calendar_apk)
        harness_installed_hash = _installed_apk_sha256(
            adb, serial, "com.dynamicworld.harness"
        )
        calendar_installed_hash = _installed_apk_sha256(
            adb, serial, "com.dynamicworld.calendar"
        )
        if harness_local_hash != harness_installed_hash:
            raise RuntimeError("installed Harness APK does not match the local build")
        if calendar_local_hash != calendar_installed_hash:
            raise RuntimeError("installed Calendar APK does not match the local build")
        summary.update({
            "ok": True,
            "research_slice": (
                "user_instruction -> visible Android ask -> explicit Approve -> "
                "exact one-shot authorization -> fresh user_reply activation -> real Calendar create"
            ),
            "session_id": session_id,
            "intent_id": intent_id,
            "initial_event_id": initial.event_id,
            "initial_instruction_transport": (
                "trusted host SessionIngress demo; visible Android NEW ingress is "
                "validated separately, while trusted continuation routing remains future work"
            ),
            "initial_lifecycle": initial_lifecycle.value,
            "lifecycle_after_ask": lifecycle_after_ask.value,
            "lifecycle_after_reply": lifecycle_after_reply.value,
            "final_lifecycle": final_lifecycle.value,
            "first_activation": first_result.activation_id,
            "first_status": first_result.status.value,
            "first_decision": first_result.decision.value,
            "second_activation": second_result.activation_id,
            "second_status": second_result.status.value,
            "second_decision": second_result.decision.value,
            "fresh_activation_count": len(run_results),
            "question_id": question_id,
            "question_operation_id": question_operation_id,
            "question_android_status_before_reply": open_question.get("status"),
            "question_android_status_after_reply": answered_question.get("status"),
            "approve_click_point": list(click_point),
            "raw_reply": raw_reply,
            "reply_disposition": accepted_reply.disposition.value,
            "reply_sequence": accepted_reply.sequence,
            "reply_ack_through": int(user_stream_status["ack_through"]),
            "authorization_id": authorization.authorization_id,
            "authorization_scope": dict(authorization.scope),
            "authorization_status_after_effect": authorization_after_effect.status,
            "calendar_operation_id": operation.operation_id,
            "calendar_resource_ref": resource.resource_ref,
            "calendar_handle": resource.handle,
            "calendar_owner_intent_id": resource.owner_intent_id,
            "calendar_resource_version": resource.version,
            "calendar_live_state": live_event,
            "calendar_outbox": calendar_outbox,
            "harness_effect": effect_receipt,
            "question_self_wake_events": len(question_self_wakes),
            "world_events_before_reply": world_before_reply.get("events", []),
            "android_reset_generation": reset_state.get("reset_generation"),
            "android_build_fingerprint": _adb_shell(
                adb, serial, "getprop", "ro.build.fingerprint"
            ),
            "git_commit": _git_value(project_root, "rev-parse", "HEAD"),
            "git_dirty": bool(_git_value(project_root, "status", "--porcelain")),
            "apk_evidence": {
                "harness": {
                    "package": "com.dynamicworld.harness",
                    "local_path": str(harness_apk),
                    "local_sha256": harness_local_hash,
                    "installed_sha256": harness_installed_hash,
                },
                "calendar": {
                    "package": "com.dynamicworld.calendar",
                    "local_path": str(calendar_apk),
                    "local_sha256": calendar_local_hash,
                    "installed_sha256": calendar_installed_hash,
                },
            },
            "artifacts": {
                "intent_store": str(store_path),
                "question_ui": str(output_dir / "question_ui.xml"),
                "question_screenshot": str(output_dir / "question_before_approve.png"),
            },
        })
        return summary
    except Exception as exc:
        summary["error"] = f"{type(exc).__name__}:{exc}"
        raise
    finally:
        if store is not None:
            store.close()
        if user_registered:
            try:
                user_stream.unregister()
            except Exception as exc:
                cleanup_errors.append(f"user_stream_unregister:{exc}")
        if world_registered:
            try:
                world_stream.unregister()
            except Exception as exc:
                cleanup_errors.append(f"world_stream_unregister:{exc}")
        try:
            _adb_shell(adb, serial, "cmd", "statusbar", "collapse")
        except Exception as exc:
            cleanup_errors.append(f"statusbar_collapse:{exc}")
        if not args.keep_device_state:
            try:
                cleanup_token = f"calendar-approval-cleanup-{uuid.uuid4()}"
                _broadcast(
                    adb,
                    serial,
                    "com.dynamicworld.harness/.HarnessCommandReceiver",
                    "com.dynamicworld.harness.RESET",
                    "--es",
                    "reset_token",
                    cleanup_token,
                )
                _wait_for(
                    lambda: (
                        state
                        if (state := world_stream.reset_status()).get("reset_generation")
                        == cleanup_token
                        else None
                    ),
                    "Harness cleanup",
                )
            except Exception as exc:
                cleanup_errors.append(f"harness_cleanup:{exc}")
            try:
                cleanup_episode = f"calendar-approval-cleanup-{uuid.uuid4()}"
                _broadcast(
                    adb,
                    serial,
                    "com.dynamicworld.calendar/.receiver.CommandReceiver",
                    "com.dynamicworld.calendar.RESET",
                    "--es",
                    "task_seed_b64",
                    _seed_b64("proactive_calendar_approval_cleanup", cleanup_episode),
                )
                _wait_for(
                    lambda: (
                        state
                        if (state := calendar.reset_status()).get("episode_id")
                        == cleanup_episode
                        else None
                    ),
                    "Calendar cleanup",
                )
            except Exception as exc:
                cleanup_errors.append(f"calendar_cleanup:{exc}")
        summary["cleanup_errors"] = cleanup_errors
        if cleanup_errors:
            summary["ok"] = False
        summary_path.write_text(
            json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )


def parse_args() -> argparse.Namespace:
    project_root = Path(__file__).resolve().parents[3]
    sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    default_adb = os.environ.get(
        "OSNATIVEWORLD_ADB",
        str(Path(sdk) / "platform-tools/adb") if sdk else "adb",
    )
    parser = argparse.ArgumentParser(
        description="Run the real Android visible ask/reply -> scoped Calendar create demo."
    )
    parser.add_argument("--project-root", default=str(project_root))
    parser.add_argument(
        "--output-dir",
        default=str(project_root / ".agent/demos/proactive_calendar_approval"),
    )
    parser.add_argument("--adb", default=default_adb)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--keep-device-state", action="store_true")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    try:
        summary = run_demo(args)
    except Exception as exc:
        print(
            json.dumps(
                {"ok": False, "error": f"{type(exc).__name__}:{exc}"},
                ensure_ascii=False,
                sort_keys=True,
            ),
            file=sys.stderr,
        )
        return 1
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    return 0 if summary.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
