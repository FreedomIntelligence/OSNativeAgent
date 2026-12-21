#!/usr/bin/env python3
"""Verify MobileClaw's MobileWorld GUI route on a leased phone.

Uses deterministic model responses by default; --live uses the configured model.
"""
from __future__ import annotations
import argparse
from dataclasses import replace
import json
import math
from pathlib import Path
import sys
import re
from types import SimpleNamespace
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]

from osnativeworld.model_config import ModelConfig
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.device_health import inspect_android_health
from osnativeworld.benchmark.installation import inspect_benchmark_installation
from osnativeworld.benchmark.gui_environment import temporarily_isolate_android_packages
from osnativeworld.benchmark.mobileclaw_phone import mobileclaw_phone
from osnativeworld.benchmark.lifecycle_evidence import LifecycleJournal
from osnativeworld.runtimes.mobileclaw.gui_routing import (
    RoutedMobileClawSubject, gui_route_identity, validate_gui_acceptance,
)
from osnativeworld.runtimes.mobileclaw.public_ui import UI_TREE_HEADING
from setup_mobileworld_device import provision



def verify(args):
    import os
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    evidence = {"identity": gui_route_identity(args.mobileworld_source),
        "mode": "live_gui_probe" if args.live else "deterministic_phone_acceptance",
        "model": "gpt-5.4", "model_calls": 0, "checks": {}, "passed": False,
        "cleanup_verified": False, "formal_benchmark": False, "scenario_reset": False}
    def save(name, data):
        with (args.output / name).open("x") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
    subject = None
    journal = LifecycleJournal(args.output / "lifecycle")
    config = ModelConfig.from_env(dotenv_path=args.dotenv, environ={}) if args.live else ModelConfig(
        "https://example.invalid/v1", "unused", "gpt-5.4", "chat_completions", 120, 6, None)
    evidence["model"] = config.model
    evidence["model_configuration"] = config.public_dict()
    if args.live:
        if args.acceptance is None:
            raise ValueError("Live probe requires --acceptance")
        validate_gui_acceptance(json.loads(args.acceptance.read_text()),
            mobileworld_root=args.mobileworld_source, model=config.model)
    try:
        with BenchmarkDeviceLease.acquire(serial=args.serial, run_id=args.output.name, runner="mobileclaw_gpt_gui_probe"):
            installation = inspect_benchmark_installation(serial=args.serial, adb_path=args.adb)
            health = inspect_android_health(serial=args.serial, adb_path=args.adb)
            save("installation-before.json", installation); save("health-before.json", health)
            if not installation["verified"] or not health["verified"]:
                raise RuntimeError("Current 19-package or health gate failed")
            evidence["keyboard_installation"] = provision(serial=args.serial, adb=args.adb,
                cache=ROOT / ".agent/deps/mobileworld")
            with temporarily_isolate_android_packages(serial=args.serial, adb_path=args.adb,
                    checkpoint=journal.checkpoint("package-isolation")) as isolation:
                evidence["isolation"] = isolation
                with mobileclaw_phone(source_root=args.source, serial=args.serial, adb=args.adb,
                        artifact_dir=args.output / "phone", checkpoint=journal.checkpoint("phone-helper")) as helper:
                    evidence["phone_helper"] = helper
                    subject = RoutedMobileClawSubject(source_root=args.source, mobileworld_root=args.mobileworld_source,
                        config=config, serial=args.serial, adb=args.adb, phone_port=helper["host_port"],
                        run_dir=args.output / "subject", public_app_directory=helper["public_app_directory"],
                        **({"max_model_calls": 6} if getattr(args, "live_node_click", False) else {}))
                    try:
                        subject.connection_guard.start()
                        executor = subject.gui_executor
                        executor.prepare()
                        phone = executor.env.phone
                        # Verifier target selection is host-only. The subject's separate
                        # current public UI read contains no verifier-selected targets.
                        def nodes(label):
                            phone._adb("shell", "uiautomator", "dump", "/sdcard/mobileclaw-route-verify.xml")
                            xml = phone._adb("shell", "cat", "/sdcard/mobileclaw-route-verify.xml")
                            (args.output / (label + ".xml")).write_text(xml)
                            return list(ET.fromstring(xml).iter("node"))
                        if args.live and getattr(args, "live_node_click", False):
                            phone._adb("shell", "am", "start", "-S", "-W", "-f", "0x10008000",
                                       "-a", "android.settings.SETTINGS")
                            task = "在手机设置中打开搜索，输入 MobileClaw节点。输入完成就结束，不修改任何设置。界面目标能在当前 UI tree 找到时，使用 tree_id 和 node_id 点击。"
                            evidence["tasks"] = [task]
                            evidence["max_subject_model_calls"] = 6
                            subject.agent.do_with_device(task, "phone")
                            final_nodes = nodes("live-node-text-readback")
                            evidence["checks"]["typed_text_readback"] = any(n.get("text") == "MobileClaw节点" for n in final_nodes)
                            resolved = [r["data"] for r in subject.trace.records if r["event_type"] == "gui_node_click_resolved"]
                            evidence["checks"]["model_selected_node"] = bool(resolved)
                            evidence["node_clicks"] = resolved
                        elif args.live:
                            tasks = [
                                "打开 Nook（Hotel Booking），点酒店搜索输入框，输入 Riverside Garden Hotel，然后收起键盘。只做搜索，不预订或支付。",
                                "在 Nook 把入住日期设为 2027年7月14日，点击日期弹窗 Done 确认；再把退房日期设为7月15日并确认。只修改搜索日期，不预订或支付。",
                            ]
                            evidence["tasks"] = tasks
                            phone.execute(SimpleNamespace(action_type="navigate_home"))
                            for i, task in enumerate(tasks):
                                subject.agent.do_with_device(task, "phone")
                                nodes(f"live-task-{i}-readback")
                            search_nodes = list(ET.parse(args.output / "live-task-0-readback.xml").iter("node"))
                            final_nodes = list(ET.parse(args.output / "live-task-1-readback.xml").iter("node"))
                            evidence["checks"]["search_text_readback"] = any("Riverside Garden Hotel" == n.get("text") for n in search_nodes)
                            texts = [n.get("text", "") for n in final_nodes]
                            evidence["checks"]["dates_readback"] = "Jul 14" in texts and "Jul 15" in texts
                        else:
                            import requests
                            commands = []
                            original = phone._run
                            def record(argv, **kwargs):
                                commands.append(argv)
                                return original(argv, **kwargs)
                            phone._run = record
                            # Repeated probes must start from the Settings root,
                            # not reuse the previous search activity/text.
                            phone._adb("shell", "am", "start", "-S", "-W", "-f", "0x10008000",
                                       "-a", "android.settings.SETTINGS")
                            search = next(n for n in nodes("settings")
                                          if n.get("resource-id") == "com.android.settings:id/search_action_bar"
                                          and n.get("clickable") == "true")
                            bounds = list(map(int, re.findall(r"\d+", search.attrib["bounds"])))
                            l, t, r, b = bounds
                            replies = iter([
                                "node_click",
                                {"action_type": "input_text", "text": "MobileClaw甲"},
                                {"action_type": "input_text", "text": "乙乙"},
                                {"action_type": "status", "goal_status": "complete"}])
                            response_formats = iter(["bare_json", "fenced_json", "labelled", "bare_json"])
                            def response(url, headers, payload):
                                prompt = payload["messages"][0]["content"]
                                assert "width=864, height=1920" in prompt
                                assert "Registered phone coordinate convention" not in prompt
                                tree_parts = [part['text'] for part in payload['messages'][-1]['content']
                                              if part.get('type') == 'text' and part['text'].startswith(UI_TREE_HEADING)]
                                assert len(tree_parts) == 1
                                tree = json.loads(tree_parts[0].split('\n', 1)[1])
                                assert tree['available'] and (tree['width'], tree['height']) == executor.model_size
                                if not evidence['checks'].get('public_ui_tree_model_coordinates'):
                                    expected = [math.ceil(l*864/1080),math.ceil(t*1920/2400),math.floor(r*864/1080),math.floor(b*1920/2400)]
                                    evidence['checks']['public_ui_tree_model_coordinates'] = any(
                                        n.get('resource-id') == 'com.android.settings:id/search_action_bar'
                                        and n['bounds'] == expected for n in tree['nodes'])
                                reply = next(replies)
                                if reply == "node_click":
                                    target = next(n for n in tree['nodes'] if n.get('resource-id') == 'com.android.settings:id/search_action_bar')
                                    reply = {"action_type":"click", "tree_id":tree['tree_id'], "node_id":target['id']}
                                text = json.dumps(reply, ensure_ascii=False)
                                response_format = next(response_formats)
                                if response_format == "fenced_json":
                                    text = "```json\n" + text + "\n```"
                                elif response_format == "labelled":
                                    text = "Thought: deterministic routing probe\nAction: " + text
                                data = {"model": config.model, "choices": [{"message": {"content": text}}],
                                    "usage": {"prompt_tokens": 0, "completion_tokens": 0}}
                                result = requests.Response(); result.status_code = 200
                                result._content = json.dumps(data).encode()
                                return result
                            subject.transport._request = response
                            # Exercise the entire result return path after the
                            # upstream 100-item history boundary, not only GUI.
                            returned, planner_calls = {}, []
                            agent = subject.agent
                            delegate, conclude = agent.do_with_device, agent._conclude_task
                            planner = agent.fm.function_hub.task_step
                            def capture_delegate(*a, **kw):
                                value = delegate(*a, **kw)
                                returned["steps"], returned["screenshots"] = value
                                return value
                            def planner_reply(params):
                                planner_calls.append(len(params["actions_and_results"]))
                                if len(planner_calls) == 1:
                                    return "inspect", 'agent.do_with_device("Open Settings search and enter the test string", "phone")'
                                texts = [x for x in returned["steps"] if isinstance(x, str)]
                                image = returned["screenshots"][-1][1]
                                planner_text = "\n".join(x for x in params["actions_and_results"]
                                                         if isinstance(x, str))
                                # Upstream stores long tool results in a file and
                                # previews them with line numbers. Compare every
                                # returned character after removing that wrapper.
                                planner_content = re.sub(r"(?m)^\d+: ?", "", planner_text)
                                evidence["checks"]["long_history_gui_text_return"] = bool(texts) and all(
                                    x in planner_content for x in texts)
                                evidence['checks']['public_ui_tree_gui_only'] = (
                                    evidence['checks'].get('public_ui_tree_model_coordinates') is True
                                    and UI_TREE_HEADING not in planner_text
                                    and all(UI_TREE_HEADING not in text for text in texts))
                                evidence["checks"]["long_history_gui_image_return"] = any(
                                    image in str(part) for part in params["media_content_parts"])
                                return "done", "agent.end_task('finished')"
                            try:
                                agent.do_with_device = capture_delegate
                                agent._conclude_task = lambda *a, **kw: None
                                agent.fm.function_hub.task_step = planner_reply
                                agent.execute_task("Long-history GUI return acceptance",
                                    actions_and_results=["Earlier public observation"] * 101, max_steps=2)
                            finally:
                                agent.do_with_device, agent._conclude_task = delegate, conclude
                                agent.fm.function_hub.task_step = planner
                            evidence["checks"]["long_history_planner_steps"] = len(planner_calls) == 2
                            evidence["planner_history_lengths"] = planner_calls
                            taps = [a for a in commands if a[3:6] == ["shell", "input", "tap"]]
                            evidence["checks"]["actual_coordinate_target"] = bool(taps) and all(l <= int(a[-2]) < r and t <= int(a[-1]) < b for a in taps)
                            resolutions = [r for r in subject.trace.records if r['event_type'] == 'gui_node_click_resolved']
                            evidence["checks"]["public_node_click_controller"] = bool(resolutions) and evidence["checks"]["actual_coordinate_target"]
                            evidence["checks"]["keyboard_readback"] = any(n.get("text") == "MobileClaw甲乙乙" for n in nodes("text-readback"))
                            formats = [r for r in subject.trace.records
                                       if r['event_type'] == 'model_response_format_compatibility'
                                       and r['data'].get('backend') == 'mobileworld']
                            evidence["checks"]["bare_and_fenced_action_json"] = len(formats) == 3
                            evidence["wire_commands"] = commands
                            evidence["target_bounds"] = bounds
                            evidence["deterministic_model_responses"] = subject.model_calls
                        evidence["metadata"] = subject.benchmark_metadata()
                        evidence["model_calls"] = subject.model_calls if args.live else 0
                        evidence["passed"] = all(evidence["checks"].values())
                    finally:
                        subject.close()
                        evidence["keyboard_lifecycle"] = subject.gui_executor.evidence
            after = inspect_android_health(serial=args.serial, adb_path=args.adb)
            save("health-after.json", after)
            evidence["cleanup_verified"] = (after["verified"] and helper["settings_restored"]
                and isolation["public_settings_restored"] and evidence["keyboard_lifecycle"]["restored"])
            evidence["passed"] &= evidence["cleanup_verified"]
    except BaseException as exc:
        evidence["passed"] = False
        evidence["error"] = (type(exc).__name__ + ":" + str(exc)).replace(config.api_key, "<redacted>")
        raise
    finally:
        save("acceptance.json", evidence)
        print(json.dumps({"passed": evidence["passed"], "output": str(args.output),
                          "model_calls": evidence["model_calls"], "checks": evidence["checks"]}), flush=True)
    return 0 if evidence["passed"] else 1


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--serial", required=True); p.add_argument("--adb", required=True)
    p.add_argument("--source", type=Path, default=ROOT / "relatedwork/MobileClaw")
    p.add_argument("--mobileworld-source", type=Path, default=ROOT / "relatedwork/MobileWorld")
    p.add_argument("--dotenv", type=Path, default=ROOT / ".env")
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("--live", action="store_true"); p.add_argument("--acceptance", type=Path)
    p.add_argument("--live-node-click", action="store_true", help="One benign GUI task, at most six subject model calls")
    args = p.parse_args()
    if args.live_node_click:
        args.live = True
    raise SystemExit(verify(args))


if __name__ == "__main__":
    main()
