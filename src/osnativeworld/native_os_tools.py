"""Fixed Android-native observations and actions for the production Agent.

The model never receives a generic privileged setting key, provider method, or
ADB capability. Each write below has a bounded schema, reuses the Core-owned
operation id, and accepts success only after Android returns an identity-checked
before/after receipt. Ordinary reversible actions are directly available under
the active delegation; privacy-, permission-, and danger-sensitive actions use
the Guard's scoped authorization path.
"""

from __future__ import annotations

import hashlib
import json
import re
from datetime import datetime
from typing import Any, Callable, Mapping, Protocol
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import OperationReceipt, ToolCall, ToolResult, ToolStatus


class NativeOSBridge(Protocol):
    def get_state(self, *, timeout_seconds: float = 30.0) -> dict[str, Any]: ...

    def search_contacts(
        self, *, query: str = "", max_results: int = 20,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def query_calendar(
        self, *, start_time: int, end_time: int, text_query: str = "",
        include_cancelled: bool = False, max_results: int = 20,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_audio_volume(
        self, *, operation_id: str, stream: str, level_percent: int,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_ringer_mode(
        self, *, operation_id: str, mode: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_display_brightness(
        self, *, operation_id: str, level_percent: int,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_auto_brightness(
        self, *, operation_id: str, enabled: bool,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_do_not_disturb(
        self, *, operation_id: str, mode: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def clipboard_set(
        self, *, operation_id: str, text: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def clipboard_clear(
        self, *, operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


_FINGERPRINT = re.compile(r"[0-9a-f]{64}")
_RESEARCH_IDENTITY = "trusted_research_instrumentation"


def _bridge_call(
    bridge: NativeOSBridge,
    method_name: str,
    *,
    timeout_seconds: float,
    **kwargs: Any,
) -> Mapping[str, Any]:
    method = getattr(bridge, method_name)
    try:
        result = method(timeout_seconds=timeout_seconds, **kwargs)
    except TypeError as exc:
        if "timeout_seconds" not in str(exc):
            raise
        # Small deterministic test adapters may omit the timeout keyword.  The
        # real Android bridge always accepts and forwards it.
        result = method(**kwargs)
    if not isinstance(result, Mapping):
        raise RuntimeError("invalid_native_action_response")
    return result


def _json_object(result: Mapping[str, Any], field: str) -> dict[str, Any]:
    raw = result.get(field)
    if isinstance(raw, Mapping):
        return dict(raw)
    if not isinstance(raw, str):
        raise RuntimeError(f"invalid_native_action_{field}")
    try:
        decoded = json.loads(raw)
    except (TypeError, ValueError) as exc:
        raise RuntimeError(f"invalid_native_action_{field}") from exc
    if not isinstance(decoded, dict):
        raise RuntimeError(f"invalid_native_action_{field}")
    return decoded


def _native_action_result(
    result: Mapping[str, Any],
    *,
    action: str,
    operation_id: str,
    execution_mode: str = "typed_direct",
    expected_verification: str = "framework_readback",
) -> ToolResult:
    if result.get("ok") is not True:
        error = str(result.get("error") or "native_action_rejected")
        if error.endswith("_outcome_unknown"):
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                data=dict(result),
                error=error,
                retryable=True,
            )
        return ToolResult(ToolStatus.REJECTED, data=dict(result), error=error)

    # A malformed success is uncertain: the Android mutation may have happened,
    # but Core has no trustworthy evidence with which to settle its reservation.
    if str(result.get("operation_key", "")) != operation_id:
        raise RuntimeError("native_action_operation_id_mismatch")
    if str(result.get("action", "")) != action:
        raise RuntimeError("native_action_name_mismatch")
    if result.get("verified") is not True:
        raise RuntimeError("native_action_not_verified")
    if str(result.get("execution_mode", "")) != execution_mode:
        raise RuntimeError("native_action_execution_mode_mismatch")
    if str(result.get("execution_identity", "")) != _RESEARCH_IDENTITY:
        raise RuntimeError("native_action_execution_identity_mismatch")
    verification = str(result.get("verification", "")).strip()
    fingerprint = str(result.get("request_fingerprint", ""))
    timestamp = result.get("timestamp")
    changed = result.get("changed")
    duplicate = result.get("duplicate")
    if verification != expected_verification:
        raise RuntimeError("native_action_verification_mismatch")
    if _FINGERPRINT.fullmatch(fingerprint) is None:
        raise RuntimeError("native_action_invalid_request_fingerprint")
    if isinstance(timestamp, bool) or not isinstance(timestamp, int) or timestamp < 1:
        raise RuntimeError("native_action_invalid_timestamp")
    if not isinstance(changed, bool) or not isinstance(duplicate, bool):
        raise RuntimeError("native_action_invalid_flags")

    before = _json_object(result, "before_json")
    after = _json_object(result, "after_json")
    return ToolResult(
        ToolStatus.SUCCEEDED,
        data={
            "operation_id": operation_id,
            "action": action,
            "before": before,
            "after": after,
            "changed": changed,
            "duplicate": duplicate,
            "verified": True,
            "execution_mode": execution_mode,
            "execution_identity": _RESEARCH_IDENTITY,
            "verification": verification,
            "request_fingerprint": fingerprint,
            "timestamp": timestamp,
        },
    )


def _validated_level(call: ToolCall) -> int | ToolResult:
    value = call.arguments.get("level_percent")
    if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= 100:
        return ToolResult(ToolStatus.REJECTED, error="level_percent_out_of_range")
    return value


def register_native_os_tools(gateway: ToolGateway, bridge: NativeOSBridge) -> None:
    """Register a representative Android OS body with fail-closed receipts."""

    def read_state(ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        result = _bridge_call(
            bridge,
            "get_state",
            timeout_seconds=float(ctx["timeout_seconds"]),
        )
        if result.get("ok") is True:
            return result
        error = str(result.get("error") or "system_state_unavailable")
        status = (
            ToolStatus.REJECTED
            if "permission" in error or "unsupported" in error
            else ToolStatus.TEMPORARY_ERROR
        )
        return ToolResult(
            status,
            data=dict(result),
            error=error,
            retryable=status == ToolStatus.TEMPORARY_ERROR,
        )

    def audio_state(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = read_state(ctx)
        if isinstance(state, ToolResult):
            return state
        fields = (
            "observed_at",
            "audio_media_volume_percent",
            "audio_ring_volume_percent",
            "audio_alarm_volume_percent",
            "audio_notification_volume_percent",
            "ringer_mode",
        )
        return {field: state[field] for field in fields if field in state}

    def display_state(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = read_state(ctx)
        if isinstance(state, ToolResult):
            return state
        fields = (
            "observed_at",
            "display_brightness_percent",
            "display_brightness_mode",
            "write_settings_allowed",
        )
        return {field: state[field] for field in fields if field in state}

    def dnd_state(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = read_state(ctx)
        if isinstance(state, ToolResult):
            return state
        fields = (
            "observed_at",
            "focus_active",
            "focus_profile",
            "interruption_filter",
            "notification_policy_access",
        )
        return {field: state[field] for field in fields if field in state}

    def contacts_search(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        query = call.arguments.get("query", "")
        max_results = call.arguments.get("max_results", 20)
        if not isinstance(query, str) or len(query) > 200:
            return ToolResult(ToolStatus.REJECTED, error="invalid_contact_query")
        if (
            isinstance(max_results, bool)
            or not isinstance(max_results, int)
            or not 1 <= max_results <= 50
        ):
            return ToolResult(ToolStatus.REJECTED, error="max_results_out_of_range")
        result = _bridge_call(
            bridge,
            "search_contacts",
            query=query,
            max_results=max_results,
            timeout_seconds=float(ctx["timeout_seconds"]),
        )
        if result.get("ok") is not True:
            error = str(result.get("error") or "contacts_query_unavailable")
            status = (
                ToolStatus.REJECTED
                if "permission" in error or error.startswith("invalid_")
                else ToolStatus.TEMPORARY_ERROR
            )
            return ToolResult(
                status,
                data=dict(result),
                error=error,
                retryable=status == ToolStatus.TEMPORARY_ERROR,
            )
        contacts = result.get("contacts")
        if not isinstance(contacts, list) or any(
            not isinstance(item, Mapping) for item in contacts
        ):
            raise RuntimeError("invalid_contacts_response")
        projected: list[dict[str, Any]] = []
        redactions: list[str] = []
        phone_hashes: dict[str, str] = {}
        for raw in contacts:
            contact_ref = str(raw.get("contact_ref", "")).strip()
            display_name = str(raw.get("display_name", "")).strip()
            phone_number = str(raw.get("phone_number", "")).strip()
            phone_label = str(raw.get("phone_label", "")).strip()
            if not contact_ref.startswith("contact_") or not display_name or not phone_number:
                raise RuntimeError("invalid_contacts_response")
            projected.append({
                "contact_ref": contact_ref,
                "display_name": display_name,
                "phone_number": phone_number,
                "phone_label": phone_label,
                "source": "android_contacts_contract",
            })
            redactions.append(phone_number)
            phone_hashes[contact_ref] = hashlib.sha256(
                phone_number.encode("utf-8")
            ).hexdigest()
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data={
                "query": query,
                "result_count": len(projected),
                "contacts": projected,
                "permission": "android.permission.READ_CONTACTS",
                "verification": "android_contacts_contract_query",
            },
            receipt_data={
                "query_sha256": hashlib.sha256(
                    query.encode("utf-8")
                ).hexdigest(),
                "result_count": len(projected),
                "contact_refs": [item["contact_ref"] for item in projected],
                "phone_sha256": phone_hashes,
                "raw_phone_values_persisted": False,
            },
            trace_redactions=tuple(redactions),
        )

    def calendar_query(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        start_time = call.arguments.get("start_time")
        end_time = call.arguments.get("end_time")
        text_query = call.arguments.get("text_query", "")
        include_cancelled = call.arguments.get("include_cancelled", False)
        max_results = call.arguments.get("max_results", 20)
        if (
            isinstance(start_time, bool)
            or not isinstance(start_time, int)
            or start_time < 0
            or isinstance(end_time, bool)
            or not isinstance(end_time, int)
            or end_time <= start_time
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_calendar_time_range")
        if end_time - start_time > 370 * 24 * 60 * 60 * 1_000:
            return ToolResult(ToolStatus.REJECTED, error="calendar_query_window_too_large")
        if not isinstance(text_query, str) or len(text_query) > 200:
            return ToolResult(ToolStatus.REJECTED, error="invalid_calendar_text_query")
        if not isinstance(include_cancelled, bool):
            return ToolResult(ToolStatus.REJECTED, error="include_cancelled_must_be_boolean")
        if (
            isinstance(max_results, bool)
            or not isinstance(max_results, int)
            or not 1 <= max_results <= 50
        ):
            return ToolResult(ToolStatus.REJECTED, error="max_results_out_of_range")
        result = _bridge_call(
            bridge,
            "query_calendar",
            start_time=start_time,
            end_time=end_time,
            text_query=text_query,
            include_cancelled=include_cancelled,
            max_results=max_results,
            timeout_seconds=float(ctx["timeout_seconds"]),
        )
        if result.get("ok") is not True:
            error = str(result.get("error") or "calendar_query_unavailable")
            status = (
                ToolStatus.REJECTED
                if "permission" in error or error.startswith("invalid_")
                else ToolStatus.TEMPORARY_ERROR
            )
            return ToolResult(
                status,
                data=dict(result),
                error=error,
                retryable=status == ToolStatus.TEMPORARY_ERROR,
            )
        events = result.get("events")
        if not isinstance(events, list) or any(
            not isinstance(item, Mapping) for item in events
        ):
            raise RuntimeError("invalid_calendar_events_response")
        timezone_id = str(result.get("timezone_id", "")).strip()
        try:
            calendar_timezone = ZoneInfo(timezone_id)
        except (ValueError, ZoneInfoNotFoundError) as exc:
            raise RuntimeError("invalid_calendar_timezone_response") from exc

        def rfc3339(timestamp_ms: int) -> str:
            timespec = "seconds" if timestamp_ms % 1_000 == 0 else "milliseconds"
            value = datetime.fromtimestamp(
                timestamp_ms / 1_000,
                tz=calendar_timezone,
            ).isoformat(timespec=timespec)
            return value[:-6] + "Z" if value.endswith("+00:00") else value

        projected: list[dict[str, Any]] = []
        for raw in events:
            event_ref = str(raw.get("calendar_event_ref", "")).strip()
            instance_ref = str(raw.get("calendar_instance_ref", "")).strip()
            title = str(raw.get("title", "")).strip()
            begins = raw.get("start_time")
            ends = raw.get("end_time")
            if (
                not event_ref.startswith("calendar_event_")
                or not instance_ref.startswith("calendar_instance_")
                or not title
                or isinstance(begins, bool)
                or not isinstance(begins, int)
                or isinstance(ends, bool)
                or not isinstance(ends, int)
                or ends <= begins
            ):
                raise RuntimeError("invalid_calendar_events_response")
            projected.append({
                "calendar_event_ref": event_ref,
                "calendar_instance_ref": instance_ref,
                "title": title,
                "start_time": begins,
                "end_time": ends,
                "start_time_iso": rfc3339(begins),
                "end_time_iso": rfc3339(ends),
                "all_day": bool(raw.get("all_day", False)),
                "location": str(raw.get("location", "")),
                "availability": str(raw.get("availability", "unknown")),
                "status": str(raw.get("status", "unknown")),
                "calendar_name": str(raw.get("calendar_name", "")),
                "source": "android_calendar_contract",
            })
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data={
                "query_start_time": start_time,
                "query_end_time": end_time,
                "query_start_time_iso": rfc3339(start_time),
                "query_end_time_iso": rfc3339(end_time),
                "timezone_id": timezone_id,
                "result_count": len(projected),
                "truncated": bool(result.get("truncated", False)),
                "events": projected,
                "permission": "android.permission.READ_CALENDAR",
                "verification": "android_calendar_contract_query",
            },
            receipt_data={
                "query_sha256": hashlib.sha256(
                    json.dumps(
                        {
                            "start_time": start_time,
                            "end_time": end_time,
                            "text_query": text_query,
                            "include_cancelled": include_cancelled,
                        },
                        ensure_ascii=False,
                        sort_keys=True,
                    ).encode("utf-8")
                ).hexdigest(),
                "result_count": len(projected),
                "calendar_event_refs": [
                    item["calendar_event_ref"] for item in projected
                ],
            },
        )

    def execute(
        call: ToolCall,
        ctx: Mapping[str, Any],
        *,
        action: str,
        method_name: str,
        kwargs: Mapping[str, Any],
        verification: str = "framework_readback",
    ) -> ToolResult:
        if "operation_id" in call.arguments or "operation_key" in call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")
        operation_id = str(ctx["operation_id"])
        result = _bridge_call(
            bridge,
            method_name,
            operation_id=operation_id,
            timeout_seconds=float(ctx["timeout_seconds"]),
            **dict(kwargs),
        )
        return _native_action_result(
            result,
            action=action,
            operation_id=operation_id,
            expected_verification=verification,
        )

    def audio_write(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        stream = call.arguments.get("stream")
        if stream not in {"media", "ring", "alarm", "notification"}:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_audio_stream")
        level = _validated_level(call)
        if isinstance(level, ToolResult):
            return level
        return execute(
            call,
            ctx,
            action="os_set_audio_volume",
            method_name="set_audio_volume",
            kwargs={"stream": stream, "level_percent": level},
        )

    def ringer_write(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        mode = call.arguments.get("mode")
        if mode not in {"normal", "vibrate", "silent"}:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_ringer_mode")
        return execute(
            call,
            ctx,
            action="os_set_ringer_mode",
            method_name="set_ringer_mode",
            kwargs={"mode": mode},
        )

    def brightness_write(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        level = _validated_level(call)
        if isinstance(level, ToolResult):
            return level
        return execute(
            call,
            ctx,
            action="os_set_display_brightness",
            method_name="set_display_brightness",
            kwargs={"level_percent": level},
        )

    def auto_brightness_write(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        enabled = call.arguments.get("enabled")
        if not isinstance(enabled, bool):
            return ToolResult(ToolStatus.REJECTED, error="enabled_must_be_boolean")
        return execute(
            call,
            ctx,
            action="os_set_auto_brightness",
            method_name="set_auto_brightness",
            kwargs={"enabled": enabled},
        )

    def dnd_write(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        mode = call.arguments.get("mode")
        if mode not in {"off", "priority", "alarms", "none"}:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_dnd_mode")
        return execute(
            call,
            ctx,
            action="os_set_do_not_disturb",
            method_name="set_do_not_disturb",
            kwargs={"mode": mode},
        )

    def clipboard_write(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        value = call.arguments.get("text")
        if not isinstance(value, str) or not value or len(value) > 4_000:
            return ToolResult(ToolStatus.REJECTED, error="invalid_clipboard_text")
        return execute(
            call,
            ctx,
            action="clipboard_set",
            method_name="clipboard_set",
            kwargs={"text": value},
            verification="framework_readback_or_change_callback",
        )

    def clipboard_clear(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="clipboard_clear_takes_no_arguments")
        return execute(
            call,
            ctx,
            action="clipboard_clear",
            method_name="clipboard_clear",
            kwargs={},
            verification="framework_readback_or_change_callback",
        )

    def reconciler_for(
        handler: Callable[[ToolCall, Mapping[str, Any]], ToolResult],
    ) -> Callable[[ToolCall, OperationReceipt, Mapping[str, Any]], ToolResult]:
        def reconcile(
            call: ToolCall,
            receipt: OperationReceipt,
            ctx: Mapping[str, Any],
        ) -> ToolResult:
            replay_ctx = dict(ctx)
            replay_ctx["operation_id"] = receipt.operation_id
            return handler(call, replay_ctx)

        return reconcile

    intent_schema = {
        "type": "object",
        "properties": {"intent_id": {"type": "string"}},
        "required": ["intent_id"],
    }
    read_metadata = {
        "route": "android_framework",
        "risk": "R0",
        "execution_mode": "typed_direct",
        "execution_identity": _RESEARCH_IDENTITY,
        "fallback_policy": "never",
        "verification": "framework_readback",
    }
    gateway.register(ToolSpec(
        "os_get_audio_state",
        audio_state,
        requires_intent=True,
        description="Read bounded Android AudioManager volume state.",
        input_schema=intent_schema,
        **read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_display_state",
        display_state,
        requires_intent=True,
        description="Read Android display brightness mode/value and write-settings access.",
        input_schema=intent_schema,
        **read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_do_not_disturb_state",
        dnd_state,
        requires_intent=True,
        description="Read Android interruption-filter state and policy-access availability.",
        input_schema=intent_schema,
        **read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_contacts_search",
        contacts_search,
        requires_intent=True,
        description=(
            "Search Android's permissioned system Contacts store by a bounded name or "
            "phone fragment. Returns user-visible contact names, phone labels, phone "
            "numbers, and opaque contact_ref values; provider/database identifiers are "
            "never exposed. Use only the minimum result needed for the delegated task, "
            "and do not transfer contact data without task authority."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "query": {"type": "string", "maxLength": 200},
                "max_results": {"type": "integer", "minimum": 1, "maximum": 50},
            },
            "required": ["intent_id", "query"],
            "additionalProperties": False,
        },
        **(read_metadata | {
            "risk": "R1",
            "verification": "android_contacts_contract_query",
        }),
    ))
    gateway.register(ToolSpec(
        "os_calendar_query",
        calendar_query,
        requires_intent=True,
        description=(
            "Query Android's permissioned system Calendar over a bounded time "
            "window, optionally filtering by visible title, location, or calendar "
            "name. Returns each event time as both epoch milliseconds and RFC3339 "
            "in the returned Android timezone, plus opaque references; it does not "
            "compute conflicts or search flights, hotels, or other App business data."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "start_time": {"type": "integer", "minimum": 0},
                "end_time": {"type": "integer", "minimum": 0},
                "text_query": {"type": "string", "maxLength": 200},
                "include_cancelled": {"type": "boolean"},
                "max_results": {"type": "integer", "minimum": 1, "maximum": 50},
            },
            "required": ["intent_id", "start_time", "end_time"],
            "additionalProperties": False,
        },
        **(read_metadata | {
            "risk": "R1",
            "verification": "android_calendar_contract_query",
        }),
    ))

    write_metadata = {
        "read_only": False,
        "side_effect": True,
        "requires_authorization": True,
        "route": "android_framework",
        "risk": "R1",
        "execution_mode": "typed_direct",
        "execution_identity": _RESEARCH_IDENTITY,
        "fallback_policy": "never",
        "verification": "framework_readback",
    }
    reversible_write_metadata = write_metadata | {
        # Active task authority is sufficient for bounded, framework-verified,
        # reversible audio/display/DND changes. Clipboard transfer remains a
        # privacy-sensitive capability and retains exact approval.
        "requires_authorization": False,
    }
    gateway.register(ToolSpec(
        "os_set_audio_volume",
        audio_write,
        reconciler=reconciler_for(audio_write),
        description="Set one bounded Android audio stream to 0..100 percent and verify readback.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "stream": {"type": "string", "enum": ["media", "ring", "alarm", "notification"]},
                "level_percent": {"type": "integer"},
            },
            "required": ["intent_id", "stream", "level_percent"],
        },
        **reversible_write_metadata,
    ))
    gateway.register(ToolSpec(
        "os_set_display_brightness",
        brightness_write,
        reconciler=reconciler_for(brightness_write),
        description="Set manual Android display brightness to 0..100 percent and verify readback.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "level_percent": {"type": "integer"},
            },
            "required": ["intent_id", "level_percent"],
        },
        **reversible_write_metadata,
    ))
    gateway.register(ToolSpec(
        "os_set_auto_brightness",
        auto_brightness_write,
        reconciler=reconciler_for(auto_brightness_write),
        description="Enable or disable Android automatic brightness and verify the mode readback.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "enabled": {"type": "boolean"},
            },
            "required": ["intent_id", "enabled"],
        },
        **reversible_write_metadata,
    ))
    gateway.register(ToolSpec(
        "os_set_do_not_disturb",
        dnd_write,
        reconciler=reconciler_for(dnd_write),
        description="Set Android Do Not Disturb to off, priority, alarms, or none and verify readback.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "mode": {"type": "string", "enum": ["off", "priority", "alarms", "none"]},
            },
            "required": ["intent_id", "mode"],
        },
        **reversible_write_metadata,
    ))
    gateway.register(ToolSpec(
        "os_set_ringer_mode",
        ringer_write,
        reconciler=reconciler_for(ringer_write),
        description=(
            "Set Android ringer behavior to normal, vibrate, or silent and verify "
            "the resulting AudioManager mode. This is a reversible R1 system action."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "mode": {"type": "string", "enum": ["normal", "vibrate", "silent"]},
            },
            "required": ["intent_id", "mode"],
            "additionalProperties": False,
        },
        **reversible_write_metadata,
    ))
    gateway.register(ToolSpec(
        "clipboard_set",
        clipboard_write,
        reconciler=reconciler_for(clipboard_write),
        description="Replace the Android primary clipboard with bounded user-authorized text.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "text": {"type": "string"},
            },
            "required": ["intent_id", "text"],
        },
        **(write_metadata | {"verification": "framework_readback_or_change_callback"}),
    ))
    gateway.register(ToolSpec(
        "clipboard_clear",
        clipboard_clear,
        reconciler=reconciler_for(clipboard_clear),
        description="Clear the Android primary clipboard and verify it is empty.",
        input_schema=intent_schema,
        **(write_metadata | {"verification": "framework_readback_or_change_callback"}),
    ))
