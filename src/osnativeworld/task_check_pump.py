from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Any, Callable, Mapping

from .core.intent_store import IntentStore
from .core.serde import digest
from .core.types import ActivationEvent, TaskCheck


Clock = Callable[[], int]


@dataclass
class TaskCheckPump:
    """Turn one due durable task check into one ordinary Core event.

    The check row and event are settled atomically by ``IntentStore``.  The
    pump owns no timer history and is therefore safe to reconstruct after a
    host restart.  Paused and closed tasks are excluded by the store query.
    """

    store: IntentStore
    clock: Clock | None = None
    ready: Callable[[], bool] | None = None

    def process_once(self) -> Mapping[str, Any] | None:
        if self.ready is not None and not self.ready():
            return None
        now = int(self.clock() if self.clock is not None else self.store._clock())
        due = self.store.list_due_task_checks(now, limit=1)
        if not due:
            return None
        check = due[0]
        event = ActivationEvent(
            event_id="event_task_check_" + digest({"check_id": check.check_id})[:40],
            event_type="time_trigger",
            source="core.task_check_scheduler",
            # Use the durable deadline, not this pump's wall-clock sample.  Two
            # host processes can observe the same due row before either wins
            # the store CAS; a deterministic event payload makes the losing
            # retry idempotent instead of conflicting on ``occurred_at``.
            occurred_at=check.due_at,
            fields={
                "task_check_id": check.check_id,
                "intent_id": check.intent_id,
                "reason": check.reason,
            },
            visible_to_agent=True,
        )
        fired, persisted_event = self.store.fire_task_check(
            check.check_id,
            event,
            intent_id=check.intent_id,
            current_time=now,
        )
        return {
            "check": _public_check(fired),
            "event": asdict(persisted_event),
        }


def _public_check(check: TaskCheck) -> dict[str, Any]:
    return asdict(check)
