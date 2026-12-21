#!/usr/bin/env python3
"""No-model device acceptance for the pinned MobileClaw controller/helper."""
from __future__ import annotations
import argparse
from dataclasses import replace
import hashlib
from datetime import datetime
import json
from pathlib import Path
import sys
import re
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]

from osnativeworld.model_config import ModelConfig
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.gui_environment import temporarily_isolate_android_packages
from osnativeworld.benchmark.mobileclaw_phone import mobileclaw_phone
from osnativeworld.benchmark.lifecycle_evidence import LifecycleJournal
from osnativeworld.benchmark.device_health import inspect_android_health
from osnativeworld.benchmark.installation import inspect_benchmark_installation
from osnativeworld.runtimes.mobileclaw.model_settings import WISEWK_GUI_MODEL, WISEWK_BASE_URL
from osnativeworld.runtimes.mobileclaw.native import NativeMobileClawSubject
from osnativeworld.runtimes.mobileclaw.coordinates import (
    COORDINATE_MODE, PHONE_ACCEPTANCE_PROTOCOL, coordinate_contract, prepare_coordinate_request,
)


def verify(*, serial, adb, source, output, model="gpt-5.4", gui_provider="shared"):
    output.mkdir(parents=True, exist_ok=False)
    evidence = {"protocol": PHONE_ACCEPTANCE_PROTOCOL, "model_calls": 0,
                "screenshot_backend": "upstream_ADB", "wire_commands": [], "checks": {}}
    subject = None
    journal = LifecycleJournal(output / "lifecycle")
    try:
        with BenchmarkDeviceLease.acquire(serial=serial, run_id=output.name, runner="mobileclaw_native_acceptance"):
            evidence["installation"] = inspect_benchmark_installation(serial=serial, adb_path=adb)
            evidence["android_health_before"] = inspect_android_health(serial=serial, adb_path=adb)
            if not evidence["installation"]["verified"] or not evidence["android_health_before"]["verified"]:
                raise RuntimeError("Current 19-APK or Android health admission failed")
            with temporarily_isolate_android_packages(serial=serial, adb_path=adb,
                    checkpoint=journal.checkpoint("package-isolation")) as isolation:
                evidence["isolation"] = isolation
                with mobileclaw_phone(source_root=source, serial=serial, adb=adb, artifact_dir=output,
                        checkpoint=journal.checkpoint("phone-helper")) as phone:
                    evidence["phone"] = phone
                    config = ModelConfig(base_url="http://127.0.0.1:1/v1", api_key="unused", model=model)
                    gui_config = (replace(config, base_url=WISEWK_BASE_URL, model=WISEWK_GUI_MODEL)
                                  if gui_provider == "wisewk" else config)
                    clarify = gui_provider != "wisewk"
                    subject = NativeMobileClawSubject(
                        source_root=source, config=config, gui_config=gui_config,
                        serial=serial, adb=adb, phone_port=phone["host_port"], run_dir=output / "subject",
                        public_app_directory=phone["public_app_directory"],
                    )
                    try:
                        def no_model(*args, **kwargs):
                            raise AssertionError("Model calls forbidden during device acceptance")
                        subject.agent.fm.function_hub._call_api = no_model
                        subject.connection_guard.start()
                        controller = subject.agent.device_manager.get_device("phone")
                        send = controller.websocket_client.send_message
                        def wire(command):
                            evidence["wire_commands"].append(command)
                            return send(command)
                        controller.websocket_client.send_message = wire
                        api = controller._create_device_api_for_execution([], [], [], [])
                        evidence["checks"]["home"] = api.home()
                        screenshot = controller.take_screenshot()
                        screenshot.save(output / "native-home.png")
                        model_image, sx, sy = controller._prepare_screenshot_for_model(screenshot)
                        controller._last_model_input_scale_x, controller._last_model_input_scale_y = sx, sy
                        evidence["checks"]["screen_size"] = screenshot.size
                        evidence["checks"]["model_image_size"] = model_image.size
                        assert subject.agent.config.gui_coordinate_scale_mode == COORDINATE_MODE
                        mode = controller._get_coordinate_mode()
                        assert mode == "scale_1000.0"

                        def model_point(x, y):
                            # Follow the prompt's declared units independently
                            # of the controller branch being tested.
                            return x / screenshot.width * 1000, y / screenshot.height * 1000

                        center = model_point(screenshot.width / 2, screenshot.height / 2)
                        restored = controller._scale_coordinates_if_needed(*center)
                        assert restored == (screenshot.width // 2, screenshot.height // 2)
                        evidence["checks"]["coordinates"] = {
                            "contract": coordinate_contract(clarify=clarify),
                            "model": gui_config.model, "resolved": mode,
                            "model_center": center, "device_center": restored,
                            "prompt_and_native_loop_verified": False,
                            "device_target_verified": False,
                            "probes": [],
                        }
                        launched = []
                        for app_id in ("hotelbooking", "ticketbooking"):
                            entry = next(row for row in phone["public_app_directory"] if row["app_id"] == app_id)
                            assert api.start_app(entry["launcher_label"]) is True
                            time.sleep(1)
                            activity = subprocess.run([adb, "-s", serial, "shell", "dumpsys", "activity", "activities"],
                                                      capture_output=True, text=True, check=True, timeout=20).stdout
                            resumed = [line for line in activity.splitlines() if "mResumedActivity:" in line or "topResumedActivity=" in line]
                            assert any(entry["package"] + "/" in line for line in resumed), resumed
                            launched.append(dict(entry))
                        evidence["checks"]["actual_launcher_names_open_expected_apps"] = launched
                        evidence["checks"]["start_app"] = api.start_app("Settings")
                        time.sleep(1)

                        def nodes(label):
                            # uiautomator can exit 0 without producing a file
                            # when the public UI is momentarily not idle. Only
                            # retry this observation; do not replay a GUI action
                            # or read a stale XML from a previous probe.
                            for attempt in range(3):
                                try:
                                    subprocess.run([adb, "-s", serial, "shell", "rm", "-f", "/sdcard/mobileclaw-acceptance.xml"], capture_output=True, check=True, timeout=20)
                                    subprocess.run([adb, "-s", serial, "shell", "uiautomator", "dump", "/sdcard/mobileclaw-acceptance.xml"], capture_output=True, check=True, timeout=20)
                                    xml = subprocess.run([adb, "-s", serial, "shell", "cat", "/sdcard/mobileclaw-acceptance.xml"], capture_output=True, text=True, check=True, timeout=20).stdout
                                    parsed = list(ET.fromstring(xml).iter("node"))
                                    (output / f"{label}.xml").write_text(xml)
                                    return parsed
                                except (subprocess.SubprocessError, ET.ParseError):
                                    if attempt == 2:
                                        raise
                                    time.sleep(0.5)

                        def click(node):
                            left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
                            point = model_point((left + right) / 2, (top + bottom) / 2)
                            calls = []
                            def reply(messages, **kwargs):
                                assert kwargs["api_name"] == "device_use_step"
                                messages = prepare_coordinate_request(messages, subject.agent.config, clarify=clarify)
                                calls.append(hashlib.sha256(messages[0]["content"][0]["text"].encode()).hexdigest())
                                return f"Thought: deterministic coordinate probe\n```python\ndevice.click({point[0]!r}, {point[1]!r})\n```"
                            hub = subject.agent.fm.function_hub
                            original = hub._call_api
                            before = len(evidence["wire_commands"])
                            try:
                                hub._call_api = reply
                                controller.execute_task("Click the Settings search control for device acceptance", max_steps=1)
                            finally:
                                hub._call_api = original
                            assert len(calls) == 1, calls
                            clicks = [command for command in evidence["wire_commands"][before:] if command.startswith("click,")]
                            assert len(clicks) == 1, clicks
                            _, x, y, _ = clicks[0].split(",")
                            assert left <= int(x) < right and top <= int(y) < bottom, clicks
                            evidence["checks"]["coordinates"]["probes"].append({
                                "prompt_sha256": calls[0], "model_point": point,
                                "target_bounds": [left, top, right, bottom], "wire_command": clicks[0],
                            })

                        search = next(n for n in nodes("settings") if "search" in (n.get("text", "") + n.get("content-desc", "") + n.get("resource-id", "")).lower())
                        click(search)
                        time.sleep(1)
                        editor = next(n for n in nodes("search") if n.get("class") == "android.widget.EditText")
                        click(editor)
                        assert api.type("MobileClaw甲") is True
                        time.sleep(0.5)
                        assert any(n.get("text") == "MobileClaw甲" for n in nodes("first-input"))
                        assert api.type("乙乙") is True
                        time.sleep(0.5)
                        values = [n.get("text") for n in nodes("replacement-input") if n.get("class") == "android.widget.EditText"]
                        assert "乙乙" in values and "MobileClaw甲" not in values, values
                        evidence["checks"]["type_replaces_focused_field"] = True
                        evidence["checks"]["coordinates"].update(
                            prompt_and_native_loop_verified=True, device_target_verified=True)
                        evidence["checks"]["enter_returns_false_upstream"] = api.enter() is False
                        api.back()
                        api.back()
                        api.swipe(model_point(screenshot.width * .5, screenshot.height * .8),
                                  model_point(screenshot.width * .5, screenshot.height * .3))
                        controller.take_screenshot().save(output / "after-swipe.png")
                        api.home()
                        assert not subprocess.run([adb, "-s", serial, "shell", "pidof", "org.osnative.agent"], capture_output=True, text=True, timeout=10).stdout.strip()
                        evidence["checks"]["osnative_absent_throughout"] = True
                        assert subject._environment_error is None
                        evidence["checks"]["connection_guard_healthy_during_official_actions"] = True
                        evidence["source"] = subject.source.public_dict()
                        evidence["passed"] = True
                    finally:
                        subject.close()
            evidence["android_health_after"] = inspect_android_health(serial=serial, adb_path=adb)
            if not evidence["android_health_after"]["verified"]:
                raise RuntimeError("Android health after acceptance failed")
    except BaseException as exc:
        evidence["passed"] = False
        evidence["error"] = f"{type(exc).__name__}:{exc}"
        raise
    finally:
        (output / "acceptance.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2))
        print(json.dumps({"passed": evidence.get("passed"), "artifact": str(output)}, ensure_ascii=False), flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--serial", required=True)
    p.add_argument("--adb", required=True)
    p.add_argument("--source", type=Path, default=Path("relatedwork/MobileClaw"))
    p.add_argument("--model", default="gpt-5.4", help="Model identity for the registered 0–1000 GUI contract; no model call")
    p.add_argument("--gui-provider", choices=("shared", "wisewk"), default="shared")
    p.add_argument("--output", type=Path, default=Path(".agent/audits") / ("mobileclaw-native-acceptance-" + datetime.now().strftime("%Y%m%dT%H%M%S")))
    args = p.parse_args()
    verify(serial=args.serial, adb=args.adb, source=args.source.resolve(), output=args.output.resolve(), model=args.model,
           gui_provider=args.gui_provider)


if __name__ == "__main__":
    main()
