from __future__ import annotations

from dataclasses import dataclass

from .intent_store import IntentStore
from .types import OperationReceipt, ToolStatus


@dataclass
class EffectLedger:
    """Read/reconciliation facade over durable operation receipts."""

    store: IntentStore
    session_id: str

    def all(self) -> tuple[OperationReceipt, ...]:
        return tuple(self.store.list_operations(self.session_id))

    def committed(self) -> tuple[OperationReceipt, ...]:
        return tuple(r for r in self.all() if r.status == ToolStatus.SUCCEEDED)

    def by_unique_key(self, unique_key: str) -> OperationReceipt | None:
        return self.store.get_operation_by_unique_key(self.session_id, unique_key)

    def unknown_outcomes(self) -> tuple[OperationReceipt, ...]:
        return tuple(r for r in self.all() if r.status == ToolStatus.UNKNOWN_OUTCOME)
