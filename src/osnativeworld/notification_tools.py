"""Typed access to Android's live notification surface.

The model sees only bounded, user-visible fields and opaque notification IDs.
Raw StatusBarNotification keys, private extras, PendingIntents, provider method
names, and ADB are intentionally absent from this interface.
"""

from __future__ import annotations

import hashlib
import json
import re
import struct
from typing import Any, Callable, Mapping, Protocol

from .android_app_registry import AndroidAppRegistry
from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import OperationReceipt, ToolCall, ToolResult, ToolStatus


class NotificationBridge(Protocol):
    def list_active_notifications(
        self, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def dismiss_notification(
        self, *, operation_id: str, notification_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


_NOTIFICATION_ID = re.compile(r"notification_[0-9a-f]{64}")
_SHA256 = re.compile(r"[0-9a-f]{64}")
_RESEARCH_IDENTITY = "trusted_research_instrumentation"
_LIST_VERIFICATION = "notification_listener_current_set"
_ACTION_VERIFICATION = "current_active_set_readback"
_CAUSAL_ATTRIBUTION = "consistent_with_harness_listener_cancel"
_CAUSAL_EVIDENCE = "android_reason_listener_cancel_after_durable_dispatch"
_ANDROID_REASON_LISTENER_CANCEL = 10
_SET_DIGEST_SCHEMA = "osnative-notification-current-set.v1"
_MAX_ACTIVE_NOTIFICATIONS = 500


def _length_prefixed_digest(values: list[str]) -> str:
    digest = hashlib.sha256()
    for value in values:
        encoded = value.encode("utf-8")
        digest.update(struct.pack(">I", len(encoded)))
        digest.update(encoded)
    return digest.hexdigest()


def _current_set_digest(notification_ids: list[str]) -> str:
    return _length_prefixed_digest(
        [_SET_DIGEST_SCHEMA, *sorted(notification_ids)],
    )


def _bridge_call(
    bridge: NotificationBridge,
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
        result = method(**kwargs)
    if not isinstance(result, Mapping):
        raise RuntimeError("invalid_notification_bridge_response")
    return result


def _integer(value: Any, *, field: str, minimum: int = 0) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise RuntimeError(f"invalid_notification_{field}")
    return value


def _string(value: Any, *, field: str, maximum: int) -> str:
    if not isinstance(value, str) or len(value) > maximum:
        raise RuntimeError(f"invalid_notification_{field}")
    return value


def _parse_active_list(
    result: Mapping[str, Any],
    *,
    app_registry: AndroidAppRegistry,
) -> dict[str, Any] | ToolResult:
    if result.get("ok") is not True:
        error = str(result.get("error") or "notification_current_set_unavailable")
        status = (
            ToolStatus.REJECTED
            if error in {"notification_listener_permission_denied"}
            else ToolStatus.TEMPORARY_ERROR
        )
        return ToolResult(
            status,
            data=dict(result),
            error=error,
            retryable=status == ToolStatus.TEMPORARY_ERROR,
        )
    if result.get("listener_connected") is not True:
        raise RuntimeError("notification_listener_not_connected")
    if str(result.get("execution_mode", "")) != "typed_direct":
        raise RuntimeError("notification_list_execution_mode_mismatch")
    if str(result.get("execution_identity", "")) != _RESEARCH_IDENTITY:
        raise RuntimeError("notification_list_execution_identity_mismatch")
    if str(result.get("verification", "")) != _LIST_VERIFICATION:
        raise RuntimeError("notification_list_verification_mismatch")

    raw = result.get("notifications", result.get("notifications_json"))
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_notifications_json") from exc
    if not isinstance(raw, list) or len(raw) > _MAX_ACTIVE_NOTIFICATIONS:
        raise RuntimeError("invalid_notifications_json")

    notifications: list[dict[str, Any]] = []
    identifiers: list[str] = []
    for item in raw:
        if not isinstance(item, Mapping):
            raise RuntimeError("invalid_notification_item")
        notification_id = item.get("notification_id")
        if not isinstance(notification_id, str) or _NOTIFICATION_ID.fullmatch(notification_id) is None:
            raise RuntimeError("invalid_notification_id")
        if notification_id in identifiers:
            raise RuntimeError("duplicate_notification_id")
        identifiers.append(notification_id)
        ongoing = item.get("ongoing")
        clearable = item.get("clearable")
        if not isinstance(ongoing, bool) or not isinstance(clearable, bool):
            raise RuntimeError("invalid_notification_flags")
        priority = _string(item.get("priority"), field="priority", maximum=16)
        if priority not in {"low", "default", "high"}:
            raise RuntimeError("invalid_notification_priority")
        # Construct a new allow-listed object. Any accidental bridge-only field
        # (including a raw framework key or private extras) is discarded.
        package_name = _string(
            item.get("package_name"),
            field="package_name",
            maximum=512,
        )
        notifications.append({
            "notification_id": notification_id,
            "source_app": app_registry.model_identity_for_package(package_name),
            "title": _string(item.get("title"), field="title", maximum=512),
            "text": _string(item.get("text"), field="text", maximum=4_000),
            "subtext": _string(item.get("subtext"), field="subtext", maximum=512),
            "category": _string(item.get("category"), field="category", maximum=256),
            "priority": priority,
            "post_time": _integer(item.get("post_time"), field="post_time"),
            "ongoing": ongoing,
            "clearable": clearable,
        })

    observed_at = _integer(result.get("observed_at"), field="observed_at", minimum=1)
    count = _integer(result.get("count"), field="count")
    if count != len(notifications):
        raise RuntimeError("notification_count_mismatch")
    current_set_digest = str(result.get("current_set_digest", ""))
    if current_set_digest != _current_set_digest(identifiers):
        raise RuntimeError("notification_current_set_digest_mismatch")
    return {
        "observed_at": observed_at,
        "count": count,
        "current_set_digest": current_set_digest,
        "notifications": notifications,
        "execution_mode": "typed_direct",
        "execution_identity": _RESEARCH_IDENTITY,
        "verification": _LIST_VERIFICATION,
    }


def _evidence(result: Mapping[str, Any], field: str, notification_id: str) -> dict[str, Any]:
    raw = result.get(field)
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError(f"invalid_notification_action_{field}") from exc
    if not isinstance(raw, Mapping):
        raise RuntimeError(f"invalid_notification_action_{field}")
    if raw.get("notification_id") != notification_id:
        raise RuntimeError("notification_action_id_mismatch")
    target_present = raw.get("target_present")
    if not isinstance(target_present, bool):
        raise RuntimeError("invalid_notification_target_presence")
    active_count = _integer(raw.get("active_count"), field="active_count")
    observed_at = _integer(raw.get("observed_at"), field="observed_at", minimum=1)
    digest = str(raw.get("current_set_digest", ""))
    if _SHA256.fullmatch(digest) is None:
        raise RuntimeError("invalid_notification_current_set_digest")
    return {
        "notification_id": notification_id,
        "target_present": target_present,
        "active_count": active_count,
        "current_set_digest": digest,
        "observed_at": observed_at,
    }


def _dismiss_result(
    result: Mapping[str, Any], *, operation_id: str, notification_id: str,
) -> ToolResult:
    if result.get("ok") is not True:
        error = str(result.get("error") or "notification_dismiss_rejected")
        if error.endswith("_outcome_unknown"):
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                data=dict(result),
                error=error,
                retryable=True,
            )
        if error in {
            "notification_listener_unavailable",
            "notification_current_set_unavailable",
            "notification_effect_reservation_failed",
        }:
            return ToolResult(
                ToolStatus.TEMPORARY_ERROR,
                data=dict(result),
                error=error,
                retryable=True,
            )
        return ToolResult(ToolStatus.REJECTED, data=dict(result), error=error)

    if str(result.get("operation_key", "")) != operation_id:
        raise RuntimeError("notification_action_operation_id_mismatch")
    if str(result.get("action", "")) != "os_notification_dismiss":
        raise RuntimeError("notification_action_name_mismatch")
    if result.get("notification_id") != notification_id:
        raise RuntimeError("notification_action_id_mismatch")
    if result.get("verified") is not True:
        raise RuntimeError("notification_action_not_verified")
    if str(result.get("execution_mode", "")) != "typed_direct":
        raise RuntimeError("notification_action_execution_mode_mismatch")
    if str(result.get("execution_identity", "")) != _RESEARCH_IDENTITY:
        raise RuntimeError("notification_action_execution_identity_mismatch")
    if str(result.get("verification", "")) != _ACTION_VERIFICATION:
        raise RuntimeError("notification_action_verification_mismatch")
    if str(result.get("causal_ownership", "")) != "core_operation":
        raise RuntimeError("notification_action_causal_ownership_mismatch")
    if str(result.get("causal_attribution", "")) != _CAUSAL_ATTRIBUTION:
        raise RuntimeError("notification_action_causal_attribution_mismatch")
    if str(result.get("causal_evidence", "")) != _CAUSAL_EVIDENCE:
        raise RuntimeError("notification_action_causal_evidence_mismatch")
    if str(result.get("removal_reason", "")) != "listener_cancel":
        raise RuntimeError("notification_action_removal_reason_mismatch")
    fingerprint = str(result.get("request_fingerprint", ""))
    if _SHA256.fullmatch(fingerprint) is None:
        raise RuntimeError("notification_action_invalid_request_fingerprint")
    timestamp = _integer(result.get("timestamp"), field="action_timestamp", minimum=1)
    reserved_at = _integer(result.get("reserved_at"), field="reserved_at", minimum=1)
    cancel_dispatched_at = _integer(
        result.get("cancel_dispatched_at"), field="cancel_dispatched_at", minimum=1,
    )
    reset_generation = _string(
        result.get("reset_generation"), field="reset_generation", maximum=512,
    )
    if not reset_generation:
        raise RuntimeError("invalid_notification_reset_generation")
    reservation_event_sequence = _integer(
        result.get("reservation_event_sequence"),
        field="reservation_event_sequence",
    )
    dispatch_event_sequence = _integer(
        result.get("dispatch_event_sequence"),
        field="dispatch_event_sequence",
    )
    if dispatch_event_sequence < reservation_event_sequence:
        raise RuntimeError("notification_action_dispatch_sequence_before_reservation")
    changed = result.get("changed")
    duplicate = result.get("duplicate")
    if not isinstance(changed, bool) or not isinstance(duplicate, bool):
        raise RuntimeError("notification_action_invalid_flags")

    before = _evidence(result, "before_json", notification_id)
    after = _evidence(result, "after_json", notification_id)
    if before["target_present"] is not True or after["target_present"] is not False:
        raise RuntimeError("notification_action_current_set_not_converged")
    if changed is not True:
        raise RuntimeError("notification_action_changed_flag_mismatch")
    raw_causal_event = result.get("causal_event_json")
    if isinstance(raw_causal_event, str):
        try:
            raw_causal_event = json.loads(raw_causal_event)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_notification_action_causal_event") from exc
    if not isinstance(raw_causal_event, Mapping):
        raise RuntimeError("invalid_notification_action_causal_event")
    event_id = str(raw_causal_event.get("event_id", ""))
    if re.fullmatch(r"event_[0-9a-f]{64}", event_id) is None:
        raise RuntimeError("invalid_notification_action_causal_event_id")
    causal_sequence = _integer(
        raw_causal_event.get("sequence"), field="causal_event_sequence", minimum=1,
    )
    causal_observed_at = _integer(
        raw_causal_event.get("observed_at"), field="causal_event_observed_at", minimum=1,
    )
    if causal_sequence <= dispatch_event_sequence:
        raise RuntimeError("notification_action_causal_event_before_dispatch_watermark")
    if (
        raw_causal_event.get("reason") != _ANDROID_REASON_LISTENER_CANCEL
        or raw_causal_event.get("reason_label") != "listener_cancel"
    ):
        raise RuntimeError("notification_action_causal_reason_mismatch")
    causal_event = {
        "event_id": event_id,
        "sequence": causal_sequence,
        "observed_at": causal_observed_at,
        "reason": _ANDROID_REASON_LISTENER_CANCEL,
        "reason_label": "listener_cancel",
    }
    return ToolResult(
        ToolStatus.SUCCEEDED,
        data={
            "operation_id": operation_id,
            "action": "os_notification_dismiss",
            "notification_id": notification_id,
            "before": before,
            "after": after,
            "changed": True,
            "duplicate": duplicate,
            "verified": True,
            "execution_mode": "typed_direct",
            "execution_identity": _RESEARCH_IDENTITY,
            "verification": _ACTION_VERIFICATION,
            "causal_ownership": "core_operation",
            "causal_attribution": _CAUSAL_ATTRIBUTION,
            "causal_evidence": _CAUSAL_EVIDENCE,
            "removal_reason": "listener_cancel",
            "causal_event": causal_event,
            "reserved_at": reserved_at,
            "cancel_dispatched_at": cancel_dispatched_at,
            "reset_generation": reset_generation,
            "reservation_event_sequence": reservation_event_sequence,
            "dispatch_event_sequence": dispatch_event_sequence,
            "request_fingerprint": fingerprint,
            "timestamp": timestamp,
        },
    )


def register_notification_tools(
    gateway: ToolGateway,
    bridge: NotificationBridge,
    *,
    app_registry: AndroidAppRegistry | None = None,
) -> None:
    """Register current-set observation and exact-handle dismiss."""

    registry = app_registry or AndroidAppRegistry.from_catalog()

    def list_notifications(
        _call: ToolCall, ctx: Mapping[str, Any],
    ) -> Mapping[str, Any] | ToolResult:
        result = _bridge_call(
            bridge,
            "list_active_notifications",
            timeout_seconds=float(ctx["timeout_seconds"]),
        )
        return _parse_active_list(result, app_registry=registry)

    def dismiss(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if "operation_id" in call.arguments or "operation_key" in call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")
        notification_id = call.arguments.get("notification_id")
        if (
            not isinstance(notification_id, str)
            or _NOTIFICATION_ID.fullmatch(notification_id) is None
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_notification_id")
        operation_id = str(ctx["operation_id"])
        result = _bridge_call(
            bridge,
            "dismiss_notification",
            operation_id=operation_id,
            notification_id=notification_id,
            timeout_seconds=float(ctx["timeout_seconds"]),
        )
        return _dismiss_result(
            result,
            operation_id=operation_id,
            notification_id=notification_id,
        )

    def reconcile(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        replay_ctx = dict(ctx)
        replay_ctx["operation_id"] = receipt.operation_id
        return dismiss(call, replay_ctx)

    intent_schema = {
        "type": "object",
        "properties": {"intent_id": {"type": "string"}},
        "required": ["intent_id"],
    }
    gateway.register(ToolSpec(
        "os_list_notifications",
        list_notifications,
        requires_intent=True,
        route="android_notification_listener",
        risk="R2",
        execution_mode="typed_direct",
        execution_identity=_RESEARCH_IDENTITY,
        fallback_policy="never",
        verification=_LIST_VERIFICATION,
        description=(
            "List Android notifications that are active now using opaque IDs and "
            "bounded user-visible fields. Access is bounded by the device-level "
            "NotificationListener grant; this is current state, not history."
        ),
        input_schema=intent_schema,
    ))
    gateway.register(ToolSpec(
        "os_notification_dismiss",
        dismiss,
        read_only=False,
        side_effect=True,
        requires_authorization=True,
        requires_intent=True,
        reconciler=reconcile,
        route="android_notification_listener",
        risk="R2",
        execution_mode="typed_direct",
        execution_identity=_RESEARCH_IDENTITY,
        fallback_policy="never",
        verification=_ACTION_VERIFICATION,
        description=(
            "Dismiss one clearable notification by an opaque ID from the current "
            "Android notification set and verify that exact ID is absent."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "notification_id": {
                    "type": "string",
                    "pattern": r"^notification_[0-9a-f]{64}$",
                },
            },
            "required": ["intent_id", "notification_id"],
        },
    ))


__all__ = [
    "NotificationBridge",
    "register_notification_tools",
]
