"""Injectable Android transport for the small World control surface."""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Mapping, Protocol, Sequence


class WorldTransportError(RuntimeError):
    """The Android environment could not apply or prove a requested change."""


class WorldTransport(Protocol):
    """The only boundary the controller needs; tests can supply a tiny fake."""

    def reset_baseline(self, seed: str, at_epoch_ms: int | None = None) -> Mapping[str, Any]: ...

    def set_time(self, at_epoch_ms: int) -> Mapping[str, Any]: ...

    def set_location(
        self,
        *,
        latitude: float,
        longitude: float,
        accuracy_m: float,
        at_epoch_ms: int,
    ) -> Mapping[str, Any]: ...

    def read_system(self) -> Mapping[str, Any]: ...


_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_FLOAT = r"[-+]?(?:\d+(?:\.\d*)?|\.\d+)"
_LOCATION_RE = re.compile(
    rf"last location=Location\[(?P<provider>[A-Za-z0-9._-]+)\s+"
    rf"(?P<latitude>{_FLOAT}),(?P<longitude>{_FLOAT})(?P<details>[^\]]*)\]"
)
_ACCURACY_RE = re.compile(rf"\bhAcc=(?P<accuracy>{_FLOAT})")


ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


def _utc_iso(epoch_ms: int) -> str:
    return datetime.fromtimestamp(epoch_ms / 1000, timezone.utc).isoformat().replace(
        "+00:00", "Z"
    )


def parse_location_dumpsys(raw: str) -> dict[str, Any] | None:
    """Extract the most specific last framework fix from ``dumpsys location``.

    LocationManager prints the passive/fused/gps sections in that order on the
    API 37 emulator.  Choosing the last GPS-labelled fix avoids accidentally
    preferring the earlier passive copy while remaining tolerant of sections
    that have no last fix.
    """

    candidates: list[dict[str, Any]] = []
    for match in _LOCATION_RE.finditer(raw):
        latitude = float(match.group("latitude"))
        longitude = float(match.group("longitude"))
        if not (-90 <= latitude <= 90 and -180 <= longitude <= 180):
            continue
        accuracy_match = _ACCURACY_RE.search(match.group("details"))
        candidates.append(
            {
                "provider": match.group("provider"),
                "latitude": latitude,
                "longitude": longitude,
                "accuracy_m": (
                    float(accuracy_match.group("accuracy"))
                    if accuracy_match is not None
                    else None
                ),
            }
        )
    if not candidates:
        return None
    for candidate in reversed(candidates):
        if candidate["provider"] == "gps":
            return candidate
    for candidate in reversed(candidates):
        if candidate["provider"] == "fused":
            return candidate
    return candidates[-1]


class AndroidEmulatorTransport:
    """Direct ADB control of emulator time, GNSS fix, and framework readback.

    API 37 does not publish an emulator-console ``geo fix`` into
    LocationManager until a client has already requested GNSS updates.  That
    would make the World mutation depend on which App happens to be open.  The
    shell-owned GPS test-provider override is therefore used instead: it goes
    through LocationManager, reaches ordinary App listeners even when no App
    primed GNSS, and lets the evaluator set and verify horizontal accuracy.
    This is an emulator control surface, not a private benchmark App or daemon.
    """

    BASELINE_ALIASES = {
        "dynamicworld_13_v1": "dynamicworld_everyday_phone_v1",
        "dynamicworld_everyday_phone_v1": "dynamicworld_everyday_phone_v1",
    }

    def __init__(
        self,
        *,
        serial: str = "emulator-5554",
        adb_path: str | None = None,
        process_runner: ProcessRunner = subprocess.run,
        timeout_s: float = 30.0,
        clock: Callable[[], float] = time.time,
        user_world_path: str | Path | None = None,
    ) -> None:
        if not _SERIAL_RE.fullmatch(serial):
            raise ValueError("invalid Android serial")
        self.serial = serial
        self.adb_path = adb_path or self._resolve_adb_path()
        self._process_runner = process_runner
        self.timeout_s = max(0.1, float(timeout_s))
        self._clock = clock
        self.user_world_path = (
            Path(user_world_path).expanduser().resolve()
            if user_world_path is not None
            else None
        )

    @staticmethod
    def _resolve_adb_path() -> str:
        configured = os.environ.get("OSNATIVEWORLD_ADB")
        if configured:
            return configured
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
        return str(candidate) if candidate is not None and candidate.exists() else "adb"

    def _command(
        self,
        command: Sequence[str],
        *,
        timeout_s: float | None = None,
    ) -> subprocess.CompletedProcess[str]:
        try:
            completed = self._process_runner(
                [str(item) for item in command],
                capture_output=True,
                text=True,
                timeout=timeout_s or self.timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldTransportError(f"Android command could not run: {exc}") from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout or "").strip()[-500:]
            raise WorldTransportError(
                f"Android command exited {completed.returncode}: {detail or 'no diagnostic'}"
            )
        return completed

    def _adb(self, arguments: Sequence[str], *, timeout_s: float | None = None) -> str:
        completed = self._command(
            [self.adb_path, "-s", self.serial, *arguments],
            timeout_s=timeout_s,
        )
        return completed.stdout.strip()

    def _device_ready(self) -> None:
        state = self._adb(("get-state",))
        if state != "device":
            raise WorldTransportError(f"Android device is unavailable: {self.serial}")

    def _read_epoch_ms(self) -> int:
        raw = self._adb(("shell", "date", "+%s%3N")).strip()
        try:
            epoch_ms = int(raw)
        except ValueError as exc:
            raise WorldTransportError(f"Android clock readback is malformed: {raw!r}") from exc
        if epoch_ms <= 0:
            raise WorldTransportError(f"Android clock readback is invalid: {epoch_ms}")
        return epoch_ms

    def set_time(self, at_epoch_ms: int) -> Mapping[str, Any]:
        if isinstance(at_epoch_ms, bool) or not isinstance(at_epoch_ms, int) or at_epoch_ms <= 0:
            raise WorldTransportError("requested Android time must be a positive epoch millisecond")
        self._device_ready()
        before = self._read_epoch_ms()
        # Stock emulators normally grant shell SET_TIME.  A production/locked
        # device may reject this call; _adb preserves that as a typed failure
        # for the controller to report as environment_invalid.
        self._adb(("shell", "settings", "put", "global", "auto_time", "0"))
        advanced = at_epoch_ms > before
        if advanced:
            self._adb(("shell", "cmd", "alarm", "set-time", str(at_epoch_ms)))
        observed = self._read_epoch_ms()
        skew = observed - at_epoch_ms
        # Only RESET may restore an earlier date. During APPLY, inference and
        # GUI work consume real device time; never erase it to fit a scripted
        # node timestamp. Preserve and report lateness instead of hiding it.
        if observed < before or (advanced and abs(skew) > 5_000):
            raise WorldTransportError(
                f"Android time postcondition failed: requested={at_epoch_ms}, observed={observed}"
            )
        return {
            "transport": "adb_android_alarm",
            "before_epoch_ms": before,
            "requested_epoch_ms": at_epoch_ms,
            "observed_epoch_ms": observed,
            "skew_ms": skew,
            "clock_action": "advanced" if advanced else "kept_current_time",
            "monotonic": observed >= before,
            "lateness_ms": max(0, observed - at_epoch_ms),
            "max_skew_ms": 5_000,
            "readback": "android_shell_date",
        }

    def _location_enabled(self) -> bool:
        raw = self._adb(("shell", "cmd", "location", "is-location-enabled")).strip().lower()
        if raw not in {"true", "false"}:
            raise WorldTransportError(f"location enabled readback is malformed: {raw!r}")
        return raw == "true"

    def set_location(
        self,
        *,
        latitude: float,
        longitude: float,
        accuracy_m: float,
        at_epoch_ms: int,
    ) -> Mapping[str, Any]:
        if not all(math.isfinite(value) for value in (latitude, longitude, accuracy_m)):
            raise WorldTransportError("location values must be finite")
        if not (-90 <= latitude <= 90 and -180 <= longitude <= 180):
            raise WorldTransportError("location coordinates are outside WGS84 bounds")
        if accuracy_m <= 0:
            raise WorldTransportError("accuracy_m must be positive")
        self._device_ready()
        enabled_before = self._location_enabled()
        if not enabled_before:
            self._adb(("shell", "cmd", "location", "set-location-enabled", "true"))
        enabled_after = self._location_enabled()
        if not enabled_after:
            raise WorldTransportError("Android location remained disabled after enable request")
        # Fresh API 37 AVDs keep the shell package's MOCK_LOCATION app-op in
        # deny mode.  This bounded evaluator transport owns the location
        # control plane, so provision that exact package/op pair and verify it
        # before installing the shell-owned test-provider override.
        mock_location_appop = self._ensure_mock_location()
        # Re-adding the shell-owned override is idempotent on API 37.  It also
        # makes each injection self-contained if a prior reset restored the
        # real GNSS provider.
        self._adb(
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
        self._adb(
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
        output = self._adb(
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
        )
        return {
            "transport": "android_location_shell_gps_test_provider",
            "coordinate_order": "latitude_longitude",
            "requested": {
                "latitude": latitude,
                "longitude": longitude,
                "accuracy_m": accuracy_m,
                "at_epoch_ms": at_epoch_ms,
            },
            "location_enabled_before": enabled_before,
            "location_enabled_after": enabled_after,
            "control_identity": "com.android.shell",
            "mock_location_appop": mock_location_appop,
            "shell_ack": output,
            "accuracy_semantics": "framework_test_provider_accuracy_and_coordinate_tolerance",
            "setter_directly_controls_accuracy": True,
        }

    def read_system(self) -> Mapping[str, Any]:
        self._device_ready()
        epoch_ms = self._read_epoch_ms()
        enabled = self._location_enabled()
        raw = self._adb(("shell", "dumpsys", "location"), timeout_s=max(45.0, self.timeout_s))
        location = parse_location_dumpsys(raw)
        return {
            "time": {
                "epoch_ms": epoch_ms,
                "iso8601": _utc_iso(epoch_ms),
                "source": "android_shell_date",
            },
            "location_enabled": enabled,
            "location": location if enabled else None,
            "observed_at": _utc_iso(int(self._clock() * 1000)),
            "evidence": {
                "source": "android_framework_dumpsys_location",
                "sha256": hashlib.sha256(raw.encode("utf-8")).hexdigest(),
                "bytes": len(raw.encode("utf-8")),
            },
        }

    def _ensure_mock_location(self) -> str:
        self._adb(("shell", "cmd", "appops", "set", "com.android.shell", "android:mock_location", "allow"))
        result = self._adb(("shell", "cmd", "appops", "get", "com.android.shell", "android:mock_location"))
        if re.search(r"\bMOCK_LOCATION:\s+allow\b", result) is None:
            raise WorldTransportError("Android shell MOCK_LOCATION app-op remained denied after provisioning")
        return result

    def reset_baseline(self, seed: str, at_epoch_ms: int | None = None) -> Mapping[str, Any]:
        expected_id = self.BASELINE_ALIASES.get(seed)
        if expected_id is None:
            raise WorldTransportError(f"unsupported baseline seed: {seed}")
        project_root = Path(__file__).resolve().parents[3]
        baseline_path = project_root / "config" / "dynamicworld_product_baseline_v1.json"
        baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
        baseline_epoch_ms = int(baseline["logical_time_ms"])
        if baseline.get("baseline_id") != expected_id:
            raise WorldTransportError("configured baseline identity does not match requested seed")
        if at_epoch_ms is not None and at_epoch_ms < baseline_epoch_ms:
            raise WorldTransportError(
                "a scene cannot start before the frozen baseline history; "
                f"requested={at_epoch_ms}, baseline={baseline_epoch_ms}"
            )
        script = project_root / "scripts" / "provision_product_baseline.py"
        if not script.exists():
            raise WorldTransportError(f"baseline provisioner is missing: {script}")
        self._device_ready()
        # Restore the emulator's real GPS provider before handing control to
        # the existing baseline provisioner.  add+remove is idempotent whether
        # the provider was real or already overridden by an earlier inject.
        self._ensure_mock_location()
        self._adb(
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
        self._adb(
            (
                "shell",
                "cmd",
                "location",
                "providers",
                "remove-test-provider",
                "gps",
            )
        )
        with tempfile.TemporaryDirectory(prefix="osnativeworld-reset-") as temp_dir:
            output_path = Path(temp_dir) / "receipt.json"
            command = [
                sys.executable,
                str(script),
                "--serial",
                self.serial,
                "--adb",
                self.adb_path,
                "--baseline",
                str(baseline_path),
                "--output",
                str(output_path),
            ]
            if self.user_world_path is not None:
                if not self.user_world_path.is_file():
                    raise WorldTransportError(
                        f"user-world fixture is missing: {self.user_world_path}"
                    )
                command.extend(("--user-world", str(self.user_world_path)))
            completed = self._command(
                command,
                timeout_s=max(600.0, self.timeout_s),
            )
            if not output_path.exists():
                raise WorldTransportError("baseline provisioner returned without a receipt")
            manifest = json.loads(output_path.read_text(encoding="utf-8"))
        if manifest.get("runner") != "complete" or manifest.get("app_count") != 13:
            raise WorldTransportError("baseline receipt did not prove a complete 13-App reset")
        # Restore the same dated product history, then advance the Android
        # clock to a later scene start. Never relabel or shift seeded records.
        scene_time = None
        if at_epoch_ms is not None and at_epoch_ms > baseline_epoch_ms:
            scene_time = dict(self.set_time(at_epoch_ms))
        return {
            "transport": "existing_provision_product_baseline.py",
            "baseline_id": manifest.get("baseline_id"),
            "logical_time_ms": at_epoch_ms if at_epoch_ms is not None else manifest.get("logical_time_ms"),
            "baseline_logical_time_ms": manifest.get("logical_time_ms"),
            "scene_time_advance": scene_time,
            "timezone": manifest.get("timezone"),
            "app_count": manifest.get("app_count"),
            "reset_order": manifest.get("reset_order"),
            "episode_start_policy": manifest.get("episode_start_policy"),
            "navigation_reset_apps": manifest.get("navigation_reset_apps"),
            "world_settings": manifest.get("world_settings"),
            "state_hashes": manifest.get("state_hashes"),
            "fixture_input_hashes": manifest.get("fixture_input_hashes"),
            "installed_apks": manifest.get("installed_apks"),
            "appfunction_readbacks": manifest.get("appfunction_readbacks"),
            "gui_readbacks": manifest.get("gui_readbacks"),
            "provider_barriers": manifest.get("provider_barriers"),
            "framework_state": manifest.get("framework_state"),
            "user_world": manifest.get("user_world"),
            "runner": manifest.get("runner"),
            "stdout_sha256": hashlib.sha256(
                (completed.stdout or "").encode("utf-8")
            ).hexdigest(),
        }


__all__ = [
    "AndroidEmulatorTransport",
    "WorldTransport",
    "WorldTransportError",
    "parse_location_dumpsys",
]
