from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import time
import uuid
from pathlib import Path
from typing import Any, Callable
from xml.etree import ElementTree

from osnativeworld.android_bridge import (
    AndroidEventStream,
    AndroidSystemBridge,
    AndroidUserMessageStream,
)
from osnativeworld.android_user_ingress import AndroidUserMessageIngress
from osnativeworld.core import IntentStore, SessionIngress, UserMessageKind


INSTRUCTION_TEXT = "Remind me when battery falls below 20 percent"
ACTIVITY = "com.dynamicworld.harness/.InstructionActivity"
INPUT_ID = "com.dynamicworld.harness:id/instruction_input"
SUBMIT_ID = "com.dynamicworld.harness:id/instruction_submit"
STATUS_ID = "com.dynamicworld.harness:id/instruction_status"
SAVED_TEXT = "Saved. The agent can now ingest this instruction."


def _run(
    adb: str,
    serial: str,
    *args: str,
    timeout: float = 30.0,
    check: bool = True,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [adb, "-s", serial, *args],
        check=check,
        capture_output=True,
        text=True,
        timeout=timeout,
    )


def _shell(adb: str, serial: str, *args: str, timeout: float = 30.0) -> str:
    return _run(adb, serial, "shell", *args, timeout=timeout).stdout.strip()


def _wait_for(check: Callable[[], Any], label: str, timeout: float = 30.0) -> Any:
    deadline = time.monotonic() + timeout
    last: Any = None
    while time.monotonic() < deadline:
        last = check()
        if last is not None and last is not False:
            return last
        time.sleep(0.2)
    raise TimeoutError(f"timeout waiting for {label}: {last}")


def _dump_ui(adb: str, serial: str, destination: Path) -> ElementTree.Element:
    remote = "/sdcard/osnative_instruction_ingress.xml"
    _shell(adb, serial, "uiautomator", "dump", remote)
    raw = _shell(adb, serial, "cat", remote)
    destination.write_text(raw, encoding="utf-8")
    return ElementTree.fromstring(raw)


def _bounds_center(bounds: str) -> tuple[int, int]:
    matched = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
    if matched is None:
        raise RuntimeError(f"invalid_ui_bounds:{bounds}")
    left, top, right, bottom = map(int, matched.groups())
    return (left + right) // 2, (top + bottom) // 2


def _node_by_id(root: ElementTree.Element, resource_id: str) -> ElementTree.Element | None:
    return next(
        (node for node in root.iter("node") if node.attrib.get("resource-id") == resource_id),
        None,
    )


def _tap_node(adb: str, serial: str, node: ElementTree.Element) -> tuple[int, int]:
    x, y = _bounds_center(node.attrib.get("bounds", ""))
    _shell(adb, serial, "input", "tap", str(x), str(y))
    return x, y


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


class _FailFirstAckStream:
    """One-shot lost-ACK fault around a real Android durable stream."""

    def __init__(self, delegate: AndroidUserMessageStream):
        self.delegate = delegate
        self.failed = False

    def renew(self) -> dict[str, Any]:
        return self.delegate.renew()

    def drain(
        self,
        *,
        after_sequence: int | None = None,
        max_messages: int | None = None,
    ) -> dict[str, Any]:
        return self.delegate.drain(
            after_sequence=after_sequence,
            max_messages=max_messages,
        )

    def ack(self, through_sequence: int) -> dict[str, Any]:
        if not self.failed:
            self.failed = True
            return {"ok": False, "error": "simulated_lost_ack"}
        return self.delegate.ack(through_sequence)


def run(args: argparse.Namespace) -> dict[str, Any]:
    run_id = time.strftime("%Y%m%d_%H%M%S") + "_" + uuid.uuid4().hex[:8]
    output_dir = Path(args.output_dir).expanduser().resolve() / run_id
    output_dir.mkdir(parents=True, exist_ok=False)
    ui_initial = output_dir / "ui_initial.xml"
    ui_filled = output_dir / "ui_filled.xml"
    ui_saved = output_dir / "ui_saved.xml"

    _run(args.adb, args.serial, "get-state")
    reset_token = f"instruction_ingress_{run_id}"
    _shell(
        args.adb,
        args.serial,
        "am",
        "broadcast",
        "-n",
        "com.dynamicworld.harness/.HarnessCommandReceiver",
        "-a",
        "com.dynamicworld.harness.RESET",
        "--es",
        "reset_token",
        reset_token,
    )
    status_bridge = AndroidEventStream(adb=args.adb, serial=args.serial)
    _wait_for(
        lambda: (
            state
            if (state := status_bridge.reset_status()).get("reset_generation") == reset_token
            else None
        ),
        "Harness reset",
    )

    stream = AndroidUserMessageStream(adb=args.adb, serial=args.serial)
    registered = stream.register(
        client_id=f"android-instruction-smoke-{run_id}",
        max_messages=10,
    )
    if registered.get("ok") is not True or registered.get("ack_through") != 0:
        raise RuntimeError(f"instruction_stream_register_failed:{registered}")

    store = IntentStore(output_dir / "core.db")
    device_restored = False
    try:
        # This launch carries no extras. Instruction content is entered through
        # the visible EditText below, so the smoke cannot bypass the user UI.
        _shell(args.adb, args.serial, "am", "force-stop", "com.dynamicworld.harness")
        _shell(args.adb, args.serial, "am", "start", "-W", "-n", ACTIVITY)
        initial_root = _wait_for(
            lambda: (
                root
                if _node_by_id(root := _dump_ui(args.adb, args.serial, ui_initial), INPUT_ID)
                is not None
                else None
            ),
            "instruction input Activity",
        )
        input_node = _node_by_id(initial_root, INPUT_ID)
        if input_node is None:
            raise RuntimeError("instruction_input_not_found")
        _tap_node(args.adb, args.serial, input_node)
        if re.fullmatch(r"[A-Za-z0-9 ]+", args.instruction) is None:
            raise ValueError("smoke instruction must use ASCII letters, digits, and spaces")
        _shell(
            args.adb,
            args.serial,
            "input",
            "text",
            args.instruction.replace(" ", "%s"),
        )
        _shell(args.adb, args.serial, "input", "keyevent", "KEYCODE_BACK")
        filled_root = _dump_ui(args.adb, args.serial, ui_filled)
        filled_input = _node_by_id(filled_root, INPUT_ID)
        if filled_input is None or filled_input.attrib.get("text") != args.instruction:
            raise RuntimeError("visible_instruction_text_did_not_roundtrip")
        submit = _node_by_id(filled_root, SUBMIT_ID)
        if submit is None or submit.attrib.get("clickable") != "true":
            raise RuntimeError("instruction_submit_not_available")
        _tap_node(args.adb, args.serial, submit)

        saved_root = _wait_for(
            lambda: (
                root
                if (
                    (status := _node_by_id(
                        root := _dump_ui(args.adb, args.serial, ui_saved),
                        STATUS_ID,
                    )) is not None
                    and status.attrib.get("text") == SAVED_TEXT
                )
                else None
            ),
            "durable instruction UI receipt",
        )
        saved_input = _node_by_id(saved_root, INPUT_ID)
        if saved_input is None or saved_input.attrib.get("text") == args.instruction:
            raise RuntimeError("instruction_input_not_cleared_after_commit")
        screenshot_captured = _capture_screen(
            args.adb,
            args.serial,
            output_dir / "ui_saved.png",
        )

        raw_batch = stream.drain(max_messages=1)
        raw_messages = raw_batch.get("messages", [])
        if len(raw_messages) != 1:
            raise RuntimeError(f"expected_one_android_instruction:{raw_batch}")
        raw = raw_messages[0]
        expected_fields = {
            "sequence",
            "message_id",
            "message_type",
            "decision",
            "text",
            "source",
            "observed_at",
        }
        if set(raw) != expected_fields:
            raise RuntimeError(f"android_instruction_exposed_extra_fields:{sorted(raw)}")
        if (
            raw.get("message_type") != "user_instruction"
            or raw.get("decision") != "new"
            or raw.get("text") != args.instruction
            or raw.get("source") != "android.instruction_activity"
        ):
            raise RuntimeError(f"android_instruction_identity_mismatch:{raw}")

        ingress = SessionIngress(store)
        faulted_stream = _FailFirstAckStream(stream)
        processor = AndroidUserMessageIngress(
            None,
            ingress,
            faulted_stream,
            instruction_session_id=args.primary_session_id,
        )
        try:
            processor.process_once()
        except RuntimeError as exc:
            if str(exc) != "user_message_ack_failed:simulated_lost_ack":
                raise
        else:
            raise RuntimeError("lost_ack_fault_was_not_observed")

        status_before_replay = stream.status()
        if status_before_replay.get("ack_through") != 0:
            raise RuntimeError("simulated_lost_ack_advanced_android_cursor")
        routed_session, routed_intent = AndroidUserMessageIngress._instruction_route(
            str(raw["message_id"]),
            session_id=args.primary_session_id,
        )
        if (
            len(store.list_history(routed_session)) != 1
            or len(store.list_events(routed_session)) != 1
            or len(store.list_intents(routed_session)) != 1
        ):
            raise RuntimeError("first_core_commit_was_not_atomic")

        replay = processor.process_once()
        if replay is None or replay.ingress_result is None:
            raise RuntimeError("android_instruction_replay_not_processed")
        if replay.message_kind != UserMessageKind.NEW or replay.ingress_result.created:
            raise RuntimeError("android_instruction_replay_was_not_idempotent")
        if replay.session_id != routed_session or replay.intent_id != routed_intent:
            raise RuntimeError("android_instruction_route_changed_on_replay")
        status_after_ack = stream.status()
        post_ack = stream.drain(max_messages=1)
        if status_after_ack.get("ack_through") != raw["sequence"]:
            raise RuntimeError("android_instruction_ack_did_not_advance_exactly")
        if post_ack.get("messages") != []:
            raise RuntimeError("acked_android_instruction_was_redelivered")

        intent = store.get_intent(routed_intent)
        event = store.list_events(routed_session)[0]
        history = store.list_history(routed_session)
        if (
            intent.original_request != args.instruction
            or event.event_type != "user_instruction"
            or event.source != "android.instruction_activity"
            or history[0]["content"].get("message_kind") != "new"
        ):
            raise RuntimeError("core_instruction_projection_mismatch")

        # Return the shared emulator to a clean Harness state and restore the
        # setup-owned framework callback service after closing the visible UI.
        _shell(args.adb, args.serial, "am", "force-stop", "com.dynamicworld.harness")
        cleanup_token = f"instruction_cleanup_{run_id}"
        _shell(
            args.adb,
            args.serial,
            "am",
            "broadcast",
            "-n",
            "com.dynamicworld.harness/.HarnessCommandReceiver",
            "-a",
            "com.dynamicworld.harness.RESET",
            "--es",
            "reset_token",
            cleanup_token,
        )
        _wait_for(
            lambda: (
                state
                if (state := status_bridge.reset_status()).get("reset_generation")
                == cleanup_token
                else None
            ),
            "Harness cleanup",
        )
        system = AndroidSystemBridge(adb=args.adb, serial=args.serial)
        started_monitor = system.monitor_start()
        if started_monitor.get("ok") is not True:
            raise RuntimeError(f"system_monitor_restart_failed:{started_monitor}")
        _wait_for(
            lambda: (
                state
                if (
                    (state := system.monitor_status()).get("running") is True
                    and state.get("receiver_registered") is True
                )
                else None
            ),
            "system monitor restoration",
        )
        time.sleep(1.0)
        stable_monitor = system.monitor_status()
        if (
            stable_monitor.get("running") is not True
            or stable_monitor.get("receiver_registered") is not True
        ):
            raise RuntimeError(f"system_monitor_restart_not_stable:{stable_monitor}")
        device_restored = True

        summary = {
            "ok": True,
            "run_id": run_id,
            "transport": "visible_explicit_activity_edittext",
            "hidden_intent_text_extras_used": False,
            "instruction": args.instruction,
            "android_stream_session_id": registered["session_id"],
            "android_sequence": raw["sequence"],
            "android_message_id": raw["message_id"],
            "android_public_fields": sorted(raw),
            "authority_or_core_route_fields_exposed": [],
            "lost_ack_simulated": True,
            "ack_before_replay": status_before_replay["ack_through"],
            "ack_after_replay": status_after_ack["ack_through"],
            "post_ack_messages": post_ack["messages"],
            "core_session_id": routed_session,
            "core_intent_id": routed_intent,
            "core_event_id": event.event_id,
            "core_event_type": event.event_type,
            "core_event_source": event.source,
            "core_history_count": len(history),
            "core_intent_count": len(store.list_intents(routed_session)),
            "replay_created_new_core_state": replay.ingress_result.created,
            "ui_screenshot_captured": screenshot_captured,
            "cleanup_reset_generation": cleanup_token,
            "system_monitor_restored": True,
            "artifact_dir": str(output_dir),
            "core_db_sha256": hashlib.sha256(
                (output_dir / "core.db").read_bytes(),
            ).hexdigest(),
        }
        (output_dir / "summary.json").write_text(
            json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True))
        return summary
    finally:
        store.close()
        if not device_restored:
            _shell(
                args.adb,
                args.serial,
                "am",
                "force-stop",
                "com.dynamicworld.harness",
                timeout=10,
            )
            try:
                AndroidSystemBridge(
                    adb=args.adb,
                    serial=args.serial,
                ).monitor_start()
            except Exception:
                pass


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Visible Android instruction UI -> durable stream -> Core ACK smoke",
    )
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument(
        "--output-dir",
        default=".agent/demos/android_instruction_ingress",
    )
    parser.add_argument("--instruction", default=INSTRUCTION_TEXT)
    parser.add_argument(
        "--primary-session-id",
        default="android_primary_session_v1",
    )
    args = parser.parse_args()
    run(args)


if __name__ == "__main__":
    main()
