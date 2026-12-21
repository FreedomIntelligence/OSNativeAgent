from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Iterable

from .intent_store import IntentStore


@dataclass
class IntentStoreEventStream:
    """Restart-safe EventStream over one logical session's durable events.

    An unfiltered cursor is the single consumer for all Core events in that
    session. If another transport consumes a subset independently (for example
    the Android provider stream), callers must declare a persisted type/source
    filter so the same Core event cannot be activated through both paths.
    """

    store: IntentStore
    session_id: str
    cursor_id: str = "default"
    max_events: int = 1
    start_sequence: int = 0
    event_types: Iterable[str] | None = None
    sources: Iterable[str] | None = None

    def __post_init__(self) -> None:
        self.session_id = str(self.session_id).strip()
        self.cursor_id = str(self.cursor_id).strip()
        if not self.session_id:
            raise ValueError("session_id must not be empty")
        if not self.cursor_id:
            raise ValueError("cursor_id must not be empty")
        self.max_events = max(1, min(int(self.max_events), 1000))
        self.start_sequence = int(self.start_sequence)
        self.event_types = (
            (self.event_types,)
            if isinstance(self.event_types, str)
            else tuple(self.event_types or ())
        )
        self.sources = (
            (self.sources,)
            if isinstance(self.sources, str)
            else tuple(self.sources or ())
        )
        self.store.open_event_cursor(
            self.session_id,
            self.cursor_id,
            start_sequence=self.start_sequence,
            event_types=self.event_types,
            sources=self.sources,
        )

    def renew(self) -> dict[str, Any]:
        """Check that the persistent cursor still exists; never recreate it."""

        try:
            cursor = self.store.get_event_cursor(self.session_id, self.cursor_id)
        except KeyError as exc:
            return {"ok": False, "error": str(exc)}
        return {"ok": True, **cursor}

    def drain(
        self,
        *,
        after_sequence: int | None = None,
        max_events: int | None = None,
    ) -> dict[str, Any]:
        limit = self.max_events if max_events is None else min(self.max_events, max(1, int(max_events)))
        try:
            events, cursor, has_more = self.store.drain_event_cursor(
                self.session_id,
                self.cursor_id,
                max_events=limit,
                after_sequence=after_sequence,
            )
        except (KeyError, ValueError) as exc:
            return {"ok": False, "error": str(exc), "events": []}
        public_events = []
        for event in events:
            public_events.append({
                "sequence": event.sequence,
                "event_id": event.event_id,
                "event_type": event.event_type,
                "source": event.source,
                "occurred_at": event.occurred_at,
                # Keep the durable Core payload separate from transport
                # metadata.  The orchestrator can then validate a replay of
                # an already-persisted event without accidentally changing
                # its identity by folding cursor fields into the payload.
                "_core_event_fields": dict(event.fields),
            })
        last_sequence = events[-1].sequence if events else int(cursor["ack_through"])
        return {
            "ok": True,
            "events": public_events,
            "ack_through": int(cursor["ack_through"]),
            "delivered_through": int(cursor["delivered_through"]),
            "next_sequence": last_sequence,
            "has_more": has_more,
        }

    def ack(self, through_sequence: int) -> dict[str, Any]:
        """Advance only through delivered data; invalid ACKs leave state intact."""

        try:
            cursor = self.store.ack_event_cursor(
                self.session_id,
                self.cursor_id,
                int(through_sequence),
            )
        except (KeyError, ValueError) as exc:
            try:
                current = self.store.get_event_cursor(self.session_id, self.cursor_id)
            except KeyError:
                current = {"ack_through": 0, "delivered_through": 0}
            return {"ok": False, "error": str(exc), **current}
        return {"ok": True, **cursor}
