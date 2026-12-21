from __future__ import annotations

import json
import threading
import time
from dataclasses import asdict
from typing import Any, Iterable

from .serde import canonical_json


class Trace:
    """Small append-only normalized trace; raw runtime logs stay separate."""

    def __init__(self, run_id: str, activation_id: str):
        self.run_id = run_id
        self.activation_id = activation_id
        self._events: list[dict[str, Any]] = []
        self._lock = threading.Lock()

    def append(self, event_type: str, **fields: Any) -> dict[str, Any]:
        event = {"type": event_type, "run_id": self.run_id, "activation_id": self.activation_id,
                 "at": int(time.time() * 1000), **fields}
        with self._lock:
            self._events.append(event)
        return event

    @property
    def events(self) -> tuple[dict[str, Any], ...]:
        with self._lock:
            return tuple(self._events)

    def to_jsonl(self) -> str:
        return "\n".join(canonical_json(e) for e in self.events)
