"""Connector measurements supplied by the World, independent of Agent actions."""
from __future__ import annotations

from copy import deepcopy
from collections.abc import Mapping


def prepare_wearable_sync(value: Mapping, measured_at: int) -> dict:
    """Expand the documented v1 fixture profile at reset, never during sync.

    New environments provide the actual measurements. Old count-only fixtures
    retain their three predefined samples; larger unspecified queues are errors.
    No task IDs, answers, scoring rules or Agent outputs are consulted.
    """
    if type(measured_at) is not int or measured_at <= 0:
        raise ValueError("reset measurement time must be a positive integer")
    sync = deepcopy(dict(value))
    count = sync.get("pending_readings_count", 0)
    if type(count) is not int or count < 0:
        raise ValueError("pending_readings_count must be a nonnegative integer")
    if "pending_readings" not in sync:
        profile = (("heart_rate", 72, "bpm"), ("steps", 6240, "steps"), ("sleep", 7.1, "hours"))
        if count > len(profile):
            raise ValueError("supply pending_readings content for queues larger than the v1 three-sample fixture")
        sync["pending_readings"] = [
            {"source_id": f"fixture-v1-{measured_at}-{index}", "type": kind,
             "value": {"value": reading}, "unit": unit, "measured_at": measured_at}
            for index, (kind, reading, unit) in enumerate(profile[:count])
        ]
    rows = sync["pending_readings"]
    if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
        raise ValueError("pending_readings must be an array of measurements")
    if "pending_readings_count" in value and count != len(rows):
        raise ValueError("pending_readings_count must match pending_readings")
    ids = set()
    for row in rows:
        source_id = row.get("source_id")
        if not isinstance(source_id, str) or not source_id.strip() or len(source_id) > 200 or source_id in ids:
            raise ValueError("pending readings require unique source_id values")
        ids.add(source_id)
        if not isinstance(row.get("type"), str) or not row["type"].strip() or row.get("value") is None or row["value"] == {}:
            raise ValueError("pending readings require type and value")
        if type(row.get("measured_at")) is not int or not 0 < row["measured_at"] <= measured_at:
            raise ValueError("measurement time must be positive and no later than reset")
    sync["pending_readings_count"] = len(rows)
    return sync
