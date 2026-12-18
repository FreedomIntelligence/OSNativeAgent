from __future__ import annotations

import json
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping


SCENARIO_CLOCK_PROTOCOL = "osnativeworld.scenario_clock.v1"


def scenario_clock_payload(
    current_time_ms: int,
    *,
    timezone_id: str = "UTC",
) -> dict[str, Any]:
    if (
        isinstance(current_time_ms, bool)
        or not isinstance(current_time_ms, int)
        or current_time_ms < 0
    ):
        raise ValueError("scenario_clock_time_must_be_a_non_negative_integer")
    if timezone_id != "UTC":
        raise ValueError("scenario_clock_timezone_must_be_UTC")
    rendered = datetime.fromtimestamp(
        current_time_ms / 1_000,
        tz=timezone.utc,
    ).isoformat().replace("+00:00", "Z")
    return {
        "protocol": SCENARIO_CLOCK_PROTOCOL,
        "clock_kind": "scenario_logical_time",
        "current_time_ms": current_time_ms,
        "current_time_iso": rendered,
        "timezone_id": timezone_id,
    }


def write_scenario_clock(
    path: str | Path,
    current_time_ms: int,
    *,
    timezone_id: str = "UTC",
) -> dict[str, Any]:
    target = Path(path)
    payload = scenario_clock_payload(
        current_time_ms,
        timezone_id=timezone_id,
    )
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_name(f".{target.name}.tmp")
    temporary.write_text(
        json.dumps(payload, ensure_ascii=False, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    temporary.replace(target)
    return payload


def read_scenario_clock(path: str | Path) -> dict[str, Any]:
    source = Path(path)
    try:
        raw = json.loads(source.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise RuntimeError("scenario_clock_unavailable") from exc
    if not isinstance(raw, Mapping):
        raise RuntimeError("scenario_clock_must_be_an_object")
    if raw.get("protocol") != SCENARIO_CLOCK_PROTOCOL:
        raise RuntimeError("scenario_clock_protocol_mismatch")
    current_time_ms = raw.get("current_time_ms")
    timezone_id = raw.get("timezone_id")
    try:
        expected = scenario_clock_payload(
            current_time_ms,
            timezone_id=str(timezone_id),
        )
    except (TypeError, ValueError) as exc:
        raise RuntimeError("scenario_clock_payload_invalid") from exc
    if dict(raw) != expected:
        raise RuntimeError("scenario_clock_payload_mismatch")
    return expected
