from __future__ import annotations

from typing import Any, Mapping

from osnativeworld.core.intent_store import IntentStore
from osnativeworld.core.types import ToolCall, ToolResult, ToolStatus


class FakeWorld:
    """Small deterministic stand-in for Android/App state in protocol tests."""

    def __init__(self, store: IntentStore, session_id: str):
        self.store = store
        self.session_id = session_id

    def get_resource(self, call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        resource = self.store.get_resource(call.resource_ref or "")
        return {"resource_ref": resource.resource_ref, "resource_version": resource.version, **resource.state}

    def cancel_resource(self, call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        resource = self.store.get_resource(call.resource_ref or "")
        if resource.state.get("status") == "cancelled":
            return {"already_cancelled": True, "resource_version": resource.version}
        new_state = dict(resource.state)
        new_state["status"] = "cancelled"
        updated = self.store.update_resource(resource.resource_ref, expected_version=call.expected_version or 0,
                                             state=new_state)
        return {"resource_ref": updated.resource_ref, "resource_version": updated.version, **updated.state}

    def notify(self, call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        return {"text": str(call.arguments.get("text", ""))}
