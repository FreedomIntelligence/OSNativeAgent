"""Host-only failure detection; does not schedule the subject or execute actions."""
from __future__ import annotations

import subprocess
import threading


class PhoneConnectionError(RuntimeError):
    pass


def require_online(adb, serial):
    try:
        reply = subprocess.run([adb, "-s", serial, "get-state"], capture_output=True,
                               text=True, timeout=5)
    except (OSError, subprocess.SubprocessError) as exc:
        raise PhoneConnectionError(f"ANDROID_TRANSPORT_FAILED:{type(exc).__name__}") from exc
    if reply.returncode or reply.stdout.strip() != "device":
        raise PhoneConnectionError("ANDROID_OFFLINE:" + serial)


class PhoneConnectionGuard:
    """Detect lost devices even during synchronous upstream handle_message().

    A failed model request is not a phone failure. Observe the official retry
    state without changing its retry count, delays, timeouts or action methods.
    """
    def __init__(self, *, adb, serial, clients, on_failure):
        self.adb, self.serial = adb, serial
        self.clients, self.on_failure = clients, on_failure
        self._stop = threading.Event()
        self._thread = None
        self._reconnecting_clients = set()

    def check(self):
        require_online(self.adb, self.serial)
        for client in self.clients():
            if client._closing:
                continue
            if client._reconnecting:
                self._reconnecting_clients.add(client)
            elif client.is_running.is_set():
                self._reconnecting_clients.discard(client)
            elif client in self._reconnecting_clients and not client.thread.is_alive():
                raise PhoneConnectionError("MOBILECLAW_PHONE_RECONNECT_EXHAUSTED:" + self.serial)

    def _run(self):
        while not self._stop.wait(1):
            try:
                self.check()
            except Exception as exc:
                if not self._stop.is_set():
                    error = exc if isinstance(exc, PhoneConnectionError) else PhoneConnectionError(
                        "MOBILECLAW_CONNECTION_CHECK_FAILED:" + type(exc).__name__)
                    self.on_failure(error)
                return

    def start(self):
        if self._thread is None:
            self.check()
            self._thread = threading.Thread(target=self._run, name="mobileclaw-phone-health", daemon=True)
            self._thread.start()

    def close(self):
        self._stop.set()
        if self._thread is not None and self._thread is not threading.current_thread():
            self._thread.join(timeout=10)
            if self._thread.is_alive():
                raise PhoneConnectionError("MOBILECLAW_CONNECTION_GUARD_SHUTDOWN_INCOMPLETE")
