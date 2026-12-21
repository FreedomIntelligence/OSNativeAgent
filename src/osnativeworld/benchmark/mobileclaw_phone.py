"""Lifecycle of the pinned MobileClaw APK and its documented WebSocket port.

This module only prepares Android. Device actions remain upstream MobileClaw's
WebsocketController. The caller must hold a BenchmarkDeviceLease.
"""
from __future__ import annotations

from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import shlex
import subprocess
import time

from .gui_common import frozen_phone_app_identities


PACKAGE = "com.wisewk.assistant"
ACTIVITY = "com.example.ruyiclient.MainActivity"
ACCESSIBILITY = PACKAGE + "/com.example.ruyiclient.executor.MyAccessibilityService"
DEVICE_PORT = 6666


def read_public_app_directory(connection):
    """Read actual installed labels through the upstream helper's public API."""
    directory = []
    for app in frozen_phone_app_identities():
        if len(app.package_names) != 1:
            raise ValueError("MobileClaw phone roster requires one installed package per App")
        package = app.package_names[0]
        connection.send("get_app_display_name," + package)
        response = json.loads(connection.recv())
        label = response.get("message") if isinstance(response, dict) else None
        if (not isinstance(response, dict) or response.get("status") != "success"
                or not isinstance(label, str) or not label.strip() or len(label) > 256
                or any(ord(char) < 32 for char in label)):
            raise RuntimeError("MobileClaw helper returned no valid public App label: " + package)
        directory.append({"app_id": app.app_id, "catalog_name": app.display_name,
                          "package": package, "launcher_label": label.strip()})
    return directory


@contextmanager
def mobileclaw_phone(*, source_root: Path, serial: str, adb: str,
                    artifact_dir: Path | None = None, checkpoint=None):
    apk = source_root / "mobileclaw/resources/apk/MobileClaw.apk"
    if not apk.is_file():
        raise FileNotFoundError(apk)

    def command(*args: str, timeout: int = 60) -> str:
        result = subprocess.run([adb, "-s", serial, *args], check=True,
                                capture_output=True, text=True, timeout=timeout)
        return result.stdout.strip()

    def shell(*args: str) -> str:
        return command("shell", shlex.join(args))

    settings = {key: shell("settings", "get", "secure", key) for key in (
        "enabled_accessibility_services", "accessibility_enabled",
    )}
    evidence = {"package": PACKAGE, "apk": str(apk),
                "apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
                "device_port": DEVICE_PORT, "previous_settings": settings,
                "controller": "mobileclaw.device.phone.websocket_device.WebsocketController"}
    port = None
    if checkpoint is not None:
        checkpoint(dict(evidence, phase="before_setup"))
    try:
        # Installing the bundled helper is explicitly part of upstream setup.
        evidence["installation"] = command("install", "-r", str(apk), timeout=120)
        shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
        shell("am", "start", "-n", PACKAGE + "/" + ACTIVITY)
        time.sleep(1)
        existing = [] if settings["enabled_accessibility_services"] in ("", "null") else settings["enabled_accessibility_services"].split(":")
        services = ":".join(dict.fromkeys([*existing, ACCESSIBILITY]))
        shell("settings", "put", "secure", "enabled_accessibility_services", services)
        shell("settings", "put", "secure", "accessibility_enabled", "1")
        # MainActivity checks permission state on resume (setting it externally
        # while the Activity is already visible does not trigger that callback).
        time.sleep(1)
        shell("input", "keyevent", "KEYCODE_HOME")
        shell("am", "start", "-n", PACKAGE + "/" + ACTIVITY)
        port = int(command("forward", "tcp:0", f"tcp:{DEVICE_PORT}"))
        evidence["host_port"] = port
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="forward_created"))
        # Check availability without altering the upstream WebSocket client.
        import websocket
        last_error = None
        for _ in range(30):
            try:
                connection = websocket.create_connection(f"ws://127.0.0.1:{port}", timeout=2)
                try:
                    connection.send("width_height")
                    response = json.loads(connection.recv())
                    if (response.get("status") != "success"
                            or any(type(response.get(key)) is not int or response[key] <= 0 for key in ("width", "height"))):
                        raise RuntimeError("MobileClaw helper returned invalid screen dimensions")
                    evidence["health_check"] = {"command": "width_height", "response": response}
                finally:
                    connection.close()
                break
            except Exception as exc:
                last_error = type(exc).__name__
                time.sleep(0.5)
        else:
            if artifact_dir is not None:
                artifact_dir.mkdir(parents=True, exist_ok=True)
                (artifact_dir / "accessibility.txt").write_text(shell("dumpsys", "accessibility"))
                shell("uiautomator", "dump", "/sdcard/mobileclaw-setup.xml")
                (artifact_dir / "setup.xml").write_text(shell("cat", "/sdcard/mobileclaw-setup.xml"))
                screenshot = subprocess.run([adb, "-s", serial, "exec-out", "screencap", "-p"],
                                            capture_output=True, check=True, timeout=20).stdout
                (artifact_dir / "setup.png").write_bytes(screenshot)
            raise RuntimeError(f"MobileClaw APK WebSocket not ready: {last_error}")
        connection = websocket.create_connection(f"ws://127.0.0.1:{port}", timeout=2)
        try:
            evidence["public_app_directory"] = read_public_app_directory(connection)
            evidence["public_app_directory_source"] = "upstream_get_app_display_name"
        finally:
            connection.close()
        evidence["accessibility_enabled"] = ACCESSIBILITY in shell(
            "settings", "get", "secure", "enabled_accessibility_services").split(":")
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="ready"))
        yield evidence
    finally:
        errors = []
        def restore(label, function):
            try:
                function()
            except Exception as exc:
                errors.append({"operation": label, "error": f"{type(exc).__name__}:{exc}"})
        if port is not None:
            restore("remove_forward", lambda: command("forward", "--remove", f"tcp:{port}"))
        restore("stop_helper", lambda: shell("am", "force-stop", PACKAGE))
        for key, value in settings.items():
            if value == "null":
                restore(key, lambda key=key: shell("settings", "delete", "secure", key))
            else:
                restore(key, lambda key=key, value=value: shell("settings", "put", "secure", key, value))
        evidence["settings_restored"] = False
        def verify_restoration():
            evidence["settings_restored"] = all(
                shell("settings", "get", "secure", key) == value for key, value in settings.items())
        restore("verify_settings", verify_restoration)
        evidence["cleanup_errors"] = errors
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="cleanup"))
        if errors or not evidence["settings_restored"]:
            raise RuntimeError("MobileClaw helper cleanup failed: " + json.dumps(errors))
