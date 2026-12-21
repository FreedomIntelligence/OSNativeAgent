#!/usr/bin/env python3
"""Run independent App reliability suites on idle Android devices, without model calls.

The default only invokes installed test runners. Building and installation are
explicit. Suite discovery, build options and success evidence live in a registry;
normal evaluation does not import or invoke this tool.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import time
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_REGISTRY = Path(__file__).with_name("app_reliability_suites.json")


def load_registry(path: Path) -> list[dict[str, Any]]:
    data = json.loads(path.read_text(encoding="utf-8"))
    if data.get("schema_version") != 1 or not isinstance(data.get("suites"), list):
        raise ValueError("Expected App reliability registry schema_version=1 and suites array")
    seen: set[str] = set()
    for suite in data["suites"]:
        identifier = suite.get("id", "")
        if not re.fullmatch(r"[a-z0-9_-]+", identifier) or identifier in seen:
            raise ValueError(f"Invalid or duplicate suite ID: {identifier!r}")
        seen.add(identifier)
        if not re.fullmatch(r"[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+", suite.get("component", "")):
            raise ValueError(f"Invalid instrumentation component for {identifier}")
        for key in ("project", "app_apk", "test_apk"):
            candidate = Path(suite[key])
            if candidate.is_absolute() or not (ROOT / candidate).resolve().is_relative_to(ROOT):
                raise ValueError(f"{identifier}.{key} must stay inside the checkout")
        success = suite.get("success", {})
        if success.get("kind") not in {"bundle", "json", "junit"}:
            raise ValueError(f"Missing supported success contract for {identifier}")
    return data["suites"]


def parse_instrumentation(output: str, returncode: int, success: dict[str, Any]) -> dict[str, Any]:
    """A shell exit of zero alone never proves an Android test passed."""
    codes = [int(value) for value in re.findall(r"^INSTRUMENTATION_CODE:\s*(-?\d+)\s*$", output, re.M)]
    fields = dict(re.findall(r"^INSTRUMENTATION_RESULT:\s*([^=\n]+)=(.*)$", output, re.M))
    report: dict[str, Any] = {"passed": False, "process_returncode": returncode,
                              "instrumentation_code": codes[-1] if codes else None}
    if returncode != 0:
        report["error"] = "ADB/instrumentation process failed"
        return report
    failures = r"^(?:INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|FAILURES!!!)|^INSTRUMENTATION_STATUS_CODE:\s*-(?:1|2)\s*$"
    if re.search(failures, output, re.M) or any(key in fields for key in ("error", "Error", "shortMsg", "longMsg", "cleanup_error")):
        report["error"] = "Instrumentation reported a test, process or cleanup failure"
        return report
    if not codes or codes[-1] != -1:
        report["error"] = "Missing successful Android instrumentation completion (-1)"
        return report
    kind = success["kind"]
    if kind == "bundle":
        if fields.get(success["key"]) != success["value"]:
            report["error"] = "Required test success marker is absent"
            return report
    elif kind == "json":
        try:
            evidence = json.loads(fields.get(success["key"], ""))
            selected = evidence
            for key in success.get("path", ["ok"]):
                selected = selected[key]
            if type(selected) is not bool or selected is not True:
                raise ValueError("Expected an actual true Boolean")
            for key in success.get("nonempty_array_fields", []):
                if not isinstance(evidence.get(key), list) or not evidence[key]:
                    raise ValueError(f"Missing nonempty check evidence: {key}")
            report["evidence"] = evidence
        except (KeyError, TypeError, ValueError) as error:
            report["error"] = f"Invalid JSON success evidence: {error}"
            return report
    else:
        match = re.search(r"^OK\s*\((\d+)\s+tests?\)\s*$", output, re.M)
        if not match or int(match.group(1)) < success.get("minimum_tests", 1):
            report["error"] = "JUnit did not report a nonempty successful test run"
            return report
        report["test_count"] = int(match.group(1))
    for key in success.get("positive_integer_fields", []):
        value = fields.get(key, "")
        if not re.fullmatch(r"[0-9]+", value) or int(value) < 1:
            report["error"] = f"Missing positive executed-check count: {key}"
            return report
        report[key] = int(value)
    report["passed"] = True
    return report


def run_command(command: list[str], *, timeout: float, cwd: Path | None = None) -> tuple[int, str]:
    try:
        completed = subprocess.run(command, cwd=cwd, capture_output=True, text=True,
                                   encoding="utf-8", errors="replace", timeout=timeout, check=False)
        return completed.returncode, completed.stdout + completed.stderr
    except subprocess.TimeoutExpired as error:
        def decode(value: str | bytes | None) -> str:
            return value.decode("utf-8", errors="replace") if isinstance(value, bytes) else value or ""
        return 124, decode(error.stdout) + decode(error.stderr) + "\nHost timeout waiting for instrumentation; completion is unverified.\n"


def adb_command(adb: str, serial: str, *parts: str, timeout: float = 90) -> tuple[int, str]:
    return run_command([adb, "-s", serial, *parts], timeout=timeout)


def artifact_path(suite: dict[str, Any], key: str) -> Path:
    configured = ROOT / suite[key]
    metadata = configured.parent / "output-metadata.json"
    if metadata.is_file():
        data = json.loads(metadata.read_text(encoding="utf-8"))
        expected_package = suite["app_package"] if key == "app_apk" else suite["component"].split("/", 1)[0]
        if data.get("applicationId") != expected_package:
            raise ValueError(f"{suite['id']} APK metadata identifies a different package")
        elements = data.get("elements", [])
        if len(elements) != 1:
            raise ValueError(f"{suite['id']} has split/multiple APKs; this runner requires one APK")
        filename = elements[0]["outputFile"]
        if Path(filename).name != filename or not filename.endswith(".apk"):
            raise ValueError("Invalid APK output filename in build metadata")
        path = configured.parent / filename
    elif configured.is_file():
        path = configured
    else:
        matches = list(configured.parent.glob("*.apk"))
        if len(matches) != 1:
            raise RuntimeError(f"Missing or ambiguous {configured}; run with --build --install")
        path = matches[0]
    if not path.is_file():
        raise RuntimeError(f"Missing {path}; run with --build --install")
    return path


def assert_device_idle(serial: str, adb: str) -> None:
    # Reuse the deployed runtime's idle protocol instead of inventing a second
    # session/pending-work rule. It pauses only already-idle input, never a task.
    sys.path.insert(0, str(ROOT / "src"))
    sys.path.insert(0, str(ROOT / "scripts"))
    from ondevice_runtime_sync import assert_idle
    from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
    assert_idle(OnDeviceRuntime(serial, adb))


def agent_runtime_listening(serial: str, adb: str) -> bool:
    sys.path.insert(0, str(ROOT / "src"))
    sys.path.insert(0, str(ROOT / "scripts"))
    from ondevice_runtime_sync import runtime_listening
    from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
    return runtime_listening(OnDeviceRuntime(serial, adb))


def recover_agent(serial: str, adb: str, *, runtime_was_listening: bool,
                  attempts: int = 20, settle=time.sleep) -> dict[str, Any]:
    """Recover Android bindings after Agent installation/instrumentation.

    Opening AgentActivity restarts its existing Android client service. It does
    not start Node, enable activation, create sessions, or submit model queries.
    """
    sys.path.insert(0, str(ROOT / "src"))
    sys.path.insert(0, str(ROOT / "scripts"))
    from ondevice_runtime_sync import runtime_listening
    from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime, refresh_agent_accessibility

    report: dict[str, Any] = {"attempted": True, "passed": False, "ready": False,
                              "runtime_was_listening": runtime_was_listening, "runtime_checked": False,
                              "model_calls": 0}
    try:
        device = OnDeviceRuntime(serial, adb)
        launched = device.command("shell", "am", "start", "-W", "-n", "org.osnative.agent/.ui.AgentActivity")
        if not re.search(r"^Status:\s*ok\s*$", launched, re.M):
            raise RuntimeError("Agent Activity launch did not report Status: ok")
        report["accessibility_rebound"] = refresh_agent_accessibility(device, settle=settle)
        listening = runtime_listening(device)
        if not listening:
            if runtime_was_listening:
                raise RuntimeError("The original runtime stopped responding; Node was not restarted")
            # Standalone Android App validation does not require provisioning or
            # starting a Node runtime. Its channels are explicitly unverified.
            report.update(passed=True, ready=None)
            return report
        with OnDeviceRuntime(serial, adb) as connection:
            report["runtime_checked"] = True
            for attempt in range(attempts):
                response = connection.client.status()
                if response.status_code != 200:
                    raise RuntimeError("Cannot verify restored Agent channels from runtime status")
                body = response.body
                report["channels"] = {key: body.get(key) for key in
                    ("android_connected", "accessibility_connected", "agent_enabled")}
                if body.get("agent_enabled") is not False:
                    raise RuntimeError("Agent activation is not paused after validation")
                if body.get("android_connected") is True and body.get("accessibility_connected") is True:
                    report.update(passed=True, ready=True)
                    return report
                if attempt + 1 < attempts:
                    settle(0.5)
            raise RuntimeError("Agent Android/accessibility channels did not reconnect after validation")
    except Exception as error:
        report["error"] = f"{type(error).__name__}: {error}"
        return report


def verify_device(serial: str, suites: list[dict[str, Any]], args: argparse.Namespace,
                  output: Path) -> dict[str, Any]:
    sys.path.insert(0, str(ROOT / "src"))
    from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease

    device_output = output / re.sub(r"[^A-Za-z0-9_.-]", "_", serial)
    device_output.mkdir(parents=True, exist_ok=False)
    result: dict[str, Any] = {"serial": serial, "passed": False, "suites": [], "model_calls": 0, "source_installed_by_this_run": False, "idle_checked": False, "agent_channels_ready": None}
    agent_selected = any(suite["app_package"] == "org.osnative.agent" for suite in suites)
    agent_touched = False
    try:
        with BenchmarkDeviceLease.acquire(serial=serial, run_id=output.name, runner="app-reliability"):
            code, state = adb_command(args.adb, serial, "get-state")
            if code or not re.search(r"^device$", state, re.M):
                raise RuntimeError("Selected device is not ready: " + state[:500])
            assert_device_idle(serial, args.adb)
            result["idle_checked"] = True
            runtime_before = agent_runtime_listening(serial, args.adb) if agent_selected else False
            try:
                if args.install:
                    for suite in suites:
                        for key in ("app_apk", "test_apk"):
                            path = artifact_path(suite, key)
                            if suite["app_package"] == "org.osnative.agent":
                                agent_touched = True
                            code, log = adb_command(args.adb, serial, "install", "-r", "-t", str(path), timeout=args.timeout)
                            (device_output / f"{suite['id']}-{key}-install.log").write_text(log, encoding="utf-8")
                            if code or "Success" not in log.splitlines():
                                raise RuntimeError(f"{suite['id']} {key} installation failed")
                    result["source_installed_by_this_run"] = True
                code, installed = adb_command(args.adb, serial, "shell", "pm", "list", "instrumentation")
                if code:
                    raise RuntimeError("Cannot inspect installed instrumentation: " + installed[:500])
                components = dict(re.findall(r"^instrumentation:([^\s]+)\s+\(target=([^)]+)\)", installed, re.M))
                for suite in suites:
                    started = time.monotonic()
                    check: dict[str, Any] = {"id": suite["id"], "component": suite["component"], "passed": False,
                                             "resets_app": bool(suite.get("resets_app", False)), "executed": False}
                    if suite["component"] not in components:
                        check["error"] = "Test runner is not installed; use --build --install explicitly"
                    elif components[suite["component"]] != suite["app_package"]:
                        check["error"] = "Installed test runner targets a different App package"
                    else:
                        command = ["am", "instrument", "-r", "-w"]
                        for key, value in suite.get("arguments", {}).items():
                            command.extend(["-e", key, str(value)])
                        command.append(suite["component"])
                        # One quoted device-shell command preserves exact registry arguments.
                        check["executed"] = True
                        if suite["app_package"] == "org.osnative.agent":
                            agent_touched = True
                        code, log = adb_command(args.adb, serial, "shell", shlex.join(command), timeout=args.timeout)
                        if code == 124:
                            result["requires_manual_recovery"] = True
                        log_path = device_output / f"{suite['id']}.log"
                        log_path.write_text(log, encoding="utf-8")
                        check.update(parse_instrumentation(log, code, suite["success"]))
                        check["log"] = str(log_path.relative_to(output))
                    check["duration_seconds"] = round(time.monotonic() - started, 3)
                    result["suites"].append(check)
                    if result.get("requires_manual_recovery") or (not check["passed"] and args.fail_fast):
                        break
                result["passed"] = len(result["suites"]) == len(suites) and all(row["passed"] for row in result["suites"])
            finally:
                if agent_touched:
                    if result.get("requires_manual_recovery"):
                        recovery = {"attempted": False, "passed": False, "ready": False,
                                    "error": "Instrumentation completion is unverified; inspect the device before recovery"}
                    else:
                        try:
                            recovery = recover_agent(serial, args.adb, runtime_was_listening=runtime_before)
                        except Exception as error:
                            recovery = {"attempted": True, "passed": False, "ready": False,
                                        "error": f"{type(error).__name__}: {error}"}
                    result["agent_recovery"] = recovery
                    result["agent_channels_ready"] = recovery["ready"]
                    if not recovery["passed"]:
                        result["passed"] = False
                        result["requires_manual_recovery"] = True
                        result["error"] = "Agent recovery failed after validation"

    except Exception as error:
        result["passed"] = False
        result["error"] = f"{type(error).__name__}: {error}"
    (device_output / "report.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return result


def build_suites(suites: list[dict[str, Any]], output: Path, timeout: float) -> list[dict[str, Any]]:
    groups: dict[tuple[str, str], dict[str, Any]] = {}
    for suite in suites:
        properties = suite.get("gradle_properties", {})
        key = (suite["project"], json.dumps(properties, sort_keys=True))
        group = groups.setdefault(key, {"project": suite["project"], "properties": properties,
                                        "suite_ids": [], "tasks": []})
        group["suite_ids"].append(suite["id"])
        for task in suite.get("build_tasks", [":app:testDebugUnitTest", ":app:assembleDebug", ":app:assembleDebugAndroidTest"]):
            if task not in group["tasks"]:
                group["tasks"].append(task)
    built = []
    for group in groups.values():
        command = ["./gradlew", *group["tasks"],
                   *[f"-P{name}={value}" for name, value in group["properties"].items()], "--no-daemon", "--console=plain"]
        code, log = run_command(command, timeout=timeout, cwd=ROOT / group["project"])
        path = output / f"build-{group['suite_ids'][0]}.log"
        path.write_text(log, encoding="utf-8")
        built.append({**group, "passed": code == 0, "returncode": code, "log": path.name})
        if code:
            break
    return built


def select_suites(registry: list[dict[str, Any]], selected: list[str] | None,
                  allow_email_reset: bool) -> list[dict[str, Any]]:
    names = set(selected or [suite["id"] for suite in registry if suite.get("default", True)])
    unknown = names - {suite["id"] for suite in registry}
    if unknown:
        raise ValueError("Unknown suite IDs: " + ", ".join(sorted(unknown)))
    suites = [suite for suite in registry if suite["id"] in names]
    if not suites:
        raise ValueError("Select at least one reliability suite")
    variants: dict[str, str] = {}
    for suite in suites:
        previous = variants.setdefault(suite["test_apk"], suite["component"])
        if previous != suite["component"]:
            raise ValueError("Selected suites use different runner variants of one APK; run them in separate invocations")
    if any(suite.get("resets_app", False) for suite in suites) and not allow_email_reset:
        raise ValueError("Email suite resets Email data; select an isolated device and pass --allow-email-reset")
    return suites


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", action="append", help="One Android serial; repeat to validate several devices independently")
    parser.add_argument("--suite", action="append", help="Run a selected registry suite; repeat for multiple suites")
    parser.add_argument("--registry", type=Path, default=DEFAULT_REGISTRY)
    parser.add_argument("--list", action="store_true", help="List suites without contacting ADB")
    parser.add_argument("--adb", default=shutil.which("adb") or str(Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk")) / "platform-tools/adb"))
    parser.add_argument("--build", action="store_true", help="Build source and test APKs before validation")
    parser.add_argument("--build-only", action="store_true", help="Build only; do not contact devices or report device tests passed")
    parser.add_argument("--install", action="store_true", help="Explicitly update App and test APKs, preserving App data")
    parser.add_argument("--allow-email-reset", action="store_true", help="Authorize the selected Email suite to reset isolated Email App data")
    parser.add_argument("--timeout", type=float, default=180, help="Seconds per device operation/test (default 180)")
    parser.add_argument("--build-timeout", type=float, default=1200)
    parser.add_argument("--fail-fast", action="store_true")
    parser.add_argument("--output", type=Path, help="Private report directory; defaults to .agent/audits/app-reliability/<UTC timestamp>")
    args = parser.parse_args(argv)
    if not all(math.isfinite(value) and value > 0 for value in [args.timeout, args.build_timeout]):
        parser.error("Timeouts must be positive")
    try:
        registry = load_registry(args.registry)
        if args.list:
            print(json.dumps(registry, ensure_ascii=False, indent=2))
            return 0
        suites = select_suites(registry, args.suite, args.allow_email_reset)
    except (OSError, KeyError, ValueError) as error:
        parser.error(str(error))
    if args.build_only and args.install:
        parser.error("--build-only cannot be combined with --install")
    output = args.output or ROOT / ".agent/audits/app-reliability" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
    output.mkdir(parents=True, exist_ok=False)
    report: dict[str, Any] = {"schema_version": 1, "model_calls": 0, "device_tests_executed": False,
                              "installation_requested": args.install, "source_installed_by_this_run": False, "registry": str(args.registry),
                              "selected_suites": [suite["id"] for suite in suites], "builds": [], "devices": []}
    try:
        if args.build or args.build_only:
            report["builds"] = build_suites(suites, output, args.build_timeout)
            if not all(row["passed"] for row in report["builds"]):
                raise RuntimeError("App build failed; device validation was not started")
        if args.build_only:
            report["status"] = "built"
            report["passed"] = None
        else:
            serials = list(dict.fromkeys(args.serial or ([os.environ["ANDROID_SERIAL"]] if os.environ.get("ANDROID_SERIAL") else [])))
            if not serials:
                code, connected = run_command([args.adb, "devices"], timeout=30)
                ready = re.findall(r"^([^\s]+)\s+device\s*$", connected, re.M)
                if code or len(ready) != 1:
                    raise RuntimeError("Specify --serial; default selection requires exactly one connected device")
                serials = ready
            if len({re.sub(r"[^A-Za-z0-9_.-]", "_", serial) for serial in serials}) != len(serials):
                raise ValueError("Device serials collide after report-directory normalization")
            with ThreadPoolExecutor(max_workers=len(serials)) as workers:
                report["devices"] = list(workers.map(lambda serial: verify_device(serial, suites, args, output), serials))
            report["device_tests_executed"] = any(check.get("executed") for row in report["devices"] for check in row["suites"])
            report["source_installed_by_this_run"] = all(row.get("source_installed_by_this_run") for row in report["devices"])
            report["passed"] = all(row["passed"] for row in report["devices"])
            report["status"] = "passed" if report["passed"] else "failed"
    except Exception as error:
        report["passed"] = False
        report["status"] = "failed"
        report["error"] = f"{type(error).__name__}: {error}"
    (output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"status": report["status"], "report": str(output / "report.json"), "model_calls": 0}, ensure_ascii=False))
    return 0 if report["status"] in {"passed", "built"} else 1


if __name__ == "__main__":
    raise SystemExit(main())
