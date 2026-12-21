from __future__ import annotations

import hashlib
import struct
from typing import Any, Mapping, Protocol

from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import OperationReceipt, ToolCall, ToolResult, ToolStatus


class UserNotifier(Protocol):
    def notify_user(
        self, *, operation_id: str, text: str, title: str = "OSNative Agent",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def effect_status(
        self, operation_id: str, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


class UserAsker(Protocol):
    def ask_user(
        self,
        *,
        operation_id: str,
        question_id: str,
        intent_id: str,
        text: str,
        title: str = "OSNative Agent",
        reply_label: str = "Reply",
        allow_approval: bool = False,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def question_status(
        self,
        *,
        question_id: str | None = None,
        operation_id: str | None = None,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


_PERMANENT_NOTIFICATION_ERRORS = {
    "notification_permission_denied",
    "notifications_disabled",
    "notification_channel_disabled",
    "idempotency_key_mismatch",
    "missing_text",
    "missing_or_invalid_notification_text",
    "missing_or_invalid_notification_title",
    "missing_operation_key",
    "operation_key_too_long",
    "notification_text_too_long",
    "notification_title_too_long",
    "legacy_idempotency_identity_unknown",
}

_PERMANENT_QUESTION_ERRORS = {
    "notification_permission_denied",
    "notifications_disabled",
    "question_channel_disabled",
    "idempotency_key_mismatch",
    "question_id_reused",
    "question_identity_mismatch",
    "question_reservation_conflict",
    "missing_or_invalid_operation_key",
    "missing_or_invalid_question_id",
    "missing_or_invalid_intent_id",
    "missing_or_invalid_text",
    "missing_or_invalid_question_title",
    "missing_or_invalid_reply_label",
    "question_title_too_long",
    "reply_label_too_long",
}


def _length_prefixed_sha256(values: tuple[str, ...]) -> str:
    digest_value = hashlib.sha256()
    for value in values:
        encoded = value.encode("utf-8")
        digest_value.update(struct.pack(">I", len(encoded)))
        digest_value.update(encoded)
    return digest_value.hexdigest()


def _notification_request_fingerprint(title: str, text: str) -> str:
    return _length_prefixed_sha256((title, text))


def _question_request_fingerprint(
    question_id: str,
    intent_id: str,
    title: str,
    text: str,
    reply_label: str,
    allow_approval: bool,
) -> str:
    return _length_prefixed_sha256((
        question_id,
        intent_id,
        title,
        text,
        reply_label,
        "true" if allow_approval else "false",
    ))


def _question_identity_matches(
    response: Mapping[str, Any],
    *,
    operation_id: str,
    question_id: str,
    intent_id: str,
    title: str,
    text: str,
    reply_label: str,
    allow_approval: bool,
) -> bool:
    return (
        str(response.get("operation_key", "")) == operation_id
        and str(response.get("question_id", "")) == question_id
        and str(response.get("intent_id", "")) == intent_id
        and bool(response.get("allow_approval", False)) == allow_approval
        and response.get("request_fingerprint") == _question_request_fingerprint(
            question_id,
            intent_id,
            title,
            text,
            reply_label,
            allow_approval,
        )
    )


def _question_result(response: Mapping[str, Any]) -> ToolResult:
    if response.get("ok") is not True:
        error = str(response.get("error") or "user_question_failed")
        proof = response.get("non_delivery_proven") is True
        data = {"non_delivery_proven": True} if proof else {}
        if error == "user_question_outcome_unknown":
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                data=data,
                error=error,
                retryable=True,
            )
        permanent = error in _PERMANENT_QUESTION_ERRORS
        return ToolResult(
            ToolStatus.REJECTED if permanent else ToolStatus.TEMPORARY_ERROR,
            data=data,
            error=error,
            retryable=not permanent,
        )
    status = str(response.get("status", ""))
    if status == "reserved":
        return ToolResult(
            ToolStatus.UNKNOWN_OUTCOME,
            error="user_question_outcome_unknown",
            retryable=True,
        )
    if status not in {"open", "answered"}:
        return ToolResult(ToolStatus.REJECTED, error="invalid_user_question_status")
    return ToolResult(ToolStatus.SUCCEEDED, data={
        "delivered": True,
        "duplicate": bool(response.get("duplicate", False)),
        "operation_key": response.get("operation_key"),
        "question_id": response.get("question_id"),
        "intent_id": response.get("intent_id"),
        "status": status,
        "allow_approval": bool(response.get("allow_approval", False)),
        "object_handle": response.get("object_handle"),
        "request_fingerprint": response.get("request_fingerprint"),
        "timestamp": response.get("timestamp"),
        "answered_at": response.get("answered_at"),
    })


def _notification_identity_matches(response: Mapping[str, Any], title: str, text: str) -> bool:
    return (
        response.get("effect_type") == "user_notified"
        and str(response.get("title", "")) == title
        and str(response.get("summary", "")) == text
        and response.get("request_fingerprint") == _notification_request_fingerprint(title, text)
    )


def _notification_result(response: Mapping[str, Any]) -> ToolResult:
    if response.get("ok") is not True:
        error = str(response.get("error") or "user_notification_failed")
        if error in {"user_notification_outcome_unknown", "effect_receipt_conflict"}:
            return ToolResult(ToolStatus.UNKNOWN_OUTCOME, error=error, retryable=True)
        permanent = error in _PERMANENT_NOTIFICATION_ERRORS
        status = ToolStatus.REJECTED if permanent else ToolStatus.TEMPORARY_ERROR
        return ToolResult(status, error=error, retryable=not permanent)
    return ToolResult(ToolStatus.SUCCEEDED, data={
        "delivered": True,
        "duplicate": bool(response.get("duplicate", False)),
        "effect_type": response.get("effect_type"),
        "object_handle": response.get("object_handle"),
        "summary": response.get("summary"),
        "title": response.get("title"),
        "request_fingerprint": response.get("request_fingerprint"),
        "timestamp": response.get("timestamp"),
    })


def register_user_tools(
    gateway: ToolGateway,
    notifier: UserNotifier | None = None,
    asker: UserAsker | None = None,
    *,
    allow_core_only_question_delivery_for_tests: bool = False,
) -> None:
    if asker is None and notifier is not None and callable(getattr(notifier, "ask_user", None)):
        asker = notifier  # AndroidSystemBridge implements both public channels.

    def ask_content(call: ToolCall) -> tuple[str, str, str] | ToolResult:
        text = str(call.arguments.get("text", "")).strip()
        title = str(call.arguments.get("title", "OSNative Agent")).strip()
        reply_label = str(call.arguments.get("reply_label", "Reply")).strip()
        if not text:
            return ToolResult(ToolStatus.REJECTED, error="user_ask_requires_text")
        if len(text) > 4_000:
            return ToolResult(ToolStatus.REJECTED, error="user_ask_text_too_long")
        if not title or len(title) > 200:
            return ToolResult(ToolStatus.REJECTED, error="invalid_user_ask_title")
        if not reply_label or len(reply_label) > 80:
            return ToolResult(ToolStatus.REJECTED, error="invalid_user_ask_reply_label")
        return text, title, reply_label

    def ask(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        bounded = ask_content(call)
        if isinstance(bounded, ToolResult):
            return bounded
        if asker is None:
            if allow_core_only_question_delivery_for_tests:
                return ToolResult(
                    ToolStatus.SUCCEEDED,
                    data={"delivered": False, "transport": "core_only_test_only"},
                )
            # No transport adapter can establish whether this deterministic
            # question identity was already delivered by a prior process.  Do
            # not promote a Core-only reservation or claim fresh non-delivery.
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error="user_ask_transport_unavailable",
                retryable=False,
            )
        text, title, reply_label = bounded
        try:
            response = asker.ask_user(
                operation_id=str(ctx["operation_id"]),
                question_id=str(ctx["question_id"]),
                intent_id=str(ctx["intent_id"]),
                text=text,
                title=title,
                reply_label=reply_label,
                allow_approval=bool(ctx["allow_approval"]),
                timeout_seconds=float(ctx["timeout_seconds"]),
            )
        except TypeError as exc:
            if "timeout_seconds" not in str(exc):
                raise
            response = asker.ask_user(
                operation_id=str(ctx["operation_id"]),
                question_id=str(ctx["question_id"]),
                intent_id=str(ctx["intent_id"]),
                text=text,
                title=title,
                reply_label=reply_label,
                allow_approval=bool(ctx["allow_approval"]),
            )
        result = _question_result(response)
        if result.status == ToolStatus.SUCCEEDED and not _question_identity_matches(
            response,
            operation_id=str(ctx["operation_id"]),
            question_id=str(ctx["question_id"]),
            intent_id=str(ctx["intent_id"]),
            title=title,
            text=text,
            reply_label=reply_label,
            allow_approval=bool(ctx["allow_approval"]),
        ):
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error="question_receipt_identity_mismatch",
                retryable=True,
            )
        return result

    def reconcile_ask(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        bounded = ask_content(call)
        if isinstance(bounded, ToolResult):
            return bounded
        if asker is None:
            if allow_core_only_question_delivery_for_tests:
                return ToolResult(
                    ToolStatus.SUCCEEDED,
                    data={"delivered": False, "transport": "core_only_test_only"},
                )
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error="user_ask_transport_unavailable",
                retryable=False,
            )
        text, title, reply_label = bounded
        status_reader = getattr(asker, "question_status", None)
        if callable(status_reader):
            try:
                status_response = status_reader(
                    question_id=str(ctx["question_id"]),
                    operation_id=receipt.operation_id,
                    timeout_seconds=float(ctx["timeout_seconds"]),
                )
            except TypeError as exc:
                if "timeout_seconds" not in str(exc):
                    raise
                status_response = status_reader(
                    question_id=str(ctx["question_id"]),
                    operation_id=receipt.operation_id,
                )
            if status_response.get("ok") is True:
                if not _question_identity_matches(
                    status_response,
                    operation_id=receipt.operation_id,
                    question_id=str(ctx["question_id"]),
                    intent_id=str(ctx["intent_id"]),
                    title=title,
                    text=text,
                    reply_label=reply_label,
                    allow_approval=bool(ctx["allow_approval"]),
                ):
                    return ToolResult(ToolStatus.REJECTED, error="idempotency_key_mismatch")
                resolved = _question_result(status_response)
                if resolved.status == ToolStatus.SUCCEEDED:
                    data = dict(resolved.data)
                    data["duplicate"] = True
                    data["reconciled"] = True
                    return ToolResult(ToolStatus.SUCCEEDED, data=data)
                return resolved
            status_error = str(status_response.get("error") or "question_status_failed")
            if status_error != "not_found":
                classified = _question_result(status_response)
                if classified.status == ToolStatus.REJECTED:
                    return classified
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    error=f"question_status_unavailable:{status_error}",
                    retryable=True,
                )
        # Reuse the deterministic operation/question identity. Android's
        # reservation makes this safe after a lost provider response.
        replay = ask(call, ctx | {"operation_id": receipt.operation_id})
        if replay.status == ToolStatus.SUCCEEDED:
            data = dict(replay.data)
            data["reconciled"] = True
            return ToolResult(ToolStatus.SUCCEEDED, data=data)
        return replay

    gateway.register(ToolSpec(
        "user_ask",
        ask,
        read_only=False,
        side_effect=True,
        reconciler=reconcile_ask if asker is not None else None,
        risk="R1",
        execution_mode="user_mediated",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="durable_android_question_receipt",
        description=(
            "Ask one bounded question when progress requires a user reply, choice, "
            "missing fact, clarification, or approval. This opens the reply channel and "
            "terminates the activation without another effect; use user_notify instead "
            "for one-way advice, status, or a completed-result update."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "text": {"type": "string"},
                "proposed_action": {
                    "type": "object",
                    "description": (
                        "Optional exact external action or protected-data disclosure the user "
                        "is being asked to approve. "
                        "Core validates it against the registered target tool and renders the "
                        "full one-shot operation into the visible Android question. The outer "
                        "user_ask intent_id already binds the proposal; proposed_action.arguments "
                        "may omit intent_id. If redundantly supplied it must match exactly and is "
                        "not part of the approved business arguments."
                    ),
                    "properties": {
                        "tool_name": {"type": "string"},
                        "arguments": {"type": "object"},
                        "resource_ref": {"type": "string"},
                        "expected_version": {"type": "integer"},
                        "valid_for_ms": {
                            "type": "integer",
                            "minimum": 1000,
                            "maximum": 900000,
                        },
                    },
                    "required": ["tool_name", "arguments"],
                    "additionalProperties": False,
                },
            },
            "required": ["intent_id", "text"],
            "additionalProperties": False,
        },
    ))
    if notifier is None:
        return

    def content(call: ToolCall) -> tuple[str, str] | ToolResult:
        text = str(call.arguments.get("text", "")).strip()
        title = str(call.arguments.get("title", "OSNative Agent")).strip()
        if not text:
            return ToolResult(ToolStatus.REJECTED, error="user_notify_requires_text")
        if len(text) > 4_000:
            return ToolResult(ToolStatus.REJECTED, error="user_notify_text_too_long")
        if not title or len(title) > 200:
            return ToolResult(ToolStatus.REJECTED, error="invalid_user_notify_title")
        return text, title

    def notify(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        bounded = content(call)
        if isinstance(bounded, ToolResult):
            return bounded
        text, title = bounded
        try:
            response = notifier.notify_user(
                operation_id=str(ctx["operation_id"]), text=text, title=title,
                timeout_seconds=float(ctx["timeout_seconds"]),
            )
        except TypeError as exc:
            if "timeout_seconds" not in str(exc):
                raise
            response = notifier.notify_user(
                operation_id=str(ctx["operation_id"]), text=text, title=title,
            )
        result = _notification_result(response)
        if result.status == ToolStatus.SUCCEEDED and not _notification_identity_matches(response, title, text):
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error="notification_receipt_identity_mismatch",
                retryable=True,
            )
        return result

    def reconcile(
        call: ToolCall,
        receipt: OperationReceipt,
        _ctx: Mapping[str, Any],
    ) -> ToolResult:
        bounded = content(call)
        if isinstance(bounded, ToolResult):
            return bounded
        text, title = bounded
        status_reader = getattr(notifier, "effect_status", None)
        if callable(status_reader):
            try:
                status_response = status_reader(
                    receipt.operation_id,
                    timeout_seconds=float(_ctx["timeout_seconds"]),
                )
            except TypeError as exc:
                if "timeout_seconds" not in str(exc):
                    raise
                status_response = status_reader(receipt.operation_id)
            if status_response.get("ok") is True:
                if status_response.get("effect_type") != "user_notified":
                    return ToolResult(ToolStatus.REJECTED, error="idempotency_key_mismatch")
                if (status_response.get("title") is None
                        or status_response.get("request_fingerprint") is None):
                    return ToolResult(
                        ToolStatus.REJECTED,
                        error="legacy_idempotency_identity_unknown",
                    )
                if not _notification_identity_matches(status_response, title, text):
                    return ToolResult(ToolStatus.REJECTED, error="idempotency_key_mismatch")
                resolved = dict(_notification_result(status_response).data)
                resolved["duplicate"] = True
                resolved["reconciled"] = True
                return ToolResult(ToolStatus.SUCCEEDED, data=resolved)
            status_error = str(status_response.get("error") or "effect_status_failed")
            if status_error != "not_found":
                classified = _notification_result(status_response)
                if classified.status == ToolStatus.REJECTED:
                    return classified
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    error=f"effect_status_unavailable:{status_error}",
                    retryable=True,
                )
        # Reuse the original operation_id. The Android provider addresses the
        # notification by this key, so this repairs a lost receipt without
        # creating a second notification identity.
        try:
            replay_response = notifier.notify_user(
                operation_id=receipt.operation_id, text=text, title=title,
                timeout_seconds=float(_ctx["timeout_seconds"]),
            )
        except TypeError as exc:
            if "timeout_seconds" not in str(exc):
                raise
            replay_response = notifier.notify_user(
                operation_id=receipt.operation_id, text=text, title=title,
            )
        replay = _notification_result(replay_response)
        if replay.status == ToolStatus.SUCCEEDED:
            if not _notification_identity_matches(replay_response, title, text):
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    error="notification_receipt_identity_mismatch",
                    retryable=True,
                )
            data = dict(replay.data)
            data["reconciled"] = True
            return ToolResult(ToolStatus.SUCCEEDED, data=data)
        return replay

    gateway.register(ToolSpec(
        "user_notify",
        notify,
        read_only=False,
        side_effect=True,
        # A live delegated task already authorizes the Agent to provide the
        # requested update/advice. Requiring a second approval would make
        # event-triggered proactive notification impossible.
        requires_authorization=False,
        reconciler=reconcile,
        idempotency_scope="event",
        risk="R1",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="durable_android_notification_receipt",
        description=(
            "Post one real Android notification containing bounded one-way advice, status, or a "
            "completed-result update. This tool has no reply channel: never use it to ask a "
            "question, request a choice, collect missing information, or obtain approval; use "
            "user_ask for those interactions. The active delegated task is the authority; "
            "Android notification permission still applies."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "text": {"type": "string"},
                "title": {"type": "string"},
                "unique_key": {"type": "string"},
            },
            "required": ["intent_id", "text"],
        },
    ))
