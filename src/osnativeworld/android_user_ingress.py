"""Reliable host ingress for Android-owned instructions and user replies.

Android transports an explicit product-owned semantic label and public
provenance only. It never supplies an authorization scope. Approval authority
is derived inside ``SessionIngress`` from an already-persisted open Question;
a visible NEW instruction receives a fresh intent in a stable primary session.
"""

from __future__ import annotations

import hashlib
import re
import struct
from dataclasses import dataclass
from typing import Any, Mapping, Protocol

from .android_transport import AndroidTransportEpochLost
from .core.session_ingress import (
    SessionIngress,
    SessionIngressResult,
    UserMessageKind,
    UserReplyDisposition,
)
from .core.types import ActivationEvent, IntentLifecycle


class UserMessageStream(Protocol):
    """Small subset of ``AndroidUserMessageStream`` used by this boundary."""

    def drain(
        self,
        *,
        after_sequence: int | None = None,
        max_messages: int | None = None,
    ) -> dict[str, Any]: ...

    def ack(self, through_sequence: int) -> dict[str, Any]: ...


@dataclass(frozen=True)
class AndroidUserIngressResult:
    """One Android user message durably settled by Core, then acknowledged."""

    sequence: int
    message_id: str
    message_kind: UserMessageKind
    session_id: str
    intent_id: str
    ingress_result: SessionIngressResult | None = None
    disposition: UserReplyDisposition | None = None
    quarantined: bool = False
    quarantine_created: bool = False
    quarantine_reason: str | None = None
    quarantine_event: ActivationEvent | None = None


@dataclass(frozen=True)
class AndroidUserDeadLetterResult:
    """One permanent poison row quarantined in Core before Android ACK."""

    sequence: int
    message_id: str | None
    reason: str
    created: bool


@dataclass
class AndroidUserMessageIngress:
    """Move one explicit Android user message across the Core ACK barrier.

    ``process_once`` deliberately requests one row, persists it atomically via
    ``SessionIngress``, and only then acknowledges that exact device sequence.
    If the process or ACK fails after the Core commit, Android redelivers the
    same stable ``message_id`` and ``SessionIngress`` absorbs the replay.

    This class never classifies free text. A ``new`` instruction is routed into
    one stable Android primary session and receives a fresh deterministic
    intent. Existing-task ``followup``/``modify``/``pause``/``resume``/``close``
    records must carry an explicit product-owned decision and exact ``intent_id``;
    Core resolves the owning session from that durable identity. Reply routing
    remains authoritative by the persisted Core ``question_id``.
    """

    session_id: str | None
    ingress: SessionIngress
    stream: UserMessageStream
    instruction_session_id: str = "android_primary_session_v1"
    dismissal_recovery_limit: int = 4

    _ALLOWED_FIELDS = frozenset({
        "sequence",
        "message_id",
        "message_type",
        "decision",
        "question_id",
        "intent_id",
        "operation_key",
        "text",
        "source",
        "observed_at",
    })
    _FORBIDDEN_AUTHORITY_FIELDS = frozenset({
        "scope",
        "required_scope",
        "authorization_scope",
        "authorization_id",
        "expires_at",
    })
    _DIRECTIVE_METADATA_FIELDS = frozenset({
        "normalized_delta",
        "supersedes",
        "expected_directive_version",
    })

    def __post_init__(self) -> None:
        # Kept as a backwards-compatible routing hint only. Android's reply
        # stream is device-global, so the authoritative Core route is always
        # resolved from question_id below.
        if self.session_id is not None:
            self.session_id = self._required_text(
                "session_id",
                self.session_id,
                maximum=512,
            )
        self.instruction_session_id = self._required_text(
            "instruction_session_id",
            self.instruction_session_id,
            maximum=512,
        )
        if (
            isinstance(self.dismissal_recovery_limit, bool)
            or not isinstance(self.dismissal_recovery_limit, int)
            or not 0 <= self.dismissal_recovery_limit <= 100
        ):
            raise ValueError("dismissal_recovery_limit_must_be_between_0_and_100")

    def process_once(
        self,
    ) -> AndroidUserIngressResult | AndroidUserDeadLetterResult | None:
        """Durably settle and acknowledge at most one Android user message."""

        # The reply pump also repairs any MODIFY/CLOSE notification-cancel gap.
        # Adapter failures are retained in Core's durable outbox and do not
        # relax reply acceptance or authorization checks below.
        if self.dismissal_recovery_limit > 0:
            self.ingress.recover_pending_question_dismissals(
                limit=self.dismissal_recovery_limit,
            )
        renew = getattr(self.stream, "renew", None)
        if callable(renew):
            try:
                renewed = renew()
            except AndroidTransportEpochLost:
                raise
            except RuntimeError as exc:
                if str(exc) == "user_message_stream_session_changed_during_renewal":
                    raise AndroidTransportEpochLost(str(exc)) from exc
                raise
            if not isinstance(renewed, Mapping) or renewed.get("ok") is not True:
                detail = (
                    renewed.get("error", "unknown")
                    if isinstance(renewed, Mapping)
                    else "invalid_response"
                )
                if detail == "unknown_session":
                    raise AndroidTransportEpochLost(
                        "user_message_lease_renewal_failed:unknown_session"
                    )
                raise RuntimeError(f"user_message_lease_renewal_failed:{detail}")
        drained = self.stream.drain(max_messages=1)
        if not isinstance(drained, Mapping) or drained.get("ok") is not True:
            detail = (
                drained.get("error", "unknown")
                if isinstance(drained, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "user_message_drain_failed:unknown_session"
                )
            raise RuntimeError(f"user_message_drain_failed:{detail}")
        messages = drained.get("messages", [])
        if not isinstance(messages, list):
            raise RuntimeError("user_message_stream_returned_invalid_messages")
        if not messages:
            return None
        if len(messages) != 1:
            raise RuntimeError("user_message_stream_violated_single_message_contract")

        raw_message = messages[0]
        try:
            parsed = self._parse_message(raw_message)
        except ValueError as exc:
            quarantined = self._dead_letter_poison(raw_message, reason=str(exc))
            if quarantined is not None:
                return quarantined
            raise
        if parsed["message_kind"] == UserMessageKind.NEW:
            try:
                return self._accept_new_instruction(parsed)
            except ValueError as exc:
                quarantined = self._dead_letter_poison(raw_message, reason=str(exc))
                if quarantined is not None:
                    return quarantined
                raise
        if parsed["message_kind"] != UserMessageKind.REPLY:
            try:
                return self._accept_existing_instruction(parsed)
            except (KeyError, ValueError, RuntimeError) as exc:
                if (
                    isinstance(exc, RuntimeError)
                    and str(exc) != "directive_version_conflict"
                ):
                    raise
                quarantined = self._dead_letter_poison(
                    raw_message,
                    reason=str(exc),
                )
                if quarantined is not None:
                    return quarantined
                raise

        try:
            binding = self.ingress.store.get_question_binding(parsed["question_id"])
        except KeyError as exc:
            quarantined = self._dead_letter_poison(
                raw_message,
                reason="android_user_reply_question_not_known_to_core",
            )
            if quarantined is not None:
                return quarantined
            # Without a persisted exact transport epoch this may belong to a
            # different Core database, so advancing the cursor is unsafe.
            raise ValueError("android_user_reply_question_not_known_to_core") from exc
        question = binding["question"]
        routed_session_id = str(binding["session_id"])
        routed_intent_id = str(question.intent_id)
        if parsed["intent_id"] != routed_intent_id:
            quarantined = self._dead_letter_poison(
                raw_message,
                reason="android_user_reply_intent_identity_mismatch",
            )
            if quarantined is not None:
                return quarantined
            raise ValueError("android_user_reply_intent_identity_mismatch")
        if parsed["operation_key"] != question.operation_key:
            quarantined = self._dead_letter_poison(
                raw_message,
                reason="android_user_reply_operation_identity_mismatch",
            )
            if quarantined is not None:
                return quarantined
            raise ValueError("android_user_reply_operation_identity_mismatch")

        ingress_result: SessionIngressResult | None = None
        quarantine_event: ActivationEvent | None = None
        quarantine_reason: str | None = None
        quarantine_created = False
        try:
            # SessionIngress owns the acceptance transaction and derives any
            # authorization exclusively from Question.required_scope. Neither
            # Android's intent field nor this object's routing hint selects the
            # Core session.
            ingress_result = self.ingress.ingest_user_reply(
                session_id=routed_session_id,
                message_id=parsed["message_id"],
                text=parsed["text"],
                intent_id=routed_intent_id,
                question_id=parsed["question_id"],
                reply_disposition=parsed["disposition"],
                source=parsed["source"],
                occurred_at=parsed["observed_at"],
            )
        except (KeyError, ValueError):
            # A failed ACK redelivers after the question has already become
            # answered; SessionIngress absorbs that duplicate before reaching
            # here. Reaching this branch therefore means either a genuinely
            # stale UI action or a non-definitive invariant failure.
            refreshed = self.ingress.store.get_question_binding(parsed["question_id"])
            current_question = refreshed["question"]
            current_lifecycle = refreshed["intent_lifecycle"]
            if str(current_question.intent_id) != routed_intent_id:
                raise RuntimeError("core_question_binding_changed")
            if current_lifecycle == IntentLifecycle.CLOSED:
                quarantine_reason = "intent_closed"
            elif current_question.status in {"answered", "dismissed"}:
                quarantine_reason = f"question_{current_question.status}"
            elif current_question.status == "invalidated":
                quarantine_reason = "question_dismissed"
            else:
                raise
            quarantine_event, quarantine_created = self.ingress.store.quarantine_user_reply(
                session_id=routed_session_id,
                message_id=parsed["message_id"],
                question_id=parsed["question_id"],
                intent_id=routed_intent_id,
                disposition=parsed["disposition"].value,
                text=parsed["text"],
                source=parsed["source"],
                occurred_at=parsed["observed_at"],
                reason=quarantine_reason,
            )

        ack = self.stream.ack(parsed["sequence"])
        if not isinstance(ack, Mapping) or ack.get("ok") is not True:
            detail = (
                ack.get("error", "unknown")
                if isinstance(ack, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "user_message_ack_failed:unknown_session"
                )
            raise RuntimeError(f"user_message_ack_failed:{detail}")
        acknowledged = self._integer("ack_through", ack.get("ack_through"), minimum=0)
        if acknowledged != parsed["sequence"]:
            raise RuntimeError("user_message_ack_did_not_match_processed_sequence")
        return AndroidUserIngressResult(
            sequence=parsed["sequence"],
            message_id=parsed["message_id"],
            message_kind=UserMessageKind.REPLY,
            session_id=routed_session_id,
            intent_id=routed_intent_id,
            ingress_result=ingress_result,
            disposition=parsed["disposition"],
            quarantined=quarantine_reason is not None,
            quarantine_created=quarantine_created,
            quarantine_reason=quarantine_reason,
            quarantine_event=quarantine_event,
        )

    def _dead_letter_poison(
        self,
        raw: Any,
        *,
        reason: str,
    ) -> AndroidUserDeadLetterResult | None:
        """Quarantine only when the stream is durably bound to this epoch.

        Unit-level or ad-hoc streams without that binding retain the historical
        fail-closed/no-ACK behavior.  This prevents a host pointed at an old or
        foreign cursor from discarding the only copy of a user action.
        """

        if not isinstance(raw, Mapping):
            return None
        sequence = raw.get("sequence")
        if isinstance(sequence, bool) or not isinstance(sequence, int) or sequence < 1:
            return None
        provider_session_id = getattr(self.stream, "session_id", None)
        if not isinstance(provider_session_id, str) or not provider_session_id.strip():
            return None
        try:
            binding = self.ingress.store.get_android_transport_binding(
                "android_user_messages"
            )
        except (KeyError, ValueError):
            return None
        if binding["provider_session_id"] != provider_session_id.strip():
            return None
        raw_message_id = raw.get("message_id")
        message_id = (
            raw_message_id.strip()
            if isinstance(raw_message_id, str)
            and raw_message_id.strip()
            and len(raw_message_id.strip()) <= 512
            else None
        )
        persisted, created = self.ingress.store.quarantine_android_user_message(
            provider_session_id=provider_session_id,
            sequence=sequence,
            message_id=message_id,
            reason=reason,
            payload=dict(raw),
        )
        ack = self.stream.ack(sequence)
        if not isinstance(ack, Mapping) or ack.get("ok") is not True:
            detail = (
                ack.get("error", "unknown")
                if isinstance(ack, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "user_message_ack_failed:unknown_session"
                )
            raise RuntimeError(f"user_message_ack_failed:{detail}")
        acknowledged = self._integer("ack_through", ack.get("ack_through"), minimum=0)
        if acknowledged != sequence:
            raise RuntimeError("user_message_ack_did_not_match_processed_sequence")
        return AndroidUserDeadLetterResult(
            sequence=sequence,
            message_id=persisted["message_id"],
            reason=str(persisted["reason"]),
            created=created,
        )

    def _accept_new_instruction(
        self,
        parsed: Mapping[str, Any],
    ) -> AndroidUserIngressResult:
        """Persist one Android-owned NEW instruction before advancing its cursor."""

        routed_session_id, routed_intent_id = self._instruction_route(
            str(parsed["message_id"]),
            session_id=self.instruction_session_id,
        )
        ingress_result = self.ingress.ingest_user_instruction(
            session_id=routed_session_id,
            message_id=str(parsed["message_id"]),
            text=str(parsed["text"]),
            intent_id=routed_intent_id,
            source=str(parsed["source"]),
            occurred_at=int(parsed["observed_at"]),
        )
        ack = self.stream.ack(int(parsed["sequence"]))
        if not isinstance(ack, Mapping) or ack.get("ok") is not True:
            detail = (
                ack.get("error", "unknown")
                if isinstance(ack, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "user_message_ack_failed:unknown_session"
                )
            raise RuntimeError(f"user_message_ack_failed:{detail}")
        acknowledged = self._integer("ack_through", ack.get("ack_through"), minimum=0)
        if acknowledged != parsed["sequence"]:
            raise RuntimeError("user_message_ack_did_not_match_processed_sequence")
        return AndroidUserIngressResult(
            sequence=int(parsed["sequence"]),
            message_id=str(parsed["message_id"]),
            message_kind=UserMessageKind.NEW,
            session_id=routed_session_id,
            intent_id=routed_intent_id,
            ingress_result=ingress_result,
        )

    def _accept_existing_instruction(
        self,
        parsed: Mapping[str, Any],
    ) -> AndroidUserIngressResult:
        """Commit one explicitly classified existing-task directive before ACK."""

        intent_id = str(parsed["intent_id"])
        binding = self.ingress.store._db.execute(
            "SELECT session_id FROM intents WHERE intent_id=?",
            (intent_id,),
        ).fetchone()
        if binding is None:
            raise ValueError("android_user_instruction_intent_not_known_to_core")
        routed_session_id = str(binding["session_id"])
        ingress_result = self.ingress.ingest_user_message(
            session_id=routed_session_id,
            message_id=str(parsed["message_id"]),
            text=str(parsed["text"]),
            message_kind=parsed["message_kind"],
            intent_id=intent_id,
            source=str(parsed["source"]),
            metadata=parsed.get("metadata"),
            occurred_at=int(parsed["observed_at"]),
        )
        ack = self.stream.ack(int(parsed["sequence"]))
        if not isinstance(ack, Mapping) or ack.get("ok") is not True:
            detail = (
                ack.get("error", "unknown")
                if isinstance(ack, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "user_message_ack_failed:unknown_session"
                )
            raise RuntimeError(f"user_message_ack_failed:{detail}")
        acknowledged = self._integer("ack_through", ack.get("ack_through"), minimum=0)
        if acknowledged != parsed["sequence"]:
            raise RuntimeError("user_message_ack_did_not_match_processed_sequence")
        return AndroidUserIngressResult(
            sequence=int(parsed["sequence"]),
            message_id=str(parsed["message_id"]),
            message_kind=parsed["message_kind"],
            session_id=routed_session_id,
            intent_id=intent_id,
            ingress_result=ingress_result,
        )

    @classmethod
    def _parse_message(cls, raw: Any) -> dict[str, Any]:
        if not isinstance(raw, Mapping):
            raise ValueError("android_user_message_must_be_an_object")
        message_type = raw.get("message_type")
        if message_type == "user_reply":
            return cls._parse_reply(raw)
        if message_type == "user_instruction":
            return cls._parse_instruction(raw)
        raise ValueError("unsupported_android_user_message_type")

    @classmethod
    def _parse_instruction(cls, raw: Mapping[str, Any]) -> dict[str, Any]:
        keys = set(raw)
        if not all(isinstance(key, str) for key in keys):
            raise ValueError("android_user_message_fields_must_be_strings")
        if keys & cls._FORBIDDEN_AUTHORITY_FIELDS:
            raise ValueError("android_user_instruction_must_not_include_authority")
        common = {
            "sequence",
            "message_id",
            "message_type",
            "decision",
            "text",
            "source",
            "observed_at",
        }
        try:
            message_kind = UserMessageKind(raw.get("decision"))
        except (TypeError, ValueError) as exc:
            raise ValueError("invalid_android_user_instruction_decision") from exc
        directive_kinds = {
            UserMessageKind.FOLLOWUP,
            UserMessageKind.MODIFY,
            UserMessageKind.PAUSE,
            UserMessageKind.RESUME,
            UserMessageKind.CLOSE,
        }
        if message_kind == UserMessageKind.NEW:
            if keys != common:
                raise ValueError("android_user_instruction_has_invalid_fields")
        elif message_kind in directive_kinds:
            required = common | {"intent_id"}
            allowed = required | cls._DIRECTIVE_METADATA_FIELDS
            if not required <= keys or keys - allowed:
                raise ValueError("android_user_instruction_has_invalid_fields")
        else:
            raise ValueError("invalid_android_user_instruction_decision")
        message_id = cls._required_text(
            "message_id",
            raw.get("message_id"),
            maximum=512,
        )
        if re.fullmatch(r"android_instruction_[0-9a-f]{32}", message_id) is None:
            raise ValueError("android_user_instruction_message_identity_mismatch")
        source = cls._required_text("source", raw.get("source"), maximum=512)
        if source != "android.instruction_activity":
            raise ValueError("invalid_android_user_instruction_source")
        text_value = raw.get("text")
        if not isinstance(text_value, str):
            raise ValueError("android_user_instruction_text_must_be_a_string")
        text = text_value.strip()
        if not text:
            raise ValueError("android_user_instruction_text_must_not_be_empty")
        if len(text) > 4_000:
            raise ValueError("android_user_instruction_text_is_too_long")
        parsed = {
            "sequence": cls._integer("sequence", raw.get("sequence"), minimum=1),
            "message_id": message_id,
            "message_kind": message_kind,
            "text": text,
            "source": source,
            "observed_at": cls._integer(
                "observed_at",
                raw.get("observed_at"),
                minimum=1,
            ),
        }
        if message_kind in directive_kinds:
            parsed["intent_id"] = cls._required_text(
                "intent_id",
                raw.get("intent_id"),
                maximum=512,
            )
            parsed["metadata"] = {
                key: raw[key]
                for key in cls._DIRECTIVE_METADATA_FIELDS
                if key in raw
            }
        return parsed

    @classmethod
    def _parse_reply(cls, raw: Any) -> dict[str, Any]:
        if not isinstance(raw, Mapping):
            raise ValueError("android_user_message_must_be_an_object")
        keys = set(raw)
        if not all(isinstance(key, str) for key in keys):
            raise ValueError("android_user_message_fields_must_be_strings")
        if keys & cls._FORBIDDEN_AUTHORITY_FIELDS:
            raise ValueError("android_user_reply_must_not_include_authority")
        unknown = keys - cls._ALLOWED_FIELDS
        if unknown:
            raise ValueError("android_user_reply_has_unknown_fields")
        if raw.get("message_type") != "user_reply":
            raise ValueError("android_user_message_type_must_be_user_reply")

        try:
            disposition = UserReplyDisposition(raw.get("decision"))
        except (TypeError, ValueError) as exc:
            raise ValueError("invalid_android_user_reply_disposition") from exc

        text_value = raw.get("text")
        if not isinstance(text_value, str):
            raise ValueError("android_user_reply_text_must_be_a_string")
        if len(text_value) > 4_000:
            raise ValueError("android_user_reply_text_is_too_long")
        if disposition == UserReplyDisposition.INFORMATION and not text_value.strip():
            raise ValueError("information_reply_text_must_not_be_empty")
        if disposition != UserReplyDisposition.INFORMATION and text_value:
            raise ValueError("decision_button_reply_must_not_include_free_text")
        # Notification Approve/Deny buttons intentionally carry no free text.
        # Their explicit action is itself the public message content required
        # by SessionIngress; no semantic inference is performed here.
        public_text = text_value if text_value.strip() else disposition.value

        operation_key = cls._required_text(
            "operation_key",
            raw.get("operation_key"),
            maximum=200,
        )
        question_id = cls._required_text(
            "question_id",
            raw.get("question_id"),
            maximum=512,
        )
        message_id = cls._required_text(
            "message_id",
            raw.get("message_id"),
            maximum=512,
        )
        if message_id != cls._reply_message_id(question_id):
            raise ValueError("android_user_reply_message_identity_mismatch")
        source = cls._required_text("source", raw.get("source"), maximum=512)
        if source not in {
            "android.notification_action",
            "android.user_conversation",
        }:
            raise ValueError("invalid_android_user_reply_source")

        return {
            "sequence": cls._integer("sequence", raw.get("sequence"), minimum=1),
            "message_id": message_id,
            "message_kind": UserMessageKind.REPLY,
            "disposition": disposition,
            "question_id": question_id,
            "intent_id": cls._required_text("intent_id", raw.get("intent_id"), maximum=512),
            "operation_key": operation_key,
            "text": public_text,
            "source": source,
            "observed_at": cls._integer("observed_at", raw.get("observed_at"), minimum=1),
        }

    @staticmethod
    def _instruction_route(
        message_id: str,
        *,
        session_id: str = "android_primary_session_v1",
    ) -> tuple[str, str]:
        """Bounded default: one Android session, one fresh intent per NEW message."""

        encoded = message_id.encode("utf-8")
        digest_value = hashlib.sha256()
        digest_value.update(struct.pack(">I", len(encoded)))
        digest_value.update(encoded)
        route_id = digest_value.hexdigest()[:40]
        return session_id, f"android_intent_{route_id}"

    @staticmethod
    def _reply_message_id(question_id: str) -> str:
        encoded = question_id.encode("utf-8")
        digest_value = hashlib.sha256()
        digest_value.update(struct.pack(">I", len(encoded)))
        digest_value.update(encoded)
        return "android_reply_" + digest_value.hexdigest()[:40]

    @staticmethod
    def _required_text(name: str, value: Any, *, maximum: int) -> str:
        if not isinstance(value, str):
            raise ValueError(f"{name}_must_be_a_string")
        rendered = value.strip()
        if not rendered:
            raise ValueError(f"{name}_must_not_be_empty")
        if len(rendered) > maximum:
            raise ValueError(f"{name}_is_too_long")
        return rendered

    @staticmethod
    def _integer(name: str, value: Any, *, minimum: int) -> int:
        if isinstance(value, bool) or not isinstance(value, int):
            raise ValueError(f"{name}_must_be_an_integer")
        if value < minimum:
            raise ValueError(f"{name}_is_out_of_range")
        return value
