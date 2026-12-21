"""Agent-owned one-shot phone reviews; no scenario or evaluator input."""
from __future__ import annotations

import copy
from datetime import datetime, timezone
import json
import math
from pathlib import Path
from typing import Any, Callable, Mapping
import uuid

from .experiment import write_json_atomic

POLL_TOOL_NAMES = frozenset({"poll_schedule", "poll_list", "poll_cancel"})
POLLING_PROTOCOL = "osnativeworld.agent_scheduled_polling.v1"
POLLING_GUIDANCE = (
    "You control future reviews using poll_schedule, poll_list and poll_cancel. "
    "Each scheduled review fires once; after checking, decide whether to schedule another. "
    "Waiting consumes no model calls. For ordinary background tracking prefer an initial "
    "review after 60 minutes or longer. If a review finds no relevant change, lengthen "
    "the next interval, usually to 120 minutes or longer; use a still longer interval "
    "when the information is known to refresh less often. These are recommendations, "
    "not hard minimums: a concrete user requirement or imminent known deadline may "
    "justify an earlier review. Never postpone needed work past a known deadline. "
    "Avoid second-by-second or minute-by-minute reviews without such a reason. "
    "Combine related checks where useful. Cancel or replace obsolete reviews after a "
    "revision, completion or withdrawal. Do not keep reviewing closed tasks. "
    "A review is only a timer, not evidence that anything changed; verify current facts "
    "through GUI. Before yielding, register any needed future review. No automatic "
    "periodic review or notification-triggered activation will be added for you. "
    "New user messages can independently reactivate this same conversation."
)


def poll_tool_schemas() -> list[dict[str, Any]]:
    specs = (
        ("poll_schedule", "Schedule ONE future GUI review. Supply at (ISO8601 with timezone) "
         "OR after_minutes, plus your own note. Optionally replace an existing poll_id.", {
             "at": {"type": "string"}, "after_minutes": {"type": "number", "exclusiveMinimum": 0},
             "note": {"type": "string"}, "replace_id": {"type": "string"},
         }, ["note"]),
        ("poll_list", "Read the current phone time and your pending one-shot reviews.", {}, []),
        ("poll_cancel", "Cancel your pending review by its poll_id.", {
            "poll_id": {"type": "string"},
        }, ["poll_id"]),
    )
    return [{"name": name, "description": description, "input_schema": {
        "type": "object", "properties": properties, "required": required,
        "additionalProperties": False,
    }} for name, description, properties, required in specs]


class AgentPollScheduler:
    def __init__(self, path: Path, *, clock_ms: Callable[[], int], max_pending: int = 32):
        self.path, self.clock_ms, self.max_pending = Path(path), clock_ms, max_pending
        self.records: list[dict[str, Any]] = []
        if self.path.exists():
            saved = json.loads(self.path.read_text())
            if saved.get("protocol") != POLLING_PROTOCOL or not isinstance(saved.get("records"), list):
                raise ValueError("invalid persisted poll schedule")
            self.records = saved["records"]
        self._save()

    def _save(self):
        write_json_atomic(self.path, {"protocol": POLLING_PROTOCOL, "records": self.records})

    def now_ms(self) -> int:
        now = self.clock_ms()
        if type(now) is not int or now <= 0:
            raise ValueError("current Android time is unavailable")
        return now

    def pending(self):
        return sorted((copy.deepcopy(row) for row in self.records if row["status"] == "pending"),
                      key=lambda row: (row["at_ms"], row["poll_id"]))

    def call(self, name: str, arguments: Mapping[str, Any]) -> dict[str, Any]:
        now = self.now_ms()
        current = datetime.fromtimestamp(now / 1000, timezone.utc).isoformat()
        try:
            if not isinstance(arguments, Mapping):
                raise ValueError("arguments must be an object")
            if name == "poll_list":
                if arguments:
                    raise ValueError("poll_list takes no arguments")
                return {"ok": True, "current_time": current, "polls": self.pending()}
            if name == "poll_cancel":
                if set(arguments) != {"poll_id"}:
                    raise ValueError("poll_cancel requires only poll_id")
                found = next((r for r in self.records if r["poll_id"] == arguments["poll_id"]
                              and r["status"] == "pending"), None)
                if found:
                    found.update(status="cancelled", cancelled_at_ms=now)
                    self._save()
                return {"ok": True, "cancelled": found is not None, "current_time": current}
            if name != "poll_schedule" or set(arguments) - {"at", "after_minutes", "note", "replace_id"}:
                raise ValueError("unsupported poll tool or arguments")
            if ("at" in arguments) == ("after_minutes" in arguments):
                raise ValueError("supply exactly one of at or after_minutes")
            note = arguments.get("note")
            if not isinstance(note, str) or not note.strip() or len(note) > 2000:
                raise ValueError("note must contain 1–2000 characters")
            if "at" in arguments:
                dt = datetime.fromisoformat(str(arguments["at"]).replace("Z", "+00:00"))
                if dt.tzinfo is None:
                    raise ValueError("at must include a timezone")
                at_ms = round(dt.timestamp() * 1000)
            else:
                minutes = arguments["after_minutes"]
                if isinstance(minutes, bool) or not isinstance(minutes, (int, float)) or not math.isfinite(minutes):
                    raise ValueError("after_minutes must be a finite positive number")
                at_ms = now + round(minutes * 60_000)
            if at_ms <= now:
                raise ValueError("review must be in the future")
            replacing = None
            if "replace_id" in arguments:
                replacing = next((r for r in self.records if r["poll_id"] == arguments["replace_id"]
                                  and r["status"] == "pending"), None)
                if replacing is None:
                    raise ValueError("replace_id is not a pending review")
            if replacing is None and len(self.pending()) >= self.max_pending:
                raise ValueError("too many pending reviews; cancel or combine existing ones")
            row = {"poll_id": "poll_" + uuid.uuid4().hex[:16], "at_ms": at_ms,
                   "at": datetime.fromtimestamp(at_ms / 1000, timezone.utc).isoformat(),
                   "note": note.strip(), "created_at_ms": now, "status": "pending"}
            if replacing is not None:
                replacing.update(status="replaced", replaced_at_ms=now, replacement_id=row["poll_id"])
            self.records.append(row)
            self._save()
            return {"ok": True, "current_time": current, "review": copy.deepcopy(row),
                    "one_shot": True, "waiting_calls_model": False}
        except (ValueError, TypeError, OverflowError, OSError) as exc:
            return {"ok": False, "error": str(exc), "current_time": current}

    def take_due(self, now_ms: int, *, scheduled_through_ms: int | None = None) -> list[dict[str, Any]]:
        """Consume due reviews once, optionally bounded by the runner's frontier.

        The bound controls which registrations are consumed; fired_at_ms still
        records actual Android time. Existing callers retain unbounded batching.
        """
        cutoff = now_ms if scheduled_through_ms is None else min(now_ms, scheduled_through_ms)
        due = []
        for row in self.records:
            if row["status"] == "pending" and row["at_ms"] <= cutoff:
                row.update(status="fired", fired_at_ms=now_ms)
                due.append(copy.deepcopy(row))
        if due:
            self._save()
        return sorted(due, key=lambda row: (row["at_ms"], row["poll_id"]))
