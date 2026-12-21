from __future__ import annotations

import re
from typing import Any, Callable, Sequence

from .dynamic_world import WorldExecutionError


_TIMEZONE_RE = re.compile(r"^[A-Za-z0-9._+-]+(?:/[A-Za-z0-9._+-]+)*$")
AndroidInvoke = Callable[[Sequence[str]], str]


def validate_android_timezone(timezone: str | None) -> None:
    if timezone is not None and not _TIMEZONE_RE.fullmatch(timezone):
        raise ValueError("timezone contains unsupported characters")


def synchronize_android_framework_time(
    invoke: AndroidInvoke,
    *,
    timezone: str | None,
    synchronize_clock: bool,
    scenario_time_ms: int,
) -> dict[str, Any]:
    """Set and read back the Android time surfaces declared by an episode."""

    validate_android_timezone(timezone)
    if scenario_time_ms <= 0:
        raise ValueError("scenario_time_ms must be positive")
    framework_state: dict[str, Any] = {}
    if timezone is not None:
        invoke(("shell", "settings", "put", "global", "auto_time_zone", "0"))
        invoke(("shell", "cmd", "alarm", "set-timezone", timezone))
        actual_timezone = invoke(("shell", "getprop", "persist.sys.timezone")).strip()
        if actual_timezone != timezone:
            raise WorldExecutionError(
                f"Android timezone reset failed: {actual_timezone!r} != {timezone!r}"
            )
        framework_state["android.system.timezone"] = actual_timezone
    if synchronize_clock:
        invoke(("shell", "settings", "put", "global", "auto_time", "0"))
        invoke(("shell", "cmd", "alarm", "set-time", str(scenario_time_ms)))
        raw_seconds = invoke(("shell", "date", "+%s")).strip()
        try:
            observed_ms = int(raw_seconds) * 1000
        except ValueError as exc:
            raise WorldExecutionError(
                f"Android framework clock readback is malformed: {raw_seconds!r}"
            ) from exc
        if abs(observed_ms - scenario_time_ms) > 5_000:
            raise WorldExecutionError(
                f"Android framework clock reset failed: {observed_ms} != {scenario_time_ms}"
            )
        framework_state["android.system.wall_clock"] = {
            "requested_epoch_ms": scenario_time_ms,
            "observed_epoch_ms": observed_ms,
            "max_skew_ms": 5_000,
        }
    return framework_state
