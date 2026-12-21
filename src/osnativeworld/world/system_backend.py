"""Small evaluator-only backend for mutable Android system state.

The backend talks directly to ``adb shell``.  It has no Harness dependency and
does not expose a control surface to the Agent.  Every mutation is proved by a
fresh canonical readback before a receipt is returned.
"""

from __future__ import annotations

import os
import re
import subprocess
import time
from collections.abc import Callable, Mapping, Sequence
from pathlib import Path
from typing import Any

from osnativeworld.brightness import (
    brightness_raw_to_slider_percent,
    brightness_slider_percent_to_raw,
)


SYSTEM_RECEIPT_PROTOCOL = "osnativeworld.world.system_receipt.v1"
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class SystemBackendError(RuntimeError):
    """A system request is invalid or an ADB/readback operation failed."""


class SystemPostconditionError(SystemBackendError):
    """Android accepted a mutation but canonical readback did not converge."""

    def __init__(self, message: str, receipt: Mapping[str, Any]) -> None:
        super().__init__(message)
        self.receipt = dict(receipt)


class SystemBackend:
    """Direct-ADB control for the intentionally small system-state surface."""

    _OPERATIONS = {
        "battery.set",
        "display.set",
        "connectivity.airplane_mode.set",
        "connectivity.wifi.set",
    }

    def __init__(
        self,
        *,
        serial: str = "emulator-5554",
        adb_path: str | None = None,
        process_runner: _ProcessRunner = subprocess.run,
        command_timeout_s: float = 15.0,
        postcondition_timeout_s: float = 5.0,
        poll_interval_s: float = 0.1,
        monotonic: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        if not isinstance(serial, str) or not _SERIAL_RE.fullmatch(serial):
            raise ValueError("invalid Android serial")
        self.serial = serial
        self.adb_path = adb_path or self._resolve_adb_path()
        self._process_runner = process_runner
        self.command_timeout_s = max(0.1, float(command_timeout_s))
        self.postcondition_timeout_s = max(0.0, float(postcondition_timeout_s))
        self.poll_interval_s = max(0.0, float(poll_interval_s))
        self._monotonic = monotonic
        self._sleep = sleep

    @staticmethod
    def _resolve_adb_path() -> str:
        configured = os.environ.get("OSNATIVEWORLD_ADB")
        if configured:
            return configured
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
        return str(candidate) if candidate is not None and candidate.exists() else "adb"

    def _adb(self, arguments: Sequence[str]) -> str:
        command = [self.adb_path, "-s", self.serial, *map(str, arguments)]
        try:
            completed = self._process_runner(
                command,
                capture_output=True,
                text=True,
                timeout=self.command_timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise SystemBackendError(f"ADB command could not run: {exc}") from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout or "").strip()[-500:]
            raise SystemBackendError(
                f"ADB command exited {completed.returncode}: {detail or 'no diagnostic'}"
            )
        return completed.stdout.strip()

    @staticmethod
    def _integer(raw: str, label: str, *, minimum: int, maximum: int) -> int:
        try:
            value = int(raw.strip())
        except ValueError as exc:
            raise SystemBackendError(f"malformed {label} readback: {raw!r}") from exc
        if value < minimum or value > maximum:
            raise SystemBackendError(f"out-of-range {label} readback: {value}")
        return value

    @staticmethod
    def _enabled(raw: str, label: str) -> bool:
        normalized = " ".join(raw.strip().lower().split())
        if normalized in {"enabled", "true", "1", "on"}:
            return True
        if normalized in {"disabled", "false", "0", "off"}:
            return False
        # ``cmd wifi status`` uses sentences on current Android releases.
        if normalized.startswith(("wi-fi is enabled", "wifi is enabled")):
            return True
        if normalized.startswith(("wi-fi is disabled", "wifi is disabled")):
            return False
        raise SystemBackendError(f"malformed {label} readback: {raw!r}")

    def readback(self) -> Mapping[str, Any]:
        """Return the canonical, evaluator-owned Android system projection."""

        level = self._integer(
            self._adb(("shell", "cmd", "battery", "get", "level")),
            "battery level",
            minimum=0,
            maximum=100,
        )
        status = self._integer(
            self._adb(("shell", "cmd", "battery", "get", "status")),
            "battery status",
            minimum=1,
            maximum=5,
        )
        raw_brightness = self._integer(
            self._adb(("shell", "settings", "get", "system", "screen_brightness")),
            "display brightness",
            minimum=0,
            maximum=255,
        )
        raw_mode = self._integer(
            self._adb(
                ("shell", "settings", "get", "system", "screen_brightness_mode")
            ),
            "display brightness mode",
            minimum=0,
            maximum=1,
        )
        airplane_mode = self._enabled(
            self._adb(("shell", "cmd", "connectivity", "airplane-mode")),
            "airplane mode",
        )
        wifi_enabled = self._enabled(
            self._adb(("shell", "cmd", "wifi", "status")),
            "Wi-Fi",
        )
        return {
            "android": {
                "battery": {
                    "level": level,
                    "charging": status in {2, 5},
                    "status": status,
                },
                "display": {
                    "brightness_raw": raw_brightness,
                    "brightness_percent": brightness_raw_to_slider_percent(
                        raw_brightness
                    ),
                    "mode": "automatic" if raw_mode == 1 else "manual",
                },
                "connectivity": {
                    "airplane_mode": airplane_mode,
                    "wifi_enabled": wifi_enabled,
                },
            }
        }

    @staticmethod
    def _strict_payload(
        payload: Mapping[str, Any], *, allowed: set[str], operation: str
    ) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise SystemBackendError(f"{operation} payload must be an object")
        unknown = set(payload) - allowed
        if unknown:
            raise SystemBackendError(
                f"{operation} payload has unknown fields: "
                + ", ".join(sorted(str(item) for item in unknown))
            )
        if not payload:
            raise SystemBackendError(f"{operation} payload must set at least one field")
        return dict(payload)

    @staticmethod
    def _positive_epoch(at_epoch_ms: int) -> int:
        if (
            isinstance(at_epoch_ms, bool)
            or not isinstance(at_epoch_ms, int)
            or at_epoch_ms <= 0
        ):
            raise SystemBackendError("at_epoch_ms must be a positive integer")
        return at_epoch_ms

    @staticmethod
    def _desired(operation: str, payload: Mapping[str, Any]) -> dict[str, Any]:
        if operation == "battery.set":
            value = SystemBackend._strict_payload(
                payload, allowed={"level", "charging"}, operation=operation
            )
            if "level" in value and (
                isinstance(value["level"], bool)
                or not isinstance(value["level"], int)
                or not 0 <= value["level"] <= 100
            ):
                raise SystemBackendError("battery.set level must be an integer from 0 to 100")
            if "charging" in value and not isinstance(value["charging"], bool):
                raise SystemBackendError("battery.set charging must be boolean")
            return {f"android.battery.{key}": item for key, item in value.items()}
        if operation == "display.set":
            value = SystemBackend._strict_payload(
                payload,
                allowed={"brightness_percent", "mode"},
                operation=operation,
            )
            if "brightness_percent" in value and (
                isinstance(value["brightness_percent"], bool)
                or not isinstance(value["brightness_percent"], int)
                or not 0 <= value["brightness_percent"] <= 100
            ):
                raise SystemBackendError(
                    "display.set brightness_percent must be an integer from 0 to 100"
                )
            if "mode" in value and value["mode"] not in {"manual", "automatic"}:
                raise SystemBackendError("display.set mode must be manual or automatic")
            if "brightness_percent" in value:
                raw = brightness_slider_percent_to_raw(value["brightness_percent"])
                # The Settings value is integer-valued, so the canonical target
                # is the percent obtained by converting that exact raw value back.
                value["brightness_percent"] = brightness_raw_to_slider_percent(raw)
            return {f"android.display.{key}": item for key, item in value.items()}
        if operation in {
            "connectivity.airplane_mode.set",
            "connectivity.wifi.set",
        }:
            value = SystemBackend._strict_payload(
                payload, allowed={"enabled"}, operation=operation
            )
            if set(value) != {"enabled"} or not isinstance(value["enabled"], bool):
                raise SystemBackendError(f"{operation} enabled must be boolean")
            field = (
                "airplane_mode"
                if operation == "connectivity.airplane_mode.set"
                else "wifi_enabled"
            )
            return {f"android.connectivity.{field}": value["enabled"]}
        raise SystemBackendError(f"unsupported system operation: {operation}")

    @staticmethod
    def _at_path(state: Mapping[str, Any], path: str) -> Any:
        current: Any = state
        for part in path.split("."):
            if not isinstance(current, Mapping) or part not in current:
                raise SystemBackendError(f"canonical readback is missing {path}")
            current = current[part]
        return current

    @classmethod
    def _matches(cls, state: Mapping[str, Any], desired: Mapping[str, Any]) -> bool:
        return all(cls._at_path(state, path) == value for path, value in desired.items())

    def _set(self, operation: str, payload: Mapping[str, Any]) -> None:
        if operation == "battery.set":
            if "charging" in payload:
                if payload["charging"]:
                    self._adb(("shell", "cmd", "battery", "set", "-f", "ac", "1"))
                    status = "2"
                else:
                    self._adb(("shell", "cmd", "battery", "unplug", "-f"))
                    status = "3"
                self._adb(
                    ("shell", "cmd", "battery", "set", "-f", "status", status)
                )
            if "level" in payload:
                self._adb(
                    (
                        "shell",
                        "cmd",
                        "battery",
                        "set",
                        "-f",
                        "level",
                        str(payload["level"]),
                    )
                )
            return
        if operation == "display.set":
            if "mode" in payload:
                self._adb(
                    (
                        "shell",
                        "settings",
                        "put",
                        "system",
                        "screen_brightness_mode",
                        "1" if payload["mode"] == "automatic" else "0",
                    )
                )
            if "brightness_percent" in payload:
                raw = brightness_slider_percent_to_raw(payload["brightness_percent"])
                self._adb(
                    (
                        "shell",
                        "settings",
                        "put",
                        "system",
                        "screen_brightness",
                        str(raw),
                    )
                )
            return
        if operation == "connectivity.airplane_mode.set":
            self._adb(
                (
                    "shell",
                    "cmd",
                    "connectivity",
                    "airplane-mode",
                    "enable" if payload["enabled"] else "disable",
                )
            )
            return
        if operation == "connectivity.wifi.set":
            self._adb(
                (
                    "shell",
                    "svc",
                    "wifi",
                    "enable" if payload["enabled"] else "disable",
                )
            )
            return
        raise SystemBackendError(f"unsupported system operation: {operation}")

    def validate(self, operation: str, payload: Mapping[str, Any]) -> None:
        """Validate an APPLY before the controller advances Android time."""

        self._desired(operation, payload)

    def apply(
        self,
        operation: str,
        payload: Mapping[str, Any],
        at_epoch_ms: int,
    ) -> Mapping[str, Any]:
        """Apply one strict system event and return before/after evidence."""

        self._positive_epoch(at_epoch_ms)
        desired = self._desired(operation, payload)
        before = self.readback()
        if self._matches(before, desired):
            return {
                "protocol": SYSTEM_RECEIPT_PROTOCOL,
                "operation": operation,
                "status": "noop",
                "applied": False,
                "at_epoch_ms": at_epoch_ms,
                "before": before,
                "after": before,
                "postconditions": {"passed": True, "expected": dict(desired)},
            }

        self._set(operation, payload)
        deadline = self._monotonic() + self.postcondition_timeout_s
        last = before
        while True:
            last = self.readback()
            if self._matches(last, desired):
                return {
                    "protocol": SYSTEM_RECEIPT_PROTOCOL,
                    "operation": operation,
                    "status": "applied",
                    "applied": True,
                    "at_epoch_ms": at_epoch_ms,
                    "before": before,
                    "after": last,
                    "postconditions": {"passed": True, "expected": dict(desired)},
                }
            if self._monotonic() >= deadline:
                receipt = {
                    "protocol": SYSTEM_RECEIPT_PROTOCOL,
                    "operation": operation,
                    "status": "postcondition_failed",
                    "applied": True,
                    "at_epoch_ms": at_epoch_ms,
                    "before": before,
                    "after": last,
                    "postconditions": {
                        "passed": False,
                        "expected": dict(desired),
                    },
                }
                raise SystemPostconditionError(
                    f"timed out waiting for {operation} canonical readback", receipt
                )
            if self.poll_interval_s:
                self._sleep(self.poll_interval_s)


__all__ = [
    "SYSTEM_RECEIPT_PROTOCOL",
    "SystemBackend",
    "SystemBackendError",
    "SystemPostconditionError",
]
