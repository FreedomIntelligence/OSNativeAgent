#!/usr/bin/env python3
"""Operate an installed device runtime without clearing Agent or product state."""

import argparse
import base64
import json
import math
import os
from contextlib import nullcontext
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "src"))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.ondevice_runtime import DEVICE_STATE, OnDeviceRuntime, OnDeviceTrajectoryObserver, ensure_termux_host_active, refresh_agent_accessibility
from osnativeworld.benchmark.ondevice_tls_clock import synchronize_tls_clock
from osnativeworld.benchmark.osnative_live import OsnativeLiveError, SessionEventsObserver
from osnativeworld.model_config import runtime_model_env, runtime_model_values

TERMUX_DEPLOY = "/data/data/com.termux/files/home/osnative-deploy"
OPTIONS = {"model": "OSA_MODEL_ID", "base_url": "OSA_MODEL_BASE_URL", "model_api": "OSA_MODEL_API", "model_input": "OSA_MODEL_INPUT", "observation_mode": "OSA_OBSERVATION_MODE", "reasoning_effort": "OSA_MODEL_REASONING_EFFORT", "temperature": "OSA_MODEL_TEMPERATURE", "activation_mode": "OSA_ACTIVATION_MODE"}
MODEL_FIELDS = frozenset(OPTIONS.values()) | {"OSA_MODEL_API_KEY", "OSA_MODEL_MAX_TOKENS", "OSA_MODEL_MAX_OUTPUT_TOKENS"}
# OSA_NATIVE_OPERATIONS is written only when off; clearing it here keeps a later "on" sync from inheriting a stale off.
MODEL_FIELDS = MODEL_FIELDS | {"OSA_APPFUNCTION_SURFACE", "OSA_INTENT_REVIEW", "OSA_NATIVE_OPERATIONS", "OSA_NATIVE_SUBSCRIPTIONS", "OSA_EVENT_SOURCES", "OSA_TASK_LAYER"}
MODEL_RETRY_FIELDS = {"OSA_MODEL_MAX_RETRIES", "OSA_MODEL_FIRST_REQUEST_TIMEOUT_S",
                      "OSA_MODEL_RETRY_REQUEST_TIMEOUT_S", "OSA_MODEL_RECOVERY_WAIT_S"}
MODEL_FIELDS = MODEL_FIELDS | MODEL_RETRY_FIELDS
REQUEST_GATE_OPTIONS = {"request_gate_url": "OSA_RATE_LIMIT_URL", "request_gate_id": "OSA_RATE_LIMIT_ID"}
REQUEST_GATE_FIELDS = frozenset(REQUEST_GATE_OPTIONS.values()) | {'OSA_RATE_LIMIT_TOKEN'}


def require_ok(response):
    if response.status_code not in (200, 202):
        raise OsnativeLiveError(f"runtime API failed ({response.status_code})")
    return response.body


def read_configuration(device):
    raw = device.command("exec-out", "su", "0", "cat", DEVICE_STATE + "/ondevice.env")
    values = {}
    for line in raw.splitlines():
        parts = shlex.split(line, comments=True)
        if not parts:
            continue
        if len(parts) != 1 or "=" not in parts[0]:
            raise ValueError("unsupported ondevice.env syntax")
        key, value = parts[0].split("=", 1)
        if not re.fullmatch(r"OSA_[A-Z0-9_]+", key):
            raise ValueError("unexpected runtime environment key")
        values[key] = value
    return values


def configure(device, args):
    changes = {key: getattr(args, key) for key in OPTIONS if getattr(args, key, None) is not None}
    mode = changes.get("observation_mode")
    legacy_input = changes.get("model_input")
    if mode is not None and legacy_input is not None and legacy_input != ("text" if mode == "text" else "text,image"):
        raise ValueError("--observation-mode conflicts with --model-input")
    if mode is not None or legacy_input is not None:
        changes["observation_mode"] = mode or ("text" if legacy_input == "text" else "hybrid")
        changes["model_input"] = "text" if changes["observation_mode"] == "text" else "text,image"
    values = read_configuration(device)
    old = dict(values)
    if getattr(args, 'clear_request_gate', False):
        for key in REQUEST_GATE_FIELDS:
            values.pop(key, None)
    explicit_gate = False
    for key, target in REQUEST_GATE_OPTIONS.items():
        value = getattr(args, key, None)
        if value is not None:
            explicit_gate = True
            if not value.strip() or any(c in value for c in '\r\n\0'):
                raise ValueError('invalid request gate setting')
            values[target] = value
    if explicit_gate:
        # The supervisor creates a fresh credential for every gate instance.
        # Never place it in argv, public status, or saved experiment metadata.
        token = os.environ.get('OSA_RATE_LIMIT_TOKEN', '')
        if not token.strip() or any(c in token for c in '\r\n\0'):
            raise ValueError('request gate token is missing or invalid in the host environment')
        values['OSA_RATE_LIMIT_TOKEN'] = token
    gate_fields = [bool(values.get(key)) for key in REQUEST_GATE_FIELDS]
    if any(gate_fields) and not all(gate_fields):
        raise ValueError('request gate requires URL, ID and a private token')
    if args.sync_model_env:
        inherited = {'OSA_ACTIVATION_MODE': os.environ['OSA_ACTIVATION_MODE']} if 'OSA_ACTIVATION_MODE' in os.environ else {}
        model_values = runtime_model_env(dotenv_path=args.env_file, environ=inherited)
        for key in MODEL_FIELDS:
            values.pop(key, None)
        values.update(model_values)
    # Remove the legacy setting; the explicit optional output budget is retained.
    values.pop("OSA_MODEL_MAX_TOKENS", None)
    if args.reset_model_parameters:
        for key in ("reasoning_effort", "temperature"):
            values.pop(OPTIONS[key], None)
    for key, value in changes.items():
        if not str(value).strip() or any(c in str(value) for c in "\r\n\0"):
            raise ValueError("invalid model parameter")
        values[OPTIONS[key]] = str(value)
    model_values = runtime_model_values(values)
    for key in MODEL_FIELDS:
        values.pop(key, None)
    values.update(model_values)
    if values == old:
        return False
    content = "".join(f"{key}={shlex.quote(value)}\n" for key, value in values.items())
    owner = device.command("exec-out", "su", "0", "stat", "-c", "%u:%g", DEVICE_STATE + "/ondevice.env")
    if not re.fullmatch(r"[0-9]+:[0-9]+", owner):
        raise ValueError("invalid runtime config owner")
    # Bytes travel on stdin, never in a shell argument or terminal log.
    encoded = base64.b64encode(content.encode()).decode()
    device.command("shell", "su", "0", "sh", "-s", input=(
        "set -eu\numask 077\n"
        f"printf %s {shlex.quote(encoded)} | base64 -d > {DEVICE_STATE}/ondevice.env.incoming\n"
        f"chmod 600 {DEVICE_STATE}/ondevice.env.incoming\n"
        f"chown {owner} {DEVICE_STATE}/ondevice.env.incoming\n"
        f"mv {DEVICE_STATE}/ondevice.env.incoming {DEVICE_STATE}/ondevice.env\n"
        f"restorecon -DF {DEVICE_STATE}/ondevice.env\n"
    ))
    return True


def link_listening(device, *, timeout=30):
    listeners = device.command("exec-out", "su", "0", "cat", "/proc/net/tcp", "/proc/net/tcp6", timeout=timeout)
    return any(len(parts := line.split()) > 3 and parts[1].upper().endswith(":923D")
               and parts[3] == "0A" for line in listeners.splitlines())


def wait_runtime_stopped(device, timeout):
    deadline = time.monotonic() + min(timeout, 30)
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise OsnativeLiveError("previous runtime is still listening on 37437; configuration was saved but not applied")
        try:
            if not link_listening(device, timeout=min(5, remaining)):
                return
        except subprocess.TimeoutExpired:
            raise OsnativeLiveError("could not verify that the previous runtime stopped; configuration was saved but not applied") from None
        time.sleep(min(0.25, max(0, deadline - time.monotonic())))


def expected_runtime_settings(values):
    model = runtime_model_values(values)
    return {
        "deployment": "ondevice", "model": model["OSA_MODEL_ID"],
        "api": model["OSA_MODEL_API"], "observation_mode": model["OSA_OBSERVATION_MODE"],
        "model_input": model["OSA_MODEL_INPUT"],
        "activation_mode": model['OSA_ACTIVATION_MODE'],
        "appfunction_surface": model['OSA_APPFUNCTION_SURFACE'],
        "reasoning_effort": model.get("OSA_MODEL_REASONING_EFFORT"),
        "temperature": float(model["OSA_MODEL_TEMPERATURE"]) if "OSA_MODEL_TEMPERATURE" in model else None,
        "max_tokens": int(model["OSA_MODEL_MAX_OUTPUT_TOKENS"]) if "OSA_MODEL_MAX_OUTPUT_TOKENS" in model else None,
        **({'model_request_policy': {
            'max_retries': int(model.get('OSA_MODEL_MAX_RETRIES', '10')),
            'first_request_timeout_s': int(model.get('OSA_MODEL_FIRST_REQUEST_TIMEOUT_S', '120')),
            'retry_request_timeout_s': int(model.get('OSA_MODEL_RETRY_REQUEST_TIMEOUT_S', '150')),
            'recovery_wait_s': int(model.get('OSA_MODEL_RECOVERY_WAIT_S', '0')),
        }} if MODEL_RETRY_FIELDS.intersection(model) else {}),
        **({'request_gate': values['OSA_RATE_LIMIT_URL'], 'request_gate_id': values['OSA_RATE_LIMIT_ID']}
           if values.get('OSA_RATE_LIMIT_URL') else {}),
    }


def verify_runtime_settings(status, expected):
    runtime = status.get("runtime") if isinstance(status, dict) else None
    if not isinstance(runtime, dict):
        raise OsnativeLiveError("runtime did not report its model settings")
    mismatches = []
    for key, value in expected.items():
        if key == 'appfunction_surface' and value == 'all' and key not in runtime:
            continue  # Legacy runtimes expose the unrestricted AppFunction set.
        if key == 'activation_mode' and value == 'standard' and key not in runtime:
            continue  # Older runtimes implement the standard activation path.
        actual = runtime.get(key)
        if key not in runtime or (value is None and actual is not None):
            mismatches.append(key)
        elif isinstance(value, float):
            if type(actual) not in (int, float) or not math.isfinite(actual) or actual != value:
                mismatches.append(key)
        elif type(value) is int:
            if type(actual) is not int or actual != value:
                mismatches.append(key)
        elif key == 'model_request_policy':
            if not isinstance(actual, dict) or any(type(actual.get(k)) is not int or actual[k] != v for k, v in value.items()):
                mismatches.append(key)
        elif value is not None and (not isinstance(actual, str) or actual != value):
            mismatches.append(key)
    policy = expected.get('model_request_policy', {})
    if policy.get('recovery_wait_s', 0) > 0:
        recovery = runtime.get('model_recovery')
        if (not isinstance(recovery, dict) or recovery.get('enabled') is not True
                or recovery.get('wait_ms') != 1000 * policy['recovery_wait_s']
                or recovery.get('checkpoint_scope') != 'live_process_only'):
            mismatches.append('model_recovery')
    if mismatches:
        raise OsnativeLiveError("runtime has not applied the saved configuration: " + ", ".join(mismatches))


def initialize(args):
    device = OnDeviceRuntime(args.serial, args.adb)
    # The AppFunction app_process entry requires UID 2000. ADB can remain
    # rooted after development even though get-state still reports "device".
    if device.command("shell", "id", "-u") == "0":
        device.command("unroot")
        device.command("wait-for-device")
    if device.command("shell", "id", "-u") != "2000":
        raise OsnativeLiveError("AppFunction transport requires ADB shell UID 2000")
    ensure_termux_host_active(device)
    changed = configure(device, args)
    expected = expected_runtime_settings(read_configuration(device))
    changed = synchronize_tls_clock(device) or changed
    if changed or args.restart_runtime:
        device.command("shell", "su", "0", "sh", "-s", input=(
            "pkill -f 'proot.*osnative-runtime/ondevice/start-runtime.sh' || true\n"
            "pkill -f 'node start.mjs' || true\n"
        ))
        wait_runtime_stopped(device, args.wait)
    if changed or args.restart_runtime or not link_listening(device):
        device.command("shell", "run-as", "com.termux", "sh", TERMUX_DEPLOY + "/start-runtime-termux.sh")
    subprocess.run([sys.executable, str(ROOT / "scripts/provision_agent_permissions.py"), "--serial", args.serial], check=True, stdout=subprocess.DEVNULL)
    device.command("shell", "am", "start", "-W", "-n", "org.osnative.agent/.ui.AgentActivity")
    deadline = time.monotonic() + args.wait
    last_error = None
    accessibility_refresh_attempted = False
    while time.monotonic() < deadline:
        try:
            with OnDeviceRuntime(args.serial, args.adb) as connection:
                status = require_ok(connection.client.status())
                verify_runtime_settings(status, expected)
                if status.get("android_connected") is not True:
                    raise OsnativeLiveError("Android link not connected")
                if status.get("accessibility_connected") is not True:
                    if not accessibility_refresh_attempted:
                        accessibility_refresh_attempted = True
                        require_ok(connection.client.control("disable"))
                        refresh_agent_accessibility(device)
                    raise OsnativeLiveError("Accessibility not connected")
                if status.get("capability_catalog", {}).get("ready") is not True:
                    raise OsnativeLiveError("Capability catalog not ready")
                if status.get("appfunctions_bridge", {}).get("transport_ready") is not True:
                    raise OsnativeLiveError("AppFunction ADB transport not ready")
                require_ok(connection.client.control("disable" if args.leave_disabled else "enable"))
                final_status = require_ok(connection.client.status())
                verify_runtime_settings(final_status, expected)
                print(json.dumps(final_status, ensure_ascii=False, indent=2))
                return
        except (OsnativeLiveError, subprocess.TimeoutExpired) as exc:
            last_error = exc
            time.sleep(1)
    raise OsnativeLiveError(f"on-device initialization timed out: {last_error}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("config", "initialize", "status", "sessions", "query", "export"))
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb")
    parser.add_argument("--model")
    parser.add_argument("--base-url", help="model service endpoint; API keys are read from --env-file")
    parser.add_argument("--model-api", choices=("openai-completions", "openai-responses"))
    parser.add_argument("--model-input", choices=("text", "text,image"))
    parser.add_argument("--observation-mode", choices=("text", "hybrid"))
    parser.add_argument("--activation-mode", choices=("standard", "rolling"))
    parser.add_argument("--reasoning-effort")
    parser.add_argument("--temperature", type=float)
    parser.add_argument("--reset-model-parameters", action="store_true")
    parser.add_argument("--restart-runtime", action="store_true")
    parser.add_argument("--sync-model-env", action="store_true",
                        help="config/initialize: replace model settings from --env-file, including API, observation mode and reasoning")
    parser.add_argument('--request-gate-url', help='Shared worker request gate reachable from this device')
    parser.add_argument('--request-gate-id')
    parser.add_argument('--clear-request-gate', action='store_true', help='Remove a previous worker pool gate while idle')
    parser.add_argument("--env-file", type=Path, default=Path(os.environ.get("OSNATIVE_ENV_FILE") or ROOT / ".env"),
                        help="private model configuration file used by --sync-model-env (default: repository .env)")
    parser.add_argument("--no-build-install", action="store_true", help="compatibility: on-device initialization uses the installed payload")
    parser.add_argument("--leave-disabled", action="store_true")
    parser.add_argument("--wait", type=float, default=120)
    parser.add_argument("--wait-for-completion", action="store_true")
    parser.add_argument("--text")
    parser.add_argument("--session-id")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if not math.isfinite(args.wait) or args.wait <= 0:
        parser.error("--wait must be a positive finite number")
    if args.operation not in {"config", "initialize"} and (any(getattr(args, key) is not None for key in OPTIONS | REQUEST_GATE_OPTIONS) or args.restart_runtime or args.reset_model_parameters or args.sync_model_env or args.clear_request_gate):
        parser.error("model configuration options require config or initialize")
    if args.operation == "config" and args.restart_runtime:
        parser.error("--restart-runtime requires initialize; config only saves settings")
    if args.operation in {"config", "initialize"}:
        lease = nullcontext() if os.environ.get('OSA_DEPLOY_LEASE_HELD') == args.serial else BenchmarkDeviceLease.acquire(serial=args.serial, run_id=f"ondevice-{args.operation}", runner="ondevice-operations")
        with lease:
            if args.operation == "config":
                changed = configure(OnDeviceRuntime(args.serial, args.adb), args)
                print(json.dumps({"updated": changed, "configuration_file": DEVICE_STATE + "/ondevice.env", "applies_on_runtime_start": True}, indent=2))
            else:
                initialize(args)
        return
    with OnDeviceRuntime(args.serial, args.adb) as device:
        if args.operation == "status":
            result = require_ok(device.client.status())
        elif args.operation == "sessions":
            result = require_ok(device.client.sessions())
        elif args.operation == "query":
            if not args.text:
                parser.error("query requires --text")
            result = require_ok(device.client.query(args.text, session_id=args.session_id))
            if args.wait_for_completion:
                terminal = SessionEventsObserver(device.client).wait_for_terminal_turn(result["session_id"], timeout_s=args.wait)
                result = {**result, "terminal_reason": terminal.terminal_reason}
                if terminal.terminal_reason == "error":
                    raise OsnativeLiveError(f"query failed in Session {result['session_id']}")
        else:
            if not args.session_id or not args.output:
                parser.error("export requires --session-id and --output (directory)")
            observer = OnDeviceTrajectoryObserver(device.client, runs_root=args.output)
            observer.sync(args.session_id)
            result = {"session_id": args.session_id, "runs_root": str(args.output)}
        print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
