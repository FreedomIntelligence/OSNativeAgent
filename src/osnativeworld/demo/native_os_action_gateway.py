"""Run one real Android OS action through the production ToolGateway contract."""

from __future__ import annotations

import argparse
import json
import tempfile
from dataclasses import asdict
from pathlib import Path

from osnativeworld.android_bridge import AndroidSystemBridge
from osnativeworld.core.activation import ActivationBuilder
from osnativeworld.core.intent_store import IntentStore
from osnativeworld.core.tool_gateway import ToolGateway
from osnativeworld.core.types import Authorization, Intent, IntentLifecycle, ToolCall
from osnativeworld.native_os_tools import register_native_os_tools


def run(*, adb: str, serial: str, level_percent: int) -> dict[str, object]:
    if not 0 <= level_percent <= 100:
        raise ValueError("level_percent_must_be_between_0_and_100")
    bridge = AndroidSystemBridge(adb=adb, serial=serial)
    with tempfile.TemporaryDirectory(prefix="osnativeworld-native-action-") as td:
        store = IntentStore(Path(td) / "core.db")
        session_id = store.create_session("native_os_action_demo")
        intent_id = "intent_native_display_demo"
        store.add_intent(
            Intent(
                intent_id,
                f"Set Android display brightness to {level_percent}% and verify it.",
                lifecycle=IntentLifecycle.WATCHING,
            ),
            session_id=session_id,
        )
        store.add_authorization(Authorization(
            "auth_native_display_demo",
            intent_id,
            {
                "tools": ["os_set_display_brightness"],
                "resources": "*",
            },
            source="original_request",
            issued_at=1,
        ))
        gateway = ToolGateway(store, session_id=session_id)
        register_native_os_tools(gateway, bridge)
        builder = ActivationBuilder(store, tool_schemas=gateway.schemas())
        activation = builder.start(
            session_id,
            activation_id="activation_native_display_demo",
            current_time=store.next_causal_time(),
            deadline_ms=30_000,
        )
        gateway.start_run(activation)
        try:
            before = gateway.invoke(ToolCall(
                "call_display_before",
                "os_get_display_state",
                {},
                intent_id=intent_id,
            ))
            effect = gateway.invoke(ToolCall(
                "call_display_write",
                "os_set_display_brightness",
                {"level_percent": level_percent},
                intent_id=intent_id,
            ))
            after = gateway.invoke(ToolCall(
                "call_display_after",
                "os_get_display_state",
                {},
                intent_id=intent_id,
            ))
            operations = store.list_operations(session_id)
            observations = store.list_observations(session_id)
            return {
                "ok": all(item.status.value == "succeeded" for item in (before, effect, after)),
                "serial": serial,
                "tool": "os_set_display_brightness",
                "requested_level_percent": level_percent,
                "before": dict(before.data),
                "effect": dict(effect.data),
                "after": dict(after.data),
                "core_operation_receipt": asdict(operations[-1]) if operations else None,
                "observation_receipt_count": len(observations),
                "bridge_audit": list(bridge.audit_log),
            }
        finally:
            gateway.end_run()
            builder.finish(session_id)
            store.close()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--level-percent", type=int, default=42)
    args = parser.parse_args()
    payload = run(
        adb=args.adb,
        serial=args.serial,
        level_percent=args.level_percent,
    )
    print(json.dumps(payload, ensure_ascii=False, sort_keys=True, indent=2, default=str))
    return 0 if payload["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

