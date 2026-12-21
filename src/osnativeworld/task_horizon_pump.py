from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Callable, Mapping

from .core.intent_store import IntentStore
from .core.types import IntentLifecycle


Clock = Callable[[], int]


@dataclass
class TaskHorizonPump:
    """Close one elapsed delegated task through the trusted lifecycle CAS."""

    store: IntentStore
    clock: Clock | None = None
    ready: Callable[[], bool] | None = None

    def process_once(self) -> Mapping[str, object] | None:
        if self.ready is not None and not self.ready():
            return None
        now = int(self.clock() if self.clock is not None else self.store._clock())
        due = self.store.list_expired_tasks(now, limit=1)
        if not due:
            return None
        task = due[0]
        closed = self.store.transition_task(
            task.intent_id,
            session_id=self._session_id(task.intent_id),
            expected_lifecycle=task.lifecycle,
            expected_directive_version=task.directive_version,
            lifecycle=IntentLifecycle.CLOSED,
            closure_reason="expired",
        )
        return {
            "task": asdict(closed),
            "expired_at": now,
        }

    def _session_id(self, intent_id: str) -> str:
        row = self.store._db.execute(
            "SELECT session_id FROM intents WHERE intent_id=?",
            (intent_id,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown intent: {intent_id}")
        return str(row["session_id"])
