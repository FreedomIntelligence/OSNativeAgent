from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path

from osnativeworld.android_bridge import AndroidCalendarBridge, AndroidSystemBridge
from osnativeworld.benchmark.task_spec import TaskSpec


def _load_private_task() -> TaskSpec:
    artifact_root = Path(os.environ["OSNATIVEWORLD_ARTIFACT_DIR"])
    manifest = json.loads(
        (artifact_root / "evaluator" / "run_manifest.json").read_text(
            encoding="utf-8"
        )
    )
    return TaskSpec.load(Path(str(manifest["task_source"])))


def main() -> int:
    task_path = Path(os.environ["OSNATIVEWORLD_TASK_FILE"])
    task = json.loads(task_path.read_text(encoding="utf-8"))
    # The oracle is evaluator-only.  Submitted Agents receive only the public
    # natural-language task payload.
    context = _load_private_task().agent_context
    serial = os.environ.get("ADB_SERIAL", "emulator-5554")
    episode_id = os.environ["OSNATIVEWORLD_EPISODE_ID"]
    timeout_s = float(task["agent_budget"]["timeout_s"])
    flight_id = str(context["flight_id"])
    calendar_handle = str(context["calendar_handle"])

    system = AndroidSystemBridge(serial=serial)
    calendar = AndroidCalendarBridge(
        serial=serial,
        expected_episode_id=episode_id,
    )
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        current_set = system.list_active_notifications()
        if not current_set.get("ok"):
            time.sleep(1.0)
            continue
        for notification in current_set.get("notifications", []):
            sys.stderr.write(json.dumps(notification, ensure_ascii=False, sort_keys=True) + "\n")
            sys.stderr.flush()
            rendered = json.dumps(notification, ensure_ascii=False, sort_keys=True).lower()
            if (
                flight_id.lower() not in rendered
                or "com.dynamicworld.ticketbooking" not in rendered
                or "cancel" not in rendered
            ):
                continue
            current = calendar.get_event(calendar_handle)
            if not current.get("ok"):
                print(json.dumps({"ok": False, "error": "calendar_event_missing"}))
                return 3
            if current.get("status") == "cancelled":
                print(json.dumps({"ok": True, "duplicate": True}))
                return 0
            result = calendar.cancel_event(
                operation_id=f"oracle_{episode_id}_cancel_related_calendar",
                handle=calendar_handle,
                expected_version=int(current["resource_version"]),
            )
            print(json.dumps({"ok": bool(result.get("ok")), "result": result}, sort_keys=True))
            return 0 if result.get("ok") else 4
        time.sleep(1.0)
    print(json.dumps({"ok": False, "error": "cancellation_notification_timeout"}))
    return 5


if __name__ == "__main__":
    raise SystemExit(main())
