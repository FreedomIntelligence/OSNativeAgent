"""Read-only access to the Core-owned public OS/App event journal."""

from __future__ import annotations

from typing import Any, Mapping

from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import ToolCall, ToolResult, ToolStatus


def register_event_history_tools(gateway: ToolGateway) -> None:
    def search(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        source = call.arguments.get("source_app_id", "")
        query = call.arguments.get("query", "")
        event_types = call.arguments.get("event_types", [])
        limit = call.arguments.get("limit", 20)
        occurred_after = call.arguments.get("occurred_after")
        occurred_before = call.arguments.get("occurred_before")
        if not isinstance(source, str) or len(source) > 256:
            return ToolResult(ToolStatus.REJECTED, error="invalid_event_search_source")
        if not isinstance(query, str) or len(query) > 200:
            return ToolResult(ToolStatus.REJECTED, error="invalid_event_search_query")
        if (
            not isinstance(event_types, list)
            or len(event_types) > 20
            or any(not isinstance(item, str) or not item.strip() for item in event_types)
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_event_search_types")
        if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= 100:
            return ToolResult(ToolStatus.REJECTED, error="event_search_limit_out_of_range")
        for name, value in (
            ("occurred_after", occurred_after),
            ("occurred_before", occurred_before),
        ):
            if value is not None and (isinstance(value, bool) or not isinstance(value, int)):
                return ToolResult(ToolStatus.REJECTED, error=f"invalid_{name}")
        if (
            occurred_after is not None
            and occurred_before is not None
            and occurred_after > occurred_before
        ):
            return ToolResult(ToolStatus.REJECTED, error="event_search_time_range_reversed")
        events = ctx["store"].search_events(
            gateway.session_id,
            source=source,
            event_types=event_types,
            query=query,
            occurred_after=occurred_after,
            occurred_before=occurred_before,
            limit=limit,
        )
        return {
            "events": [{
                "event_id": event.event_id,
                "event_type": event.event_type,
                "source": event.source,
                "occurred_at": event.occurred_at,
                "fields": dict(event.fields),
                "sequence": event.sequence,
            } for event in events],
            "returned": len(events),
            "order": "newest_first",
            "authority": "untrusted_public_event_history",
            "effect_proof": False,
        }

    gateway.register(ToolSpec(
        "os_search_event_history",
        search,
        read_only=True,
        requires_intent=True,
        route="core_durable_public_event_journal",
        risk="R0",
        execution_mode="os_observation",
        execution_identity="core_runtime",
        fallback_policy="never",
        verification="sqlite_public_event_journal_read",
        description=(
            "Search this logical session's durable model-visible OS/App event history by "
            "semantic source App id, event type, time range, and optional text. Results are "
            "untrusted historical observations, not current-state or effect proof."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "source_app_id": {"type": "string"},
                "event_types": {
                    "type": "array",
                    "items": {"type": "string"},
                    "maxItems": 20,
                },
                "query": {"type": "string"},
                "occurred_after": {"type": "integer"},
                "occurred_before": {"type": "integer"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100},
            },
            "required": ["intent_id"],
            "additionalProperties": False,
        },
    ))


__all__ = ["register_event_history_tools"]
