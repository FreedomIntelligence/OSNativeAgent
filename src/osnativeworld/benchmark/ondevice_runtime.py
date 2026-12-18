"""Device-scoped control and redacted trajectory transport for an Android runtime."""

from __future__ import annotations

import os
import re
import shlex
import subprocess
import threading
import time
from pathlib import Path

from .osnative_live import AgentClient, OsnativeLiveError, RuntimeTrajectoryObserver

DEVICE_RUNTIME = "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs/root/osnative-runtime"
DEVICE_STATE = DEVICE_RUNTIME + "/.state"
SESSION_FILES = frozenset({"model.jsonl", "tools.jsonl", "events.jsonl", "metrics.json", "session.json", "android-audit-export.jsonl", "catalog.jsonl", "authorization.jsonl", "activation.jsonl"})
SHARED_FILES = frozenset({"_routing/router.jsonl", "_notification_triage/decisions.jsonl", "_memory/memory.jsonl", "_requests/model-http.jsonl"})


def ensure_termux_host_active(device, *, settle=time.sleep) -> bool:
    """Restore Termux's foreground service before starting device Node after boot.

    A run-as/proot process alone does not establish an Android application
    lifecycle. API 37 can block its UID's network as APP_BACKGROUND even while
    the local runtime listener and Android link appear healthy.
    Initialization only: the caller holds the device lease and restores the
    Agent Activity afterwards. Do not relax the device's network policies.
    """
    def ready():
        dump = device.command("shell", "dumpsys", "activity", "services", "com.termux")
        for block in re.split(r"\n\s*\* ServiceRecord", dump):
            if re.search(r"com\.termux/(?:com\.termux)?\.app\.TermuxService\b", block) and re.search(r"\bisForeground=true\b", block):
                return True
        return False

    if ready():
        return False
    device.command("shell", "am", "start", "-W", "-n", "com.termux/.app.TermuxActivity")
    for attempt in range(10):
        if ready():
            return True
        if attempt < 9:
            settle(1)
    raise OsnativeLiveError("Termux foreground service is not active; device runtime networking is not ready")


def refresh_agent_accessibility(device, *, settle=time.sleep) -> bool:
    """Rebind a registered service left disconnected by an App/test restart.

    Initialization only. Preserve every other registered service and restore
    the original setting even if the intermediate operation fails.
    """
    component = "org.osnative.agent/org.osnative.agent.gui.AgentAccessibilityService"
    key = "enabled_accessibility_services"
    previous = device.command("shell", "settings", "get", "secure", key)
    components = previous.split(":")
    if component not in components:
        return False
    remaining = ":".join(value for value in components if value != component)
    try:
        device.command("shell", "settings", "put", "secure", key, shlex.quote(remaining))
        settle(0.25)
    finally:
        device.command("shell", "settings", "put", "secure", key, shlex.quote(previous))
    return True


class OnDeviceRuntime:
    """One private ADB forward; credentials stay in memory and forwards never rebind."""

    def __init__(self, serial: str, adb: str | None = None):
        if not re.fullmatch(r"[A-Za-z0-9._:-]+", serial):
            raise ValueError("invalid Android serial")
        self.serial = serial
        self.adb = adb or "adb"
        self.port: int | None = None
        self.client: AgentClient

    def command(self, *args: str, input: str | None = None, timeout: float = 30) -> str:
        result = subprocess.run([self.adb, "-s", self.serial, *args], input=input,
                                text=True, capture_output=True, timeout=timeout)
        if result.returncode:
            # Never include command payloads: a provisioning command may carry secrets.
            raise OsnativeLiveError(f"device command failed on {self.serial} (exit {result.returncode})")
        return result.stdout.strip()

    def __enter__(self):
        try:
            self.port = int(self.command("forward", "--no-rebind", "tcp:0", "tcp:37438"))
            token = self.command("exec-out", "su", "0", "cat", DEVICE_STATE + "/agent-client.token")
            self.client = AgentClient(base_url=f"http://127.0.0.1:{self.port}", token=token)
            return self
        except BaseException:
            self.close()
            raise

    def close(self):
        if self.port is not None:
            port, self.port = self.port, None
            self.command("forward", "--remove", f"tcp:{port}")

    def __exit__(self, *_):
        self.close()


class OnDeviceTrajectoryObserver(RuntimeTrajectoryObserver):
    """Mirror authenticated snapshots into a private, per-run evaluator directory."""

    def __init__(self, client: AgentClient, *, runs_root: str | Path):
        super().__init__(runs_root=runs_root)
        self.client = client
        self._lock = threading.RLock()
        self._reading_snapshot = False
        self.runs_root.mkdir(mode=0o700, parents=True, exist_ok=True)

    def sync(self, session_id: str):
        if not re.fullmatch(r"osa_[A-Za-z0-9-]{8,116}", session_id):
            raise ValueError("invalid trajectory Session id")
        with self._lock:
            response = self.client.trajectory(session_id)
            body = response.body
            if response.status_code != 200 or body.get("session_id") != session_id:
                raise OsnativeLiveError("on-device trajectory export failed")
            files = body.get("files")
            allowed = {f"{session_id}/{name}" for name in SESSION_FILES} | SHARED_FILES
            if not isinstance(files, dict) or not files.keys() <= allowed or not all(isinstance(value, str) for value in files.values()):
                raise OsnativeLiveError("invalid on-device trajectory manifest")
            for name, content in files.items():
                path = self.runs_root / name
                path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                temporary = path.with_suffix(path.suffix + ".incoming")
                fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "w", encoding="utf-8") as stream:
                    stream.write(content)
                os.replace(temporary, path)

    def marker(self, session_id):
        with self._lock:
            if not self._reading_snapshot:
                self.sync(session_id)
            return super().marker(session_id)

    def snapshot(self, session_id, *, after=None):
        with self._lock:
            self.sync(session_id)
            self._reading_snapshot = True
            try:
                return super().snapshot(session_id, after=after)
            finally:
                self._reading_snapshot = False
