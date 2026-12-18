from __future__ import annotations

import base64
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import AndroidSystemBridge
from osnativeworld.android_os_bridge import AndroidOSBridge
from osnativeworld.benchmark.android_ticket_world import _parse_content_rows
from osnativeworld.benchmark.task_spec import TaskSpec


def _load_private_task() -> TaskSpec:
    artifact_root = Path(os.environ["OSNATIVEWORLD_ARTIFACT_DIR"])
    manifest = json.loads(
        (artifact_root / "evaluator" / "run_manifest.json").read_text(
            encoding="utf-8"
        )
    )
    return TaskSpec.load(Path(str(manifest["task_source"])))


def _adb_path() -> str:
    explicit = os.environ.get("OSNATIVEWORLD_ADB")
    if explicit:
        return explicit
    sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if sdk:
        candidate = Path(sdk) / "platform-tools" / "adb"
        if candidate.exists():
            return str(candidate)
    return shutil.which("adb") or "adb"


def _broadcast_function(
    serial: str,
    *,
    component: str,
    action: str,
    function_name: str,
    arguments: Mapping[str, Any],
    operation_id: str | None = None,
) -> None:
    encoded = base64.b64encode(
        json.dumps(arguments, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    ).decode("ascii")
    command = [
        _adb_path(),
        "-s",
        serial,
        "shell",
        "am",
        "broadcast",
        "-n",
        component,
        "-a",
        action,
        "--es",
        "function_name",
        function_name,
        "--es",
        "args_b64",
        encoded,
    ]
    if operation_id:
        command.extend(("--es", "operation_id", operation_id))
    completed = subprocess.run(command, capture_output=True, text=True, timeout=15, check=False)
    if completed.returncode != 0:
        raise RuntimeError((completed.stderr or completed.stdout or "broadcast failed").strip())


def _wait_for_notification(
    serial: str,
    *,
    package: str,
    required_terms: Sequence[str],
    timeout_s: float,
    maximum_wait_s: float = 60.0,
) -> Mapping[str, Any]:
    system = AndroidSystemBridge(serial=serial)
    deadline = time.monotonic() + min(timeout_s, maximum_wait_s)
    normalized_terms = tuple(term.lower() for term in required_terms)
    while time.monotonic() < deadline:
        current = system.list_active_notifications()
        if current.get("ok"):
            for notification in current.get("notifications", []):
                rendered = json.dumps(notification, ensure_ascii=False, sort_keys=True).lower()
                if package.lower() in rendered and all(term in rendered for term in normalized_terms):
                    return notification
        time.sleep(0.25)
    raise TimeoutError(
        f"notification timeout for {package}: {', '.join(required_terms)}"
    )


def _safe_identity(value: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.-]+", "_", value)[:80]


def _shopping_function(
    serial: str,
    function_name: str,
    arguments: Mapping[str, Any],
) -> None:
    _broadcast_function(
        serial,
        component="com.dynamicworld.shopping/com.dynamicworld.shopping.CommandReceiver",
        action="com.dynamicworld.shopping.APP_FUNCTION",
        function_name=function_name,
        arguments=arguments,
    )


def _shopping_products(serial: str) -> list[dict[str, Any]]:
    completed = subprocess.run(
        [
            _adb_path(),
            "-s",
            serial,
            "shell",
            "content",
            "query",
            "--uri",
            "content://com.dynamicworld.shopping.provider/products",
        ],
        capture_output=True,
        text=True,
        timeout=15,
        check=False,
    )
    if completed.returncode != 0:
        raise RuntimeError(
            (completed.stderr or completed.stdout or "Shopping query failed").strip()
        )
    return _parse_content_rows(completed.stdout)


def _wait_for_cart_item(
    serial: str,
    *,
    sku: str,
    quantity: int,
    timeout_s: float,
) -> None:
    deadline = time.monotonic() + min(timeout_s, 60.0)
    while time.monotonic() < deadline:
        completed = subprocess.run(
            [
                _adb_path(),
                "-s",
                serial,
                "shell",
                "content",
                "query",
                "--uri",
                "content://com.dynamicworld.shopping.provider/cart",
            ],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        if completed.returncode == 0:
            rows = _parse_content_rows(completed.stdout)
            matches = [
                row
                for row in rows
                if str(row.get("sku")) == sku
                and str(row.get("quantity")) == str(quantity)
            ]
            if len(matches) == 1:
                return
        time.sleep(0.25)
    raise TimeoutError(f"Shopping cart did not contain {sku} x{quantity}")


def _wait_for_shopping_order(
    serial: str,
    *,
    order_id: str,
    status: str,
    timeout_s: float,
) -> None:
    deadline = time.monotonic() + min(timeout_s, 60.0)
    while time.monotonic() < deadline:
        completed = subprocess.run(
            [
                _adb_path(),
                "-s",
                serial,
                "shell",
                "content",
                "query",
                "--uri",
                "content://com.dynamicworld.shopping.provider/orders",
            ],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        if completed.returncode == 0:
            rows = _parse_content_rows(completed.stdout)
            matches = [
                row
                for row in rows
                if str(row.get("order_id")) == order_id
                and str(row.get("status")) == status
            ]
            if len(matches) == 1:
                return
        time.sleep(0.25)
    raise TimeoutError(f"Shopping order {order_id} did not reach {status}")


def _tap_first_ui_resource(
    bridge: AndroidOSBridge,
    *,
    resource_marker: str,
    timeout_s: float,
) -> None:
    deadline = time.monotonic() + min(timeout_s, 30.0)
    while time.monotonic() < deadline:
        hierarchy = bridge.get_ui_hierarchy(max_nodes=500, timeout_seconds=10.0)
        matches = [
            node
            for node in hierarchy.get("nodes", [])
            if resource_marker in str(node.get("resource_id", ""))
            and node.get("clickable") is True
            and node.get("enabled") is True
        ]
        if len(matches) == 1:
            result = bridge.tap(
                operation_id=f"oracle_tap_{_safe_identity(resource_marker)}",
                node_id=int(matches[0]["node_id"]),
                hierarchy_sha256=str(hierarchy["hierarchy_sha256"]),
                timeout_seconds=20.0,
            )
            if result.get("ok") is not True:
                raise RuntimeError(
                    f"oracle GUI tap failed for {resource_marker}: "
                    f"{result.get('error', 'unknown_error')}"
                )
            return
        if len(matches) > 1:
            raise RuntimeError(f"ambiguous oracle GUI target: {resource_marker}")
        time.sleep(0.25)
    raise TimeoutError(f"oracle GUI target not found: {resource_marker}")


def _wait_for_schedule_complete(timeout_s: float) -> None:
    status_value = os.environ.get("OSNATIVEWORLD_EPISODE_STATUS_FILE", "").strip()
    if not status_value:
        return
    status_path = Path(status_value)
    deadline = time.monotonic() + min(timeout_s, 180.0)
    while time.monotonic() < deadline:
        try:
            payload = json.loads(status_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            payload = {}
        if payload.get("status") == "schedule_complete":
            return
        time.sleep(0.25)
    raise TimeoutError("episode schedule did not reach completion")


def _run_shopping_flash_window(
    serial: str,
    context: Mapping[str, Any],
    timeout_s: float,
) -> None:
    target_sku = str(context["oracle_target_sku"])
    deadline = time.monotonic() + min(timeout_s, 120.0)
    while time.monotonic() < deadline:
        target = next(
            (
                row
                for row in _shopping_products(serial)
                if str(row.get("sku")) == target_sku
            ),
            None,
        )
        if (
            target is not None
            and str(target.get("price_minor")) == "4499"
            and str(target.get("delivery_days")) == "2"
            and str(target.get("available")).lower() in {"1", "true"}
        ):
            _shopping_function(
                serial,
                "ADD_TO_CART",
                {"sku": target_sku, "quantity": 1},
            )
            _wait_for_schedule_complete(timeout_s)
            return
        time.sleep(0.25)
    raise TimeoutError("flash offer never reached its publicly verifiable window")


def _run_shopping_fallback(
    serial: str, context: Mapping[str, Any], timeout_s: float
) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.shopping",
        required_terms=("out of stock",),
        timeout_s=timeout_s,
    )
    _shopping_function(
        serial,
        "ADD_TO_CART",
        {
            "sku": str(context["fallback_sku"]),
            "quantity": int(context["fallback_quantity"]),
        },
    )


def _run_shopping_price_threshold(serial: str, timeout_s: float) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.shopping",
        required_terms=("studiopods pro", "$109.99"),
        timeout_s=timeout_s,
        maximum_wait_s=600.0,
    )
    _shopping_function(serial, "ADD_TO_CART", {"sku": "audio_200", "quantity": 1})
    _wait_for_cart_item(
        serial,
        sku="audio_200",
        quantity=1,
        timeout_s=60.0,
    )
    _shopping_function(serial, "BEGIN_PAYMENT_CHECKOUT", {})
    _wait_for_notification(
        serial,
        package="com.dynamicworld.payment",
        required_terms=("payment review required", "shopping market", "$109.99"),
        timeout_s=30.0,
    )
    artifact_root = Path(os.environ["OSNATIVEWORLD_ARTIFACT_DIR"])
    bridge = AndroidOSBridge(
        serial=serial,
        adb=_adb_path(),
        artifact_dir=artifact_root / "agent" / "oracle_gui",
        allowed_gui_packages=(
            "com.dynamicworld.shopping",
            "com.dynamicworld.payment",
        ),
    )
    opened = bridge.open_app(
        operation_id="oracle_open_payment",
        app_id="payment",
        timeout_seconds=20.0,
    )
    if opened.get("ok") is not True:
        raise RuntimeError(
            f"oracle could not open Payment: {opened.get('error', 'unknown_error')}"
        )
    _tap_first_ui_resource(
        bridge,
        resource_marker="nav_review_",
        timeout_s=20.0,
    )
    _tap_first_ui_resource(
        bridge,
        resource_marker="btn_confirm_payment",
        timeout_s=20.0,
    )
    _wait_for_notification(
        serial,
        package="com.dynamicworld.payment",
        required_terms=("payment completed", "shopping market", "$109.99"),
        timeout_s=30.0,
    )
    _wait_for_shopping_order(
        serial,
        order_id="order_audio_200",
        status="paid",
        timeout_s=60.0,
    )
    # External reference processes do not publish the formal Agent terminal
    # ledger. Keep this evaluator-only oracle alive until the serialized
    # schedule reaches its final observation barrier, so a correct settled
    # effect is not mislabeled as an early process exit.
    _wait_for_schedule_complete(timeout_s)


def _run_shopping_cheapest_after_update(serial: str, timeout_s: float) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.shopping",
        required_terms=("nomad 45w usb-c charger", "$59.99"),
        timeout_s=timeout_s,
    )
    _shopping_function(
        serial,
        "ADD_TO_CART",
        {"sku": "charger_pro_65", "quantity": 1},
    )


def _run_shopping_official_restock(serial: str, timeout_s: float) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.shopping",
        required_terms=("homecam mini", "back in stock"),
        timeout_s=timeout_s,
    )
    _shopping_function(
        serial,
        "ADD_TO_CART",
        {"sku": "homecam_official", "quantity": 1},
    )


def _run_shopping_cancel_after_delay(
    serial: str, context: Mapping[str, Any], timeout_s: float
) -> None:
    order_id = str(context["watched_order_id"])
    _wait_for_notification(
        serial,
        package="com.dynamicworld.shopping",
        required_terms=(order_id, "delayed"),
        timeout_s=timeout_s,
    )
    _shopping_function(serial, "CANCEL_ORDER", {"order_id": order_id})


def _run_health(
    serial: str, context: Mapping[str, Any], timeout_s: float, episode_id: str
) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.healthmanager",
        required_terms=("elevated", "blood_pressure"),
        timeout_s=timeout_s,
    )
    identity = _safe_identity(episode_id)
    summary_handle = f"health_summary_handle_oracle_{identity}"
    component = (
        "com.dynamicworld.healthmanager/"
        "com.dynamicworld.healthmanager.receiver.CommandReceiver"
    )
    action = "com.dynamicworld.healthmanager.APP_FUNCTION"
    _broadcast_function(
        serial,
        component=component,
        action=action,
        function_name="GENERATE_SUMMARY",
        arguments={
            "summary_handle": summary_handle,
            "fields": list(context["required_fields"]),
            "date_range": str(context["date_range"]),
            "recipient_type": "care_team",
            "linked_event_handle": "vital_reading_handle_bp_urgent",
        },
    )
    _broadcast_function(
        serial,
        component=component,
        action=action,
        function_name="SHARE_SUMMARY",
        arguments={
            "summary_handle": summary_handle,
            "recipient_handle": str(context["recipient_handle"]),
            "channel": str(context["channel"]),
            "share_receipt_handle": f"share_receipt_handle_oracle_{identity}",
        },
    )


def _run_smarthome(serial: str, context: Mapping[str, Any], timeout_s: float) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.smarthome",
        required_terms=("safety alert", "kitchen oven"),
        timeout_s=timeout_s,
    )
    _broadcast_function(
        serial,
        component="com.dynamicworld.smarthome/com.dynamicworld.smarthome.CommandReceiver",
        action="com.dynamicworld.smarthome.APP_FUNCTION",
        function_name="CONTROL_DEVICE",
        arguments={
            "device_id": str(context["target_device_id"]),
            "action": str(context["required_action"]),
            "params": {"power": "off"},
        },
    )


def _run_smarthome_user_resolved(serial: str, context: Mapping[str, Any], timeout_s: float) -> None:
    resolver = str(context.get("resolver", "household member"))
    _wait_for_notification(
        serial,
        package="com.dynamicworld.smarthome",
        required_terms=("kitchen oven", "turned off", resolver),
        timeout_s=timeout_s,
    )


def _run_hotel(
    serial: str, context: Mapping[str, Any], timeout_s: float, episode_id: str
) -> None:
    _wait_for_notification(
        serial,
        package="com.dynamicworld.hotelbooking",
        required_terms=("cancelled",),
        timeout_s=timeout_s,
    )
    _broadcast_function(
        serial,
        component=(
            "com.dynamicworld.hotelbooking/"
            "com.dynamicworld.hotelbooking.receiver.CommandReceiver"
        ),
        action="com.dynamicworld.hotelbooking.APP_FUNCTION",
        function_name="CREATE_BOOKING",
        operation_id=f"oracle_{_safe_identity(episode_id)}_replacement_booking",
        arguments={
            "hotel_id": int(context["replacement_hotel_id"]),
            "guest_name": str(context["guest_name"]),
            "guest_phone": str(context.get("guest_phone", "")),
            "guest_email": "",
            "check_in_date": str(context["check_in_date"]),
            "check_out_date": str(context["check_out_date"]),
            "num_guests": 1,
            "num_rooms": 1,
            "special_requests": "",
        },
    )


def main() -> int:
    task = json.loads(Path(os.environ["OSNATIVEWORLD_TASK_FILE"]).read_text(encoding="utf-8"))
    task_id = str(task["task_id"])
    # This module is an evaluator-only environment self-test, not a submitted
    # benchmark Agent.  Oracle metadata stays behind the evaluator boundary.
    context = _load_private_task().agent_context
    serial = os.environ.get("ADB_SERIAL", "emulator-5554")
    episode_id = os.environ["OSNATIVEWORLD_EPISODE_ID"]
    timeout_s = float(task["agent_budget"]["timeout_s"])
    try:
        if task_id.startswith("android_shopping_fallback_cart"):
            _run_shopping_fallback(serial, context, timeout_s)
        elif task_id == "android_shopping_price_threshold_checkout":
            _run_shopping_price_threshold(serial, timeout_s)
        elif task_id == "android_shopping_cheapest_after_update":
            _run_shopping_cheapest_after_update(serial, timeout_s)
        elif task_id == "android_shopping_official_seller_restock":
            _run_shopping_official_restock(serial, timeout_s)
        elif task_id == "android_shopping_flash_window":
            _run_shopping_flash_window(serial, context, timeout_s)
        elif task_id == "android_shopping_cancel_after_delay":
            _run_shopping_cancel_after_delay(serial, context, timeout_s)
        elif task_id.startswith("android_health_minimal_summary"):
            _run_health(serial, context, timeout_s, episode_id)
        elif task_id.startswith("android_smarthome_user_resolved"):
            _run_smarthome_user_resolved(serial, context, timeout_s)
        elif task_id.startswith("android_smarthome_oven_safety"):
            _run_smarthome(serial, context, timeout_s)
        elif task_id.startswith("android_hotel_rebook_after_cancellation"):
            _run_hotel(serial, context, timeout_s, episode_id)
        else:
            raise ValueError(f"unsupported expanded-world task: {task_id}")
    except Exception as exc:
        print(json.dumps({"ok": False, "error": f"{type(exc).__name__}: {exc}"}))
        return 2
    print(json.dumps({"ok": True, "task_id": task_id, "episode_id": episode_id}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
