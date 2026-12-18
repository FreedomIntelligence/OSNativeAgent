"""Android-callback wake transport for the persistent host Agent Core.

The socket is only an edge notification. Durable user/world payloads remain in
the Harness Room database and cross the existing cursor/ACK barrier after a
wake. A reconnect begins with a tail snapshot, so socket loss cannot lose work.
"""

from __future__ import annotations

import json
import os
import select
import socket
import subprocess
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Mapping

from .android_bridge import _adb_content_call
from .android_transport import AndroidTransportEpochLost


_PROTOCOL = "osnativeworld.android_activation_wake.v1"
_MAX_NOTICE_BYTES = 64 * 1024


@dataclass
class AndroidActivationWakeStream:
    """Subscribe to Android-owned activation edges through an ADB forward."""

    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.harness.provider"
    connect_timeout_seconds: float = 10.0
    audit_log: list[dict[str, Any]] = field(default_factory=list, init=False, repr=False)

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")
        if not self.serial.strip():
            raise ValueError("activation_wake_serial_must_not_be_empty")
        if not self.authority.strip():
            raise ValueError("activation_wake_authority_must_not_be_empty")
        if self.connect_timeout_seconds <= 0:
            raise ValueError("activation_wake_connect_timeout_must_be_positive")
        self._socket: socket.socket | None = None
        self._buffer = bytearray()
        self._host_port: int | None = None
        self._device_port: int | None = None
        self._reset_generation: str | None = None
        self._reset_epoch: int | None = None
        self._closed = False
        self._interrupted = False
        self._lock = threading.Lock()

    @property
    def is_connected(self) -> bool:
        return self._socket is not None and not self._closed

    @property
    def host_port(self) -> int | None:
        return self._host_port

    def acquire(self) -> Mapping[str, Any]:
        """Start/resume the Android broker and establish one push subscription."""

        if self._closed:
            raise RuntimeError("activation_wake_stream_closed")
        self._interrupted = False
        status = self._read_status()
        generation, epoch, device_port = self._validate_status(status)
        if self._reset_generation is not None and (
            generation != self._reset_generation or epoch != self._reset_epoch
        ):
            raise AndroidTransportEpochLost("activation_wake_reset_epoch_changed")
        self._reset_generation = generation
        self._reset_epoch = epoch
        self._connect(device_port)
        notice = self._read_notice(self.connect_timeout_seconds, stop_event=None)
        self._validate_notice(notice)
        receipt = {
            "ok": True,
            "protocol": _PROTOCOL,
            "protocol_version": 1,
            "transport": "android_callback_socket",
            "reset_generation": generation,
            "reset_epoch": epoch,
            "device_port": device_port,
            "host_port": self._host_port,
            "world_tail": self._required_integer("world_tail", notice.get("world_tail"), 0),
            "user_tail": self._required_integer("user_tail", notice.get("user_tail"), 0),
            "initial_notice_kind": notice.get("kind"),
        }
        self.audit_log.append({"event": "acquire", **receipt})
        return receipt

    def wait(self, timeout_seconds: float, stop_event: threading.Event) -> bool:
        """Block locally until Android pushes an edge or the safety timeout expires."""

        if timeout_seconds < 0:
            raise ValueError("activation_wake_timeout_must_not_be_negative")
        if self._closed:
            raise RuntimeError("activation_wake_stream_closed")
        if stop_event.is_set() or self._interrupted:
            return False
        deadline = time.monotonic() + timeout_seconds
        while not stop_event.is_set() and not self._interrupted:
            if self._socket is None:
                # A process/socket loss is recoverable because the first frame
                # after reconnect is a durable tail snapshot.
                self.acquire()
                return True
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            try:
                notice = self._read_notice(remaining, stop_event=stop_event)
            except TimeoutError:
                return False
            except (ConnectionError, OSError):
                self._disconnect(remove_forward=True)
                if stop_event.is_set() or self._interrupted:
                    return False
                continue
            self._validate_notice(notice)
            self.audit_log.append({
                "event": "wake",
                "kind": notice.get("kind"),
                "sequence": notice.get("sequence"),
                "world_tail": notice.get("world_tail"),
                "user_tail": notice.get("user_tail"),
                "emitted_at": notice.get("emitted_at"),
                "received_at": int(time.time() * 1000),
            })
            return True
        return False

    def interrupt(self) -> None:
        """Unblock a runner that is currently waiting without deleting ACK state."""

        self._interrupted = True
        active = self._socket
        if active is not None:
            try:
                active.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        self._interrupted = True
        self._disconnect(remove_forward=True)

    def _read_status(self) -> dict[str, Any]:
        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/activation",
            "activation_wake_status",
            timeout_seconds=self.connect_timeout_seconds,
        )
        self.audit_log.append({
            "event": "status",
            "response": dict(result),
        })
        return result

    def _connect(self, device_port: int) -> None:
        self._disconnect(remove_forward=True)
        forwarded = subprocess.run(
            [
                self.adb,
                "-s",
                self.serial,
                "forward",
                "tcp:0",
                f"tcp:{device_port}",
            ],
            check=True,
            capture_output=True,
            text=True,
            timeout=self.connect_timeout_seconds,
        ).stdout.strip()
        try:
            host_port = int(forwarded)
        except ValueError as exc:
            raise RuntimeError("activation_wake_invalid_adb_forward_port") from exc
        if not 1 <= host_port <= 65_535:
            raise RuntimeError("activation_wake_invalid_adb_forward_port")
        try:
            connected = socket.create_connection(
                ("127.0.0.1", host_port),
                timeout=self.connect_timeout_seconds,
            )
            connected.setblocking(False)
        except BaseException:
            self._remove_forward(host_port)
            raise
        self._socket = connected
        self._buffer.clear()
        self._host_port = host_port
        self._device_port = device_port

    def _read_notice(
        self,
        timeout_seconds: float,
        *,
        stop_event: threading.Event | None,
    ) -> dict[str, Any]:
        deadline = time.monotonic() + timeout_seconds
        while True:
            newline = self._buffer.find(b"\n")
            if newline >= 0:
                raw = bytes(self._buffer[:newline])
                del self._buffer[: newline + 1]
                try:
                    notice = json.loads(raw.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    raise RuntimeError("activation_wake_invalid_notice") from exc
                if not isinstance(notice, dict):
                    raise RuntimeError("activation_wake_invalid_notice")
                return notice
            if len(self._buffer) > _MAX_NOTICE_BYTES:
                raise RuntimeError("activation_wake_notice_too_large")
            if stop_event is not None and stop_event.is_set():
                raise TimeoutError
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError
            active = self._socket
            if active is None:
                raise ConnectionError("activation_wake_socket_disconnected")
            readable, _, _ = select.select(
                [active],
                [],
                [],
                min(remaining, 0.25),
            )
            if not readable:
                continue
            chunk = active.recv(4096)
            if not chunk:
                raise ConnectionError("activation_wake_socket_eof")
            self._buffer.extend(chunk)

    def _validate_status(self, status: Mapping[str, Any]) -> tuple[str, int, int]:
        if status.get("ok") is not True:
            raise RuntimeError(
                f"activation_wake_status_failed:{status.get('error', 'unknown')}"
            )
        if status.get("protocol") != _PROTOCOL or status.get("protocol_version") != 1:
            raise RuntimeError("activation_wake_protocol_mismatch")
        if status.get("transport") != "android_callback_socket":
            raise RuntimeError("activation_wake_transport_mismatch")
        if status.get("periodic_drain_required") is not False:
            raise RuntimeError("activation_wake_requires_periodic_drain")
        generation = status.get("reset_generation")
        if not isinstance(generation, str) or not generation.strip():
            raise RuntimeError("activation_wake_invalid_reset_generation")
        epoch = self._required_integer("reset_epoch", status.get("reset_epoch"), 0)
        port = self._required_integer("port", status.get("port"), 1)
        if port > 65_535:
            raise RuntimeError("activation_wake_invalid_device_port")
        return generation.strip(), epoch, port

    def _validate_notice(self, notice: Mapping[str, Any]) -> None:
        if notice.get("protocol") != _PROTOCOL or notice.get("protocol_version") != 1:
            raise RuntimeError("activation_wake_notice_protocol_mismatch")
        generation = notice.get("reset_generation")
        epoch = self._required_integer("reset_epoch", notice.get("reset_epoch"), 0)
        if generation != self._reset_generation or epoch != self._reset_epoch:
            raise AndroidTransportEpochLost("activation_wake_reset_epoch_changed")
        kind = notice.get("kind")
        if kind not in {"snapshot", "world_event", "user_message", "transport_reset"}:
            raise RuntimeError("activation_wake_notice_kind_invalid")
        self._required_integer("sequence", notice.get("sequence"), 0)
        self._required_integer("world_tail", notice.get("world_tail"), 0)
        self._required_integer("user_tail", notice.get("user_tail"), 0)
        if kind == "transport_reset":
            raise AndroidTransportEpochLost("activation_wake_transport_reset")

    @staticmethod
    def _required_integer(name: str, value: object, minimum: int) -> int:
        if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
            raise RuntimeError(f"activation_wake_invalid_{name}")
        return value

    def _disconnect(self, *, remove_forward: bool) -> None:
        with self._lock:
            active = self._socket
            self._socket = None
            self._buffer.clear()
            if active is not None:
                try:
                    active.close()
                except OSError:
                    pass
            host_port = self._host_port
            self._host_port = None
            self._device_port = None
            if remove_forward and host_port is not None:
                self._remove_forward(host_port)

    def _remove_forward(self, host_port: int) -> None:
        subprocess.run(
            [
                self.adb,
                "-s",
                self.serial,
                "forward",
                "--remove",
                f"tcp:{host_port}",
            ],
            check=False,
            capture_output=True,
            text=True,
            timeout=self.connect_timeout_seconds,
        )

