"""Frozen, Event-DAG-independent polling schedules for GUI baselines."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Any, Mapping, Sequence

from .scenario_v2 import ScenarioV2


POLL_SCHEDULE_PROTOCOL = "osnativeworld.benchmark.fixed_poll_schedule.v1"
DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH = (
    Path(__file__).with_name("poll_schedules")
    / "travel_day_six_tasks_fixed_30m_calibration_v1.json"
)
DEFAULT_CONTINUOUS_POLL_SCHEDULE_PATH = (
    Path(__file__).with_name("poll_schedules") / "continuous_60s_phase30s_v1.json"
)
_IDENTIFIER = re.compile(r"^[a-z][a-z0-9_]{2,95}$")


class PollScheduleError(ValueError):
    """A polling artifact is malformed or incompatible with a Scenario."""


def _unique_json_object(pairs: Sequence[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise PollScheduleError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def _mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise PollScheduleError(f"{label} must be an object")
    return value


def _only(raw: Mapping[str, Any], allowed: set[str], label: str) -> None:
    unknown = set(raw) - allowed
    if unknown:
        raise PollScheduleError(f"{label} has unknown fields: {sorted(unknown)}")


@dataclass(frozen=True)
class PollOpportunity:
    poll_id: str
    offset_minutes: int | float
    at_ms: int
    at: str


@dataclass(frozen=True)
class FixedPollSchedule:
    """A public sequence of offsets fixed without reading Scenario events."""

    schedule_id: str
    status: str
    offset_minutes: tuple[int, ...] = ()
    interval_seconds: int | None = None
    phase_seconds: int = 30

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> "FixedPollSchedule":
        _only(
            raw,
            {"protocol", "schedule_id", "status", "offset_minutes", "interval_seconds", "phase_seconds"},
            "poll_schedule",
        )
        if raw.get("protocol") != POLL_SCHEDULE_PROTOCOL:
            raise PollScheduleError(
                f"protocol must be {POLL_SCHEDULE_PROTOCOL}"
            )
        schedule_id = str(raw.get("schedule_id", "")).strip()
        if _IDENTIFIER.fullmatch(schedule_id) is None:
            raise PollScheduleError("schedule_id is invalid")
        status = str(raw.get("status", "")).strip()
        if status not in {"calibration", "candidate", "frozen"}:
            raise PollScheduleError("status is unsupported")
        if "interval_seconds" in raw:
            interval = raw["interval_seconds"]
            phase = raw.get("phase_seconds", 30)
            if "offset_minutes" in raw or type(interval) is not int or not 1 <= interval <= 86400:
                raise PollScheduleError("periodic schedule requires interval_seconds in [1, 86400] and no offsets")
            if type(phase) is not int or not 0 < phase <= interval:
                raise PollScheduleError("phase_seconds must be in (0, interval_seconds]")
            return cls(schedule_id, status, interval_seconds=interval, phase_seconds=phase)
        if "phase_seconds" in raw:
            raise PollScheduleError("phase_seconds requires interval_seconds")
        values = raw.get("offset_minutes")
        if not isinstance(values, list) or not values:
            raise PollScheduleError("offset_minutes must be a non-empty array")
        offsets: list[int] = []
        for index, value in enumerate(values):
            if (
                isinstance(value, bool)
                or not isinstance(value, int)
                or not 1 <= value <= 7 * 24 * 60
            ):
                raise PollScheduleError(
                    f"offset_minutes[{index}] must be an integer in [1, 10080]"
                )
            offsets.append(value)
        if offsets != sorted(set(offsets)):
            raise PollScheduleError(
                "offset_minutes must be strictly increasing and unique"
            )
        return cls(
            schedule_id=schedule_id,
            status=status,
            offset_minutes=tuple(offsets),
        )

    def opportunities(self, scenario: ScenarioV2) -> tuple[PollOpportunity, ...]:
        parsed_start = datetime.fromisoformat(scenario.start_at)
        timezone = parsed_start.tzinfo
        if timezone is None:
            raise PollScheduleError("Scenario start time must have a timezone")
        if self.interval_seconds is not None:
            # Only the declared run horizon determines when to stop. Cadence and
            # phase never inspect event types, payloads, task edges or predicates.
            end_seconds = (scenario.timeline[-1].at_ms - scenario.start_at_ms) // 1000
            offsets = tuple(range(self.phase_seconds, end_seconds + self.interval_seconds + 1, self.interval_seconds))
        else:
            offsets = tuple(offset * 60 for offset in self.offset_minutes)
        return tuple(
            PollOpportunity(
                poll_id=f"{self.schedule_id}_p{index:03d}",
                offset_minutes=offset / 60,
                at_ms=scenario.start_at_ms + offset * 1000,
                at=datetime.fromtimestamp(
                    (scenario.start_at_ms + offset * 1000) / 1_000,
                    tz=timezone,
                ).isoformat(),
            )
            for index, offset in enumerate(offsets, start=1)
        )

    def validate_for(self, scenario: ScenarioV2) -> tuple[PollOpportunity, ...]:
        opportunities = self.opportunities(scenario)
        node_times = {node.at_ms for node in scenario.timeline}
        collisions = [item.poll_id for item in opportunities if item.at_ms in node_times]
        if collisions:
            raise PollScheduleError(
                "poll opportunities must not coincide with Scenario nodes: "
                f"{collisions}"
            )
        if opportunities[-1].at_ms < scenario.timeline[-1].at_ms:
            raise PollScheduleError(
                "poll schedule must include an opportunity after the final Scenario node"
            )
        return opportunities

    def validate_stage_coverage(self, scenario: ScenarioV2) -> tuple[PollOpportunity, ...]:
        """Reject unobservable stage scores before any paid activation or reset.

        Current milestones grade state at each World stage. A public poll must
        therefore fit after injection and before the next scripted boundary.
        A later user request cannot retroactively supply an earlier opportunity.
        This is a conservative admission check, not an event-driven scheduler.
        """
        opportunities = self.validate_for(scenario)
        gaps = []
        for index, node in enumerate(scenario.timeline):
            if node.kind != "world_event":
                continue
            boundary = scenario.timeline[index + 1].at_ms if index + 1 < len(scenario.timeline) else opportunities[-1].at_ms + 1
            if not any(node.at_ms < poll.at_ms < boundary for poll in opportunities):
                gaps.append(node.node_id)
        if gaps:
            raise PollScheduleError("no GUI observation before the next stage; choose a public schedule with sufficient coverage: " + ", ".join(gaps))
        return opportunities


def load_poll_schedule(path: str | Path) -> FixedPollSchedule:
    source = Path(path)
    try:
        raw = json.loads(
            source.read_text(encoding="utf-8"),
            object_pairs_hook=_unique_json_object,
        )
    except (OSError, json.JSONDecodeError) as exc:
        raise PollScheduleError(f"cannot load poll schedule: {exc}") from exc
    return FixedPollSchedule.from_mapping(_mapping(raw, "poll_schedule"))


__all__ = [
    "DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH",
    "DEFAULT_CONTINUOUS_POLL_SCHEDULE_PATH",
    "POLL_SCHEDULE_PROTOCOL",
    "FixedPollSchedule",
    "PollOpportunity",
    "PollScheduleError",
    "load_poll_schedule",
]
