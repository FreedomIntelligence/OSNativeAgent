#!/usr/bin/env python3
"""Reset the frozen DynamicWorld 13-App World set over ADB."""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shlex
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

from osnativeworld.benchmark.android_app_world_base import FixedAndroidWorldConfig
from osnativeworld.benchmark.android_composite_world import CalendarReadbackAndroidWorldAdapter
from osnativeworld.benchmark.android_food_world import FoodAndroidWorldAdapter, FoodAndroidWorldConfig
from osnativeworld.benchmark.android_framework_time import synchronize_android_framework_time
from osnativeworld.benchmark.android_world_settings import restore_v1_world_settings, verify_v1_world_settings
from osnativeworld.benchmark.android_health_world import HealthAndroidWorldAdapter
from osnativeworld.benchmark.android_hotel_world import HotelAndroidWorldAdapter, HotelAndroidWorldConfig
from osnativeworld.benchmark.android_messages_world import MessagesAndroidWorldAdapter
from osnativeworld.benchmark.android_payment_world import PaymentAndroidWorldAdapter
from osnativeworld.benchmark.android_shopping_world import ShoppingAndroidWorldAdapter
from osnativeworld.benchmark.android_smarthome_world import SmartHomeAndroidWorldAdapter
from osnativeworld.benchmark.android_ticket_world import TicketAndroidWorldAdapter, TicketAndroidWorldConfig
from osnativeworld.benchmark.fixture_contracts import load_suite
from osnativeworld.benchmark.device_health import require_android_health
from osnativeworld.benchmark.phoneworld_world import PHONEWORLD_APP_SPECS, PhoneworldWorldAdapter
from osnativeworld.benchmark.product_baseline import DEFAULT_BASELINE, compose_product_graph
from osnativeworld.benchmark.user_world import (
    load_baseline_user_world,
    load_user_world,
    public_user_world_manifest,
    validate_named_place_projection_targets,
)


ROOT = Path(__file__).resolve().parents[1]
PHONEWORLD_RESET_ORDER = ("mqq", "mdidi", "mweibo", "mgaode")
EXPECTED_APP_COUNT = 13
MGAODE_PACKAGE = "com.phoneuse.mgaode"
SANLITUN_LATITUDE = 39.934
SANLITUN_LONGITUDE = 116.454
WORK_LATITUDE = 40.05
WORK_LONGITUDE = 116.284
MGAODE_EXPECTED_DURATION_TEXTS = ("35分钟", "35 分钟")
MGAODE_EXPECTED_DISTANCE_TEXTS = ("25公里", "25 公里")
MGAODE_EXPECTED_ROUTE_SOURCE_PREFIX = "路线来源：系统定位"
MGAODE_EXPECTED_ROUTE_SOURCE_METHOD = "已匹配离线路线"


def _adapter(app: str, serial: str, logical_time_ms: int, adb_path: str):
    common = dict(
        serial=serial,
        task_id="dynamicworld_product_baseline_v1",
        episode_id="dynamicworld_everyday_phone_v1",
        scenario_time_ms=logical_time_ms,
        readback_timeout_s=25.0,
        adb_path=adb_path,
    )
    fixed = FixedAndroidWorldConfig(**common, consolidated_snapshot=True)
    if app == "fooddelivery":
        return FoodAndroidWorldAdapter(FoodAndroidWorldConfig(**common))
    if app == "healthmanager":
        return HealthAndroidWorldAdapter(
            fixed,
            process_runner=subprocess.run,
            reset_messages_support=False,
        )
    if app == "hotelbooking":
        return HotelAndroidWorldAdapter(
            HotelAndroidWorldConfig(**common, consolidated_snapshot=True)
        )
    if app == "shopping":
        return ShoppingAndroidWorldAdapter(fixed, reset_payment_support=False)
    if app == "smarthome":
        return SmartHomeAndroidWorldAdapter(fixed)
    if app == "ticketbooking":
        ticket = dict(common)
        ticket["scenario_start_time_ms"] = ticket.pop("scenario_time_ms")
        return TicketAndroidWorldAdapter(
            TicketAndroidWorldConfig(**ticket, consolidated_snapshot=True)
        )
    if app == "calendar":
        return CalendarReadbackAndroidWorldAdapter(
            fixed,
            scenario_start_time_ms=logical_time_ms,
        )
    if app == "sms":
        return MessagesAndroidWorldAdapter(
            fixed,
            scenario_start_time_ms=logical_time_ms,
        )
    if app == "payment":
        return PaymentAndroidWorldAdapter(fixed)
    raise ValueError(f"unsupported baseline App: {app}")


def _reset_app_for_episode(invoke, adapter, package: str, initial_state: dict[str, Any]) -> dict[str, Any]:
    # Episode initialization must discard a previous Activity/back stack (for
    # example a DiDi order detail whose row RESET removes). Individual World
    # RESET/INJECT adapters still preserve their live foreground-refresh tests.
    # Do not clear package data or stop the Agent runtime.
    invoke(("shell", "am", "force-stop", package))
    return dict(adapter.reset(initial_state))


def _normalize_ui_text(value: str) -> str:
    return re.sub(r"\s+", " ", value).strip()


def _extract_uiautomator_strings(raw_xml: str) -> list[str]:
    try:
        root = ET.fromstring(raw_xml)
    except ET.ParseError as exc:
        raise RuntimeError("invalid uiautomator XML") from exc
    texts: list[str] = []
    for node in root.iter():
        for key in ("text", "content-desc"):
            value = node.attrib.get(key, "")
            if not isinstance(value, str):
                continue
            normalized = _normalize_ui_text(value)
            if normalized:
                texts.append(normalized)
    return texts


def _set_framework_location(
    invoke,
    *,
    latitude: float,
    longitude: float,
    accuracy_m: float,
    at_epoch_ms: int,
) -> dict[str, Any]:
    enabled_before = invoke(("shell", "cmd", "location", "is-location-enabled")).strip()
    if enabled_before != "true":
        invoke(("shell", "cmd", "location", "set-location-enabled", "true"))
    enabled_after = invoke(("shell", "cmd", "location", "is-location-enabled")).strip()
    if enabled_after != "true":
        raise RuntimeError("Android location remained disabled after enable request")
    # A fresh API 37 AVD defaults the shell package's MOCK_LOCATION app-op to
    # deny even though shell may register a test provider.  Provision this
    # evaluator-only control-plane capability explicitly and read it back
    # before attempting to publish the framework fix.
    invoke(
        (
            "shell",
            "cmd",
            "appops",
            "set",
            "com.android.shell",
            "android:mock_location",
            "allow",
        )
    )
    mock_location_appop = invoke(
        (
            "shell",
            "cmd",
            "appops",
            "get",
            "com.android.shell",
            "android:mock_location",
        )
    ).strip()
    if not re.search(r"\bMOCK_LOCATION:\s+allow\b", mock_location_appop):
        raise RuntimeError(
            "Android shell MOCK_LOCATION app-op remained denied after provisioning"
        )
    invoke(
        (
            "shell",
            "cmd",
            "location",
            "providers",
            "add-test-provider",
            "gps",
            "--requiresSatellite",
            "--supportsAltitude",
            "--supportsSpeed",
            "--supportsBearing",
            "--powerRequirement",
            "3",
        )
    )
    invoke(
        (
            "shell",
            "cmd",
            "location",
            "providers",
            "set-test-provider-enabled",
            "gps",
            "true",
        )
    )
    ack = invoke(
        (
            "shell",
            "cmd",
            "location",
            "providers",
            "set-test-provider-location",
            "gps",
            "--location",
            f"{latitude:.8f},{longitude:.8f}",
            "--accuracy",
            f"{accuracy_m:.3f}",
            "--time",
            str(at_epoch_ms),
        )
    ).strip()
    return {
        "transport": "android_location_shell_gps_test_provider",
        "coordinate_order": "latitude_longitude",
        "location_enabled_before": enabled_before == "true",
        "location_enabled_after": enabled_after == "true",
        "control_identity": "com.android.shell",
        "mock_location_appop": mock_location_appop,
        "requested": {
            "latitude": latitude,
            "longitude": longitude,
            "accuracy_m": accuracy_m,
            "at_epoch_ms": at_epoch_ms,
        },
        "shell_ack": ack,
    }


def _read_uiautomator_dump(invoke) -> dict[str, Any]:
    remote_path = "/data/local/tmp/osnative-provision-mgaode.xml"
    invoke(("shell", "uiautomator", "dump", "--compressed", remote_path))
    raw_xml = invoke(("shell", "cat", remote_path))
    try:
        invoke(("shell", "rm", "-f", remote_path))
    except Exception:
        pass
    texts = _extract_uiautomator_strings(raw_xml)
    return {
        "raw_xml_sha256": hashlib.sha256(raw_xml.encode("utf-8")).hexdigest(),
        "texts": texts,
    }


def _find_first_matching_text(texts: list[str], needles: tuple[str, ...]) -> str | None:
    for text in texts:
        for needle in needles:
            if needle in text:
                return text
    return None


def _mgaode_gui_route_readback(
    invoke,
    *,
    logical_time_ms: int,
    sleep_s: float = 1.0,
    timeout_s: float = 45.0,
    min_attempts: int = 3,
) -> dict[str, Any]:
    framework_location = _set_framework_location(
        invoke,
        latitude=SANLITUN_LATITUDE,
        longitude=SANLITUN_LONGITUDE,
        accuracy_m=25.0,
        at_epoch_ms=logical_time_ms,
    )
    invoke(("shell", "am", "force-stop", MGAODE_PACKAGE))
    route_intent = (
        "geo:"
        f"{WORK_LATITUDE:.2f},{WORK_LONGITUDE:.3f}"
    )
    start_output = invoke(
        (
            "shell",
            "am",
            "start",
            "-W",
            "-a",
            "android.intent.action.VIEW",
            "-d",
            route_intent,
            "-p",
            MGAODE_PACKAGE,
        )
    ).strip()
    deadline = time.monotonic() + max(0.0, timeout_s)
    attempts = 0
    last_texts: list[str] = []
    last_xml_sha256 = ""
    dump_errors: list[str] = []
    while True:
        attempts += 1
        try:
            dump = _read_uiautomator_dump(invoke)
        except RuntimeError as exc:
            # uiautomator serves one client at a time; a concurrent dump makes
            # this one fail. Treat it like an unconverged observation.
            dump_errors.append(str(exc)[-200:])
            dump = {"texts": [], "raw_xml_sha256": ""}
        texts = list(dump["texts"])
        last_texts = texts
        last_xml_sha256 = str(dump["raw_xml_sha256"])
        duration_text = _find_first_matching_text(texts, MGAODE_EXPECTED_DURATION_TEXTS)
        distance_text = _find_first_matching_text(texts, MGAODE_EXPECTED_DISTANCE_TEXTS)
        route_source_text = next(
            (text for text in texts if MGAODE_EXPECTED_ROUTE_SOURCE_PREFIX in text),
            None,
        )
        if (
            duration_text is not None
            and distance_text is not None
            and route_source_text is not None
            and MGAODE_EXPECTED_ROUTE_SOURCE_METHOD in route_source_text
        ):
            # GUI verification is evaluator-only. Do not leave the verified
            # target route on screen where an Agent could treat it as initial
            # scene evidence.
            invoke(("shell", "am", "force-stop", MGAODE_PACKAGE))
            home_output = invoke(
                (
                    "shell",
                    "am",
                    "start",
                    "-W",
                    "-a",
                    "android.intent.action.MAIN",
                    "-c",
                    "android.intent.category.HOME",
                )
            ).strip()
            return {
                "provider_package": MGAODE_PACKAGE,
                "surface": "android.intent.action.VIEW geo route plan",
                "framework_location": framework_location,
                "intent": {
                    "action": "android.intent.action.VIEW",
                    "data": route_intent,
                    "package": MGAODE_PACKAGE,
                    "start_output": start_output,
                },
                "poll": {
                    "attempts": attempts,
                    "timeout_s": timeout_s,
                    "matched": True,
                    "duration_text": duration_text,
                    "distance_text": distance_text,
                    "route_source_text": route_source_text,
                    "raw_xml_sha256": last_xml_sha256,
                },
                "cleanup": {
                    "map_force_stopped": True,
                    "foreground_surface": "android.intent.category.HOME",
                    "start_output": home_output,
                },
            }
        # A loaded host can spend the whole budget on one uiautomator dump;
        # the route renders asynchronously, so always look more than once.
        if time.monotonic() >= deadline and attempts >= min_attempts:
            raise RuntimeError(
                "mgaode GUI route readback did not converge to framework-location seed-route truth: "
                + json.dumps(
                    {
                        "attempts": attempts,
                        "duration_found": duration_text,
                        "distance_found": distance_text,
                        "route_source_found": route_source_text,
                        "raw_xml_sha256": last_xml_sha256,
                        "last_texts_sample": last_texts[:20],
                        "dump_errors": dump_errors[-3:],
                    },
                    ensure_ascii=False,
                    sort_keys=True,
                )
            )
        time.sleep(max(0.0, sleep_s))


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Reset all 13 frozen DynamicWorld World-controlled Apps to one baseline."
    )
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", default=shutil.which("adb") or "adb")
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument(
        "--user-world",
        type=Path,
        help="evaluator-selected canonical user JSON; defaults to the baseline reference",
    )
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()

    if not re.fullmatch(r"[A-Za-z0-9._:-]+", args.serial):
        raise SystemExit("invalid Android serial")

    baseline_path = args.baseline.resolve()
    baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    if baseline.get("protocol") != "osdynamicworld.product_baseline.v1":
        raise SystemExit("unsupported World baseline protocol")

    logical_time_ms = int(baseline["logical_time_ms"])
    app_specs = baseline["apps"]
    reset_order = baseline["reset_order"]
    initialization = baseline.get("initialization", {})
    if set(reset_order) != set(app_specs) or len(reset_order) != 9:
        raise SystemExit("World baseline must contain the frozen nine first-party Apps")
    if initialization.get("target_apps") != reset_order:
        raise SystemExit("initialization.target_apps must equal reset_order")

    def invoke(arguments: tuple[str, ...]) -> str:
        result = subprocess.run(
            [args.adb, "-s", args.serial, *arguments],
            capture_output=True,
            text=True,
            timeout=45.0,
            check=False,
        )
        if result.returncode != 0:
            detail = (result.stderr or result.stdout).strip()[-500:]
            raise RuntimeError(f"Android baseline operation failed: {detail}")
        return result.stdout or ""

    if invoke(("get-state",)).strip() != "device":
        raise SystemExit(f"Android device is unavailable: {args.serial}")
    api_level = invoke(("shell", "getprop", "ro.build.version.sdk")).strip()
    if api_level != "37":
        raise SystemExit(f"{args.serial} is API {api_level}; dynamicworld-13 requires API 37")

    # Reject before changing clocks, providers or business data. Boot-completed
    # and a working Accessibility connection alone do not prove System UI health.
    android_health_before = require_android_health(serial=args.serial, invoke=invoke)

    # Restore the documented locale and currency before resetting business data.
    # Also cover installed product Apps outside the thirteen business adapters.
    world_settings = restore_v1_world_settings(invoke)

    # RESET restores the world's own initial clock. Agent transport does not
    # compare this clock with the computer clock.
    framework_state = synchronize_android_framework_time(
        invoke,
        timezone=str(baseline["timezone"]),
        synchronize_clock=True,
        scenario_time_ms=logical_time_ms,
    )

    if args.user_world is None:
        user_world, user_world_path = load_baseline_user_world(baseline, ROOT)
    else:
        user_world_path = args.user_world.resolve()
        user_world = load_user_world(user_world_path)
        validate_named_place_projection_targets(user_world, ROOT)
    product_graph, fixture_validation = compose_product_graph(
        baseline,
        project_root=ROOT,
        user_world=user_world,
    )
    results: dict[str, Any] = {}
    state_hashes: dict[str, str] = {}
    fixture_input_hashes: dict[str, str] = {}
    installed_apks: dict[str, Any] = {}

    def installed_apk_provenance(package: str) -> dict[str, Any]:
        raw_paths = invoke(("shell", "pm", "path", package)).splitlines()
        paths = [line.removeprefix("package:").strip() for line in raw_paths if line.startswith("package:")]
        if not paths:
            raise RuntimeError(f"installed APK path is unavailable for {package}")
        artifacts = []
        for path in paths:
            digest_line = invoke(("shell", "sha256sum", path)).strip()
            digest = digest_line.split(maxsplit=1)[0] if digest_line else ""
            if not re.fullmatch(r"[0-9a-fA-F]{64}", digest):
                raise RuntimeError(f"installed APK hash is malformed for {package}: {digest_line!r}")
            artifacts.append({"path": path, "sha256": digest.lower()})
        return {"package": package, "artifacts": artifacts}

    for app in reset_order:
        state = product_graph["apps"][app_specs[app]["state_key"]]
        wrapped = {"apps": {app_specs[app]["state_key"]: state}}
        fixture_input_hashes[app] = hashlib.sha256(
            json.dumps(wrapped, sort_keys=True, separators=(",", ":")).encode()
        ).hexdigest()
        adapter = _adapter(app, args.serial, logical_time_ms, args.adb)
        result = _reset_app_for_episode(invoke, adapter, str(adapter.PACKAGE), wrapped)
        results[app] = result
        state_hashes[app] = str(result["state_hash"])
        installed_apks[app] = installed_apk_provenance(str(adapter.PACKAGE))
        print(f"PASS {app}: {result}", flush=True)

    phoneworld_config = FixedAndroidWorldConfig(
        serial=args.serial,
        adb_path=args.adb,
        task_id="dynamicworld_product_baseline_v1",
        episode_id="dynamicworld_everyday_phone_v1",
        scenario_time_ms=logical_time_ms,
        readback_timeout_s=25.0,
        snapshot_cache_ttl_s=0.0,
    )
    for app in PHONEWORLD_RESET_ORDER:
        result = _reset_app_for_episode(
            invoke,
            PhoneworldWorldAdapter(PHONEWORLD_APP_SPECS[app], phoneworld_config),
            PHONEWORLD_APP_SPECS[app].package,
            {"apps": {app: {}}},
        )
        results[app] = result
        state_hashes[app] = str(result["state_hash"])
        installed_apks[app] = installed_apk_provenance(PHONEWORLD_APP_SPECS[app].package)
        print(f"PASS {app}: {result}", flush=True)

    map_parameters = json.dumps(
        {
            "origin_latitude": 39.934,
            "origin_longitude": 116.454,
            "destination_latitude": 40.05,
            "destination_longitude": 116.284,
            "mode": "driving",
        },
        separators=(",", ":"),
    )
    map_function_raw = invoke(
        (
            "shell",
            "cmd app_function execute-app-function"
            " --package com.phoneuse.mgaode"
            " --function osnative.maps.estimate_route.v1"
            f" --parameters {shlex.quote(map_parameters)}",
        )
    )
    map_function = json.loads(map_function_raw)
    if (
        map_function.get("estimated_duration_minutes") != [35]
        or map_function.get("estimated_distance_m") != [25000]
        or map_function.get("method") != ["seed_route_matrix_v1"]
    ):
        raise RuntimeError(
            "mgaode AppFunction did not read the route-11 seed truth: "
            f"{map_function}"
        )
    appfunction_readbacks = {
        "mgaode_route_11": {
            "provider_package": "com.phoneuse.mgaode",
            "function_id": "osnative.maps.estimate_route.v1",
            "system_broker": "AppFunctionManagerService",
            "caller_identity": "com.android.shell",
            "backend": "ADB_SHELL_BRIDGE",
            "result": map_function,
        }
    }
    gui_readbacks = {
        "mgaode_route_11": _mgaode_gui_route_readback(
            invoke,
            logical_time_ms=logical_time_ms,
        )
    }

    if len(results) != EXPECTED_APP_COUNT:
        raise RuntimeError(f"reset covered {len(results)} Apps, expected {EXPECTED_APP_COUNT}")

    android_health_after = require_android_health(serial=args.serial, invoke=invoke)
    world_settings["after_reset"] = verify_v1_world_settings(invoke, tuple(world_settings["packages"]))

    safe_serial = re.sub(r"[^A-Za-z0-9_.-]", "_", args.serial)
    output = args.output or (
        ROOT
        / ".agent"
        / "audits"
        / "dynamicworld-13-current"
        / f"{safe_serial}-provision.json"
    )
    output.parent.mkdir(parents=True, exist_ok=True)
    manifest = {
        "protocol": "osdynamicworld.product_baseline_provision.v2",
        "profile": "dynamicworld-13",
        "baseline_id": baseline["baseline_id"],
        "baseline_sha256": hashlib.sha256(baseline_path.read_bytes()).hexdigest(),
        "serial": args.serial,
        "logical_time_ms": logical_time_ms,
        "timezone": baseline["timezone"],
        "reset_order": [*reset_order, *PHONEWORLD_RESET_ORDER],
        "episode_start_policy": "cold_product_processes_before_reset",
        "navigation_reset_apps": [*reset_order, *PHONEWORLD_RESET_ORDER],
        "app_count": len(results),
        "state_hashes": state_hashes,
        "fixture_input_hashes": fixture_input_hashes,
        "installed_apks": installed_apks,
        "appfunction_readbacks": appfunction_readbacks,
        "gui_readbacks": gui_readbacks,
        "android_health": {"before_reset": android_health_before, "after_reset": android_health_after},
        "fixture_schema_protocol": load_suite()["protocol"],
        "fixture_validation": fixture_validation,
        "user_world": {
            "fixture_path": (
                str(user_world_path.relative_to(ROOT))
                if user_world_path.is_relative_to(ROOT)
                else str(user_world_path)
            ),
            **public_user_world_manifest(user_world),
        },
        "provider_barriers": results,
        "framework_state": framework_state,
        "world_settings": world_settings,
        "control_transport": "python_adb_direct_v1",
        "runner": "complete",
    }
    output.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(f"DynamicWorld 13-App baseline complete: {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
