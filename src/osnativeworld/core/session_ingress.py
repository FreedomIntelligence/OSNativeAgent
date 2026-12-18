from __future__ import annotations

import logging
from dataclasses import dataclass
from enum import StrEnum
from typing import Any, Mapping, Protocol

from .intent_store import IntentStore
from .serde import canonical_json, digest, loads_object
from .types import ActivationEvent, IntentLifecycle, TaskMode, TaskPhase


_LOGGER = logging.getLogger(__name__)


class QuestionDismisser(Protocol):
    """Trusted control-plane adapter for removing a native question surface."""

    def dismiss_question(
        self,
        *,
        question_id: str,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> Mapping[str, Any]: ...


class UserMessageKind(StrEnum):
    """Trusted semantic classification supplied by the product ingress layer."""

    NEW = "new"
    FOLLOWUP = "followup"
    MODIFY = "modify"
    PAUSE = "pause"
    RESUME = "resume"
    CLOSE = "close"
    REPLY = "reply"


class UserReplyDisposition(StrEnum):
    """Deterministic reply meaning; free text is never used to infer this value."""

    APPROVE = "approve"
    DENY = "deny"
    INFORMATION = "information"


def validate_bounded_authorization_scope(scope: Mapping[str, Any]) -> None:
    """Validate the one-shot, exact call scope stored on an approval question."""

    allowed = {
        "tools", "resources", "arguments", "expected_version", "max_uses", "valid_for_ms",
    }
    if not isinstance(scope, Mapping) or not scope or set(scope) != allowed:
        raise ValueError("approve_reply_requires_bounded_question_scope")
    tools = scope["tools"]
    resources = scope["resources"]
    if (
        isinstance(tools, (str, bytes))
        or not isinstance(tools, (list, tuple))
        or len(tools) != 1
        or any(
            not isinstance(value, str) or not value.strip() or value.strip() == "*"
            for value in tools
        )
    ):
        raise ValueError("approve_reply_requires_bounded_question_scope")
    if (
        isinstance(resources, (str, bytes))
        or not isinstance(resources, (list, tuple))
        or len(resources) > 1
        or any(
            not isinstance(value, str) or not value.strip() or value.strip() == "*"
            for value in resources
        )
    ):
        raise ValueError("approve_reply_requires_bounded_question_scope")
    if not isinstance(scope["arguments"], Mapping):
        raise ValueError("approve_reply_requires_bounded_question_scope")
    expected_version = scope["expected_version"]
    if expected_version is not None and (
        not isinstance(expected_version, int)
        or isinstance(expected_version, bool)
        or expected_version < 0
    ):
        raise ValueError("approve_reply_requires_bounded_question_scope")
    if bool(resources) != (expected_version is not None):
        raise ValueError("approve_reply_requires_bounded_question_scope")
    if scope["max_uses"] != 1:
        raise ValueError("approve_reply_requires_bounded_question_scope")
    valid_for_ms = scope["valid_for_ms"]
    if (
        not isinstance(valid_for_ms, int)
        or isinstance(valid_for_ms, bool)
        or not 1_000 <= valid_for_ms <= 900_000
    ):
        raise ValueError("approve_reply_requires_bounded_question_scope")
    canonical_json(scope)


@dataclass(frozen=True)
class SessionIngressResult:
    """Stable identifiers and the durable event created by one user message."""

    session_id: str
    message_id: str
    intent_id: str
    source_message_ref: str
    event: ActivationEvent
    created: bool
    message_kind: UserMessageKind = UserMessageKind.NEW
    authorization_id: str | None = None
    directive_id: str | None = None

    @property
    def event_id(self) -> str:
        return self.event.event_id


class SessionIngress:
    """Atomic, idempotent ingress for public user messages.

    This layer deliberately does not infer an intent with a model. The caller
    supplies a stable message identity and, when continuing an existing
    delegation, its intent identity. The original text remains public evidence
    in both session history and a durable activation event.
    """

    def __init__(
        self,
        store: IntentStore,
        *,
        question_dismisser: QuestionDismisser | None = None,
        dismissal_timeout_seconds: float = 5.0,
        auto_dismissal_recovery_limit: int = 4,
    ):
        if dismissal_timeout_seconds <= 0:
            raise ValueError("dismissal_timeout_seconds_must_be_positive")
        if (
            isinstance(auto_dismissal_recovery_limit, bool)
            or not isinstance(auto_dismissal_recovery_limit, int)
            or not 0 <= auto_dismissal_recovery_limit <= 100
        ):
            raise ValueError(
                "auto_dismissal_recovery_limit_must_be_between_0_and_100",
            )
        self.store = store
        self.question_dismisser = question_dismisser
        self.dismissal_timeout_seconds = float(dismissal_timeout_seconds)
        self.auto_dismissal_recovery_limit = auto_dismissal_recovery_limit

    def recover_pending_question_dismissals(
        self,
        *,
        session_id: str | None = None,
        intent_id: str | None = None,
        limit: int = 100,
    ) -> list[dict[str, Any]]:
        """Replay the durable dismiss outbox without changing Core authority.

        Only an exact Android receipt in a terminal UI state settles an outbox
        row.  ``absent_cancelled`` is also terminal when Core had already
        observed the question as open: the provider has deterministically
        cancelled its notification identity and there is no reserved delivery
        left to race.  A question enqueued while still reserved retains the
        outbox row on absence because its original ask may still arrive.
        Spoofed identities, timeouts, and provider failures remain pending with
        a bounded exponential retry delay. Core has already dismissed or
        invalidated the Question before any call reaches this method.
        """

        if (
            isinstance(limit, bool)
            or not isinstance(limit, int)
            or not 1 <= limit <= 1_000
        ):
            raise ValueError("question_dismissal_limit_must_be_between_1_and_1000")
        if self.question_dismisser is None:
            return []
        results: list[dict[str, Any]] = []
        pending = self.store.list_question_dismissals(
            session_id=session_id,
            intent_id=intent_id,
            pending_only=True,
            due_only=True,
            limit=limit,
        )
        for dismissal in pending:
            response: Mapping[str, Any] | None = None
            delivered = False
            error = "question_dismissal_failed"
            try:
                response = self.question_dismisser.dismiss_question(
                    question_id=dismissal.question_id,
                    operation_id=dismissal.operation_key,
                    timeout_seconds=self.dismissal_timeout_seconds,
                )
                if not isinstance(response, Mapping):
                    error = "invalid_question_dismissal_response"
                elif (
                    response.get("ok") is True
                    and str(response.get("question_id", "")) == dismissal.question_id
                    and str(response.get("operation_key", "")) == dismissal.operation_key
                    and str(response.get("status", "")) in {"dismissed", "answered"}
                ):
                    delivered = True
                    error = ""
                elif (
                    response.get("ok") is True
                    and str(response.get("question_id", "")) == dismissal.question_id
                    and str(response.get("operation_key", "")) == dismissal.operation_key
                    and str(response.get("status", "")) == "absent_cancelled"
                    and dismissal.original_status == "open"
                ):
                    delivered = True
                    error = ""
                elif (
                    response.get("ok") is True
                    and str(response.get("question_id", "")) == dismissal.question_id
                    and str(response.get("operation_key", "")) == dismissal.operation_key
                    and str(response.get("status", "")) == "absent_cancelled"
                ):
                    error = "question_dismissal_reserved_absent"
                elif response.get("ok") is True:
                    if (
                        str(response.get("question_id", "")) != dismissal.question_id
                        or str(response.get("operation_key", "")) != dismissal.operation_key
                    ):
                        error = "question_dismissal_receipt_identity_mismatch"
                    else:
                        error = "question_dismissal_not_terminal"
                else:
                    error = str(response.get("error") or "question_dismissal_failed")
            except Exception as exc:  # transport failure must not unwind Core mutation
                error = f"{type(exc).__name__}:{exc}"
            settled = self.store.record_question_dismissal_attempt(
                dismissal,
                delivered=delivered,
                error=error,
            )
            results.append({
                "question_id": dismissal.question_id,
                "operation_key": dismissal.operation_key,
                "delivered": delivered,
                "status": settled.status,
                "original_status": settled.original_status,
                "attempts": settled.attempts,
                "error": settled.last_error,
                "last_attempt_at": settled.last_attempt_at,
                "next_attempt_at": settled.next_attempt_at,
                "response": dict(response) if isinstance(response, Mapping) else None,
            })
        return results

    def ingest_user_message(
        self,
        *,
        session_id: str,
        message_id: str,
        text: str,
        message_kind: UserMessageKind | str,
        intent_id: str | None = None,
        question_id: str | None = None,
        reply_disposition: UserReplyDisposition | str | None = None,
        source: str = "user",
        metadata: Mapping[str, Any] | None = None,
        authority_policy: Mapping[str, Any] | None = None,
        agent_notes: Mapping[str, Any] | None = None,
        lifecycle: IntentLifecycle = IntentLifecycle.OPEN,
        mode: TaskMode | str = TaskMode.STEWARDED,
        phase: TaskPhase | str = TaskPhase.FULFILLING,
        horizon: Mapping[str, Any] | None = None,
        watch_conditions: tuple[str, ...] | list[str] = (),
        current_constraints: Mapping[str, Any] | None = None,
        occurred_at: int | None = None,
    ) -> SessionIngressResult:
        """Ingest one message using a trusted, explicit semantic classification.

        The caller must classify the message before this API is invoked. This
        method never asks a model to infer whether text is a new instruction, a
        modification, a close request, or a reply. Modification and close text
        are retained as public provenance; the immutable original instruction is
        never rewritten.
        """

        try:
            kind = UserMessageKind(str(message_kind))
        except ValueError as exc:
            raise ValueError("invalid_user_message_kind") from exc
        sid = self._required_id("session_id", session_id)
        mid = self._required_id("message_id", message_id)

        if kind == UserMessageKind.NEW:
            if question_id is not None or reply_disposition is not None:
                raise ValueError("new_message_cannot_be_a_reply")
            if lifecycle == IntentLifecycle.CLOSED:
                raise ValueError("new intent cannot be closed")
            iid = (
                self._required_id("intent_id", intent_id)
                if intent_id
                else self._derived_intent_id(sid, mid)
            )
            task_fields = self._normalize_task_creation_fields(
                mode=mode,
                phase=phase,
                horizon=horizon,
                watch_conditions=watch_conditions,
                current_constraints=current_constraints,
            )
            if (
                lifecycle == IntentLifecycle.WATCHING
                and task_fields["phase"] == TaskPhase.FULFILLING
            ):
                task_fields["phase"] = TaskPhase.STEWARDING
            return self._ingest(
                session_id=sid,
                message_id=mid,
                text=text,
                intent_id=iid,
                event_type="user_instruction",
                message_kind=kind,
                reply_disposition=None,
                source=source,
                occurred_at=occurred_at,
                metadata=metadata,
                create_session=True,
                create_intent=True,
                require_new_intent=True,
                authority_policy=authority_policy,
                agent_notes=agent_notes,
                lifecycle=lifecycle,
                question_id=None,
                normalized_delta={},
                supersedes=(),
                expected_directive_version=None,
                mode=task_fields["mode"],
                phase=task_fields["phase"],
                horizon=task_fields["horizon"],
                watch_conditions=task_fields["watch_conditions"],
                current_constraints=task_fields["current_constraints"],
            )

        iid = self._required_id("intent_id", intent_id)
        if authority_policy is not None or agent_notes is not None:
            raise ValueError("existing_intent_message_cannot_replace_core_fields")
        if (
            TaskMode(mode) != TaskMode.STEWARDED
            or TaskPhase(phase) != TaskPhase.FULFILLING
            or horizon is not None
            or watch_conditions not in ((), [])
            or current_constraints is not None
        ):
            raise ValueError("existing_intent_message_cannot_replace_task_fields")
        if lifecycle != IntentLifecycle.OPEN:
            raise ValueError("existing_intent_message_cannot_set_lifecycle")

        if kind == UserMessageKind.REPLY:
            if metadata is not None:
                raise ValueError("reply_message_cannot_include_directive_metadata")
            qid = self._required_id("question_id", question_id)
            try:
                disposition = UserReplyDisposition(str(
                    reply_disposition or UserReplyDisposition.INFORMATION
                ))
            except ValueError as exc:
                raise ValueError("invalid_user_reply_disposition") from exc
            return self._ingest(
                session_id=sid,
                message_id=mid,
                text=text,
                intent_id=iid,
                event_type="user_reply",
                message_kind=kind,
                reply_disposition=disposition,
                source=source,
                occurred_at=occurred_at,
                metadata=None,
                create_session=False,
                create_intent=False,
                require_new_intent=False,
                authority_policy=None,
                agent_notes=None,
                lifecycle=IntentLifecycle.OPEN,
                question_id=qid,
                normalized_delta={},
                supersedes=(),
                expected_directive_version=None,
                mode=TaskMode.STEWARDED,
                phase=TaskPhase.FULFILLING,
                horizon={},
                watch_conditions=(),
                current_constraints={},
            )

        if question_id is not None or reply_disposition is not None:
            raise ValueError("non_reply_message_cannot_reference_question")
        directive_metadata = self._normalize_directive_metadata(metadata)
        return self._ingest(
            session_id=sid,
            message_id=mid,
            text=text,
            intent_id=iid,
            event_type="user_instruction",
            message_kind=kind,
            reply_disposition=None,
            source=source,
            occurred_at=occurred_at,
            metadata=None,
            create_session=False,
            create_intent=False,
            require_new_intent=False,
            authority_policy=None,
            agent_notes=None,
            lifecycle=IntentLifecycle.OPEN,
            question_id=None,
            normalized_delta=directive_metadata["normalized_delta"],
            supersedes=directive_metadata["supersedes"],
            expected_directive_version=directive_metadata["expected_directive_version"],
            mode=TaskMode.STEWARDED,
            phase=TaskPhase.FULFILLING,
            horizon={},
            watch_conditions=(),
            current_constraints={},
        )

    def ingest_user_instruction(
        self,
        *,
        session_id: str,
        message_id: str,
        text: str,
        intent_id: str | None = None,
        source: str = "user",
        metadata: Mapping[str, Any] | None = None,
        authority_policy: Mapping[str, Any] | None = None,
        agent_notes: Mapping[str, Any] | None = None,
        lifecycle: IntentLifecycle = IntentLifecycle.OPEN,
        mode: TaskMode | str = TaskMode.STEWARDED,
        phase: TaskPhase | str = TaskPhase.FULFILLING,
        horizon: Mapping[str, Any] | None = None,
        watch_conditions: tuple[str, ...] | list[str] = (),
        current_constraints: Mapping[str, Any] | None = None,
        occurred_at: int | None = None,
    ) -> SessionIngressResult:
        """Create a session/intent if needed, then append one instruction.

        Omitting ``intent_id`` starts a new intent with an identifier derived
        from the stable session/message pair. Passing an existing intent ID
        appends a follow-up instruction without rewriting the original request.
        """

        session_row = self.store._db.execute(
            "SELECT metadata_json FROM sessions WHERE session_id=?",
            (str(session_id).strip(),),
        ).fetchone()
        existing_message = self.store._db.execute(
            "SELECT message_kind FROM history WHERE session_id=? AND message_id=?",
            (str(session_id).strip(), str(message_id).strip()),
        ).fetchone()
        kind = UserMessageKind.NEW
        if existing_message is not None:
            try:
                kind = UserMessageKind(existing_message["message_kind"])
            except ValueError as exc:
                raise ValueError("existing_message_has_unknown_semantics") from exc
            if kind not in {UserMessageKind.NEW, UserMessageKind.FOLLOWUP}:
                raise ValueError("instruction_api_cannot_replay_other_message_kind")
        elif intent_id and session_row is not None:
            try:
                self.store.get_intent(self._required_id("intent_id", intent_id))
            except KeyError:
                pass
            else:
                kind = UserMessageKind.FOLLOWUP
        if kind == UserMessageKind.FOLLOWUP and metadata is not None:
            if session_row is None or session_row["metadata_json"] != canonical_json(metadata):
                raise ValueError("session_metadata_mismatch")
            metadata = None
        return self.ingest_user_message(
            session_id=session_id,
            message_id=message_id,
            text=text,
            message_kind=kind,
            intent_id=intent_id,
            source=source,
            metadata=metadata,
            authority_policy=authority_policy,
            agent_notes=agent_notes,
            lifecycle=lifecycle,
            mode=mode,
            phase=phase,
            horizon=horizon,
            watch_conditions=watch_conditions,
            current_constraints=current_constraints,
            occurred_at=occurred_at,
        )

    def ingest_user_reply(
        self,
        *,
        session_id: str,
        message_id: str,
        text: str,
        intent_id: str,
        question_id: str | None = None,
        reply_disposition: UserReplyDisposition | str = UserReplyDisposition.INFORMATION,
        source: str = "user",
        occurred_at: int | None = None,
    ) -> SessionIngressResult:
        """Append a reply to an existing session and intent.

        The reply must be bound to an open question. An explicit ``approve``
        disposition creates exactly one stable authorization copied verbatim
        from the question's bounded ``required_scope``. ``deny`` and
        ``information`` answer the question without granting authority.
        """

        return self.ingest_user_message(
            session_id=session_id,
            message_id=message_id,
            text=text,
            message_kind=UserMessageKind.REPLY,
            intent_id=intent_id,
            question_id=question_id,
            reply_disposition=reply_disposition,
            source=source,
            occurred_at=occurred_at,
        )

    def _ingest(
        self,
        *,
        session_id: str,
        message_id: str,
        text: str,
        intent_id: str,
        event_type: str,
        message_kind: UserMessageKind,
        reply_disposition: UserReplyDisposition | None,
        source: str,
        occurred_at: int | None,
        metadata: Mapping[str, Any] | None,
        create_session: bool,
        create_intent: bool,
        require_new_intent: bool,
        authority_policy: Mapping[str, Any] | None,
        agent_notes: Mapping[str, Any] | None,
        lifecycle: IntentLifecycle,
        question_id: str | None,
        normalized_delta: Mapping[str, Any],
        supersedes: tuple[str, ...],
        expected_directive_version: int | None,
        mode: TaskMode,
        phase: TaskPhase,
        horizon: Mapping[str, Any],
        watch_conditions: tuple[str, ...],
        current_constraints: Mapping[str, Any],
    ) -> SessionIngressResult:
        message_text = str(text)
        if not message_text.strip():
            raise ValueError("user message text must not be empty")
        if len(message_text) > 64_000:
            raise ValueError("user message text is too long")
        message_source = self._required_id("source", source)
        source_ref = f"session:{session_id}/message:{message_id}"
        event_id = self._derived_event_id(session_id, message_id, event_type)
        directive_kinds = {
            UserMessageKind.FOLLOWUP,
            UserMessageKind.MODIFY,
            UserMessageKind.PAUSE,
            UserMessageKind.RESUME,
            UserMessageKind.CLOSE,
            UserMessageKind.REPLY,
        }
        directive_id = (
            self._derived_directive_id(session_id, message_id)
            if message_kind in directive_kinds
            else None
        )
        requested_time = int(occurred_at) if occurred_at is not None else None
        if requested_time is not None and requested_time < 0:
            raise ValueError("occurred_at must not be negative")
        core_received_at = int(self.store._clock())
        event_time = requested_time if requested_time and requested_time > 0 else self.store.next_causal_time()
        record_time = self.store.next_causal_time(after=event_time)
        # A durable Android reply may be ingested long after the user tapped
        # Approve.  Its capability lifetime starts at that user action, not at
        # host recovery time.  A future/skewed device timestamp is capped at
        # the trusted Core ingestion time so clock skew can never extend it.
        authorization_issued_at = min(event_time, core_received_at)

        created = False
        authorization_id: str | None = None
        with self.store.transaction() as db:
            session = db.execute(
                "SELECT * FROM sessions WHERE session_id=?",
                (session_id,),
            ).fetchone()
            if session is None:
                if not create_session:
                    raise KeyError(f"unknown session: {session_id}")
                db.execute(
                    """INSERT INTO sessions(
                       session_id,metadata_json,created_at,updated_at
                       ) VALUES(?,?,?,?)""",
                    (session_id, canonical_json(metadata or {}), record_time, record_time),
                )
            elif metadata is not None and session["metadata_json"] != canonical_json(metadata):
                raise ValueError("session_metadata_mismatch")

            intent = db.execute(
                "SELECT * FROM intents WHERE intent_id=?",
                (intent_id,),
            ).fetchone()
            if intent is not None and intent["session_id"] != session_id:
                raise ValueError("intent_out_of_session")

            question = None
            authorization_scope: dict[str, Any] | None = None
            if question_id:
                question = db.execute(
                    """SELECT q.* FROM questions q
                       JOIN intents i ON i.intent_id=q.intent_id
                       WHERE q.question_id=? AND i.session_id=?""",
                    (question_id, session_id),
                ).fetchone()
                if question is None or question["intent_id"] != intent_id:
                    raise ValueError("reply_question_out_of_session_or_intent")
                if reply_disposition == UserReplyDisposition.APPROVE:
                    authorization_scope = loads_object(question["required_scope_json"], {})
                    self._validate_bounded_authorization_scope(authorization_scope)
                    authorization_id = self._reply_authorization_id(
                        session_id, message_id, question_id
                    )

            creation_identity = {
                "authority_policy": dict(authority_policy or {}),
                "agent_notes": dict(agent_notes or {}),
                "lifecycle": lifecycle.value,
                "mode": mode.value,
                "phase": phase.value,
                "horizon": dict(horizon),
                "watch_conditions": list(watch_conditions),
                "current_constraints": dict(current_constraints),
            }
            identity = {
                "session_id": session_id,
                "message_id": message_id,
                "intent_id": intent_id,
                "event_type": event_type,
                "message_kind": message_kind.value,
                "reply_disposition": (
                    reply_disposition.value if reply_disposition is not None else None
                ),
                "source": message_source,
                "text": message_text,
                "question_id": question_id,
                "authorization_id": authorization_id,
                "authorization_scope": authorization_scope,
                "intent_creation": creation_identity if create_intent else None,
                "session_metadata": dict(metadata or {}) if create_session else None,
                "directive_id": directive_id,
                "normalized_delta": dict(normalized_delta) if directive_id else None,
                "supersedes": list(supersedes) if directive_id else None,
                "expected_directive_version": (
                    expected_directive_version if directive_id else None
                ),
            }
            ingress_fingerprint = digest(identity)
            public_content: dict[str, Any] = {
                "text": message_text,
                "message_id": message_id,
                "intent_id": intent_id,
                "event_id": event_id,
                "event_type": event_type,
                "message_kind": message_kind.value,
                "source": message_source,
                "source_message_ref": source_ref,
            }
            if directive_id is not None:
                public_content.update({
                    "directive_id": directive_id,
                    "normalized_delta": dict(normalized_delta),
                    "supersedes": list(supersedes),
                })
                if expected_directive_version is not None:
                    public_content["expected_directive_version"] = (
                        expected_directive_version
                    )
            if question_id:
                public_content["question_id"] = question_id
            if reply_disposition is not None:
                public_content["reply_disposition"] = reply_disposition.value
                if reply_disposition == UserReplyDisposition.DENY:
                    public_content["authorization_effect"] = (
                        "revoke_active_after_explicit_denial"
                    )
            if authorization_id is not None:
                public_content["authorization_id"] = authorization_id
                public_content["authorization_scope"] = authorization_scope
            if message_kind == UserMessageKind.MODIFY:
                public_content["authorization_effect"] = (
                    "revoke_active_and_dismiss_open_questions"
                )
            elif message_kind == UserMessageKind.PAUSE:
                public_content["authorization_effect"] = (
                    "revoke_active_dismiss_open_questions_and_cancel_checks"
                )
            elif message_kind == UserMessageKind.RESUME:
                public_content["lifecycle_effect"] = (
                    "resume_with_fresh_revalidation"
                )
            elif message_kind == UserMessageKind.CLOSE:
                public_content["authorization_effect"] = (
                    "revoke_active_dismiss_open_questions_cancel_checks_and_close"
                )
            encoded_content = canonical_json(public_content)
            event_fields = public_content | {
                "role": "user",
                "ingress_fingerprint": ingress_fingerprint,
                "authority_class": (
                    "user_approval"
                    if reply_disposition == UserReplyDisposition.APPROVE
                    else "user_directive"
                ),
                "can_grant_authority": True,
                "provenance": {
                    "origin": "trusted_user_ingress",
                    "source_class": "user",
                    "technical_source_verified": True,
                    "content_is_authority": True,
                },
            }
            encoded_fields = canonical_json(event_fields)

            duplicate = db.execute(
                "SELECT * FROM history WHERE session_id=? AND message_id=?",
                (session_id, message_id),
            ).fetchone()
            if duplicate is not None:
                same = (
                    duplicate["event_id"] == event_id
                    and duplicate["intent_id"] == intent_id
                    and duplicate["message_kind"] == message_kind.value
                    and duplicate["source"] == message_source
                    and duplicate["role"] == "user"
                    and duplicate["content_json"] == encoded_content
                )
                if not same:
                    raise ValueError("message_id_reused_with_different_payload")
                persisted_event = db.execute(
                    "SELECT * FROM events WHERE session_id=? AND event_id=?",
                    (session_id, event_id),
                ).fetchone()
                if persisted_event is None:
                    raise RuntimeError("idempotent_message_missing_matching_event")
                if (
                    persisted_event["event_type"] != event_type
                    or persisted_event["source"] != message_source
                    or persisted_event["fields_json"] != encoded_fields
                ):
                    raise ValueError("message_id_reused_with_different_payload")
                if requested_time and int(persisted_event["occurred_at"]) != requested_time:
                    raise ValueError("message_id_reused_with_different_occurred_at")
                if authorization_id is not None:
                    persisted_authorization = db.execute(
                        "SELECT * FROM authorizations WHERE authorization_id=?",
                        (authorization_id,),
                    ).fetchone()
                    if (
                        persisted_authorization is None
                        or persisted_authorization["intent_id"] != intent_id
                        or persisted_authorization["scope_json"] != canonical_json(authorization_scope)
                        or persisted_authorization["source"] != f"user_reply:{source_ref}"
                        or persisted_authorization["expires_at"]
                        != persisted_authorization["issued_at"]
                        + int(authorization_scope["valid_for_ms"])
                    ):
                        raise RuntimeError("idempotent_reply_missing_matching_authorization")
            else:
                if create_intent:
                    if intent is not None:
                        if require_new_intent:
                            raise ValueError("intent_already_exists")
                        raise RuntimeError("create_intent_requested_for_existing_intent")
                    db.execute(
                        """INSERT INTO intents(
                           intent_id,session_id,original_request,source_message_ref,lifecycle,
                           authority_json,notes_json,created_at,updated_at,mode,phase,
                           horizon_json,watch_conditions_json,current_constraints_json
                           ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        (
                            intent_id,
                            session_id,
                            message_text,
                            source_ref,
                            lifecycle.value,
                            canonical_json(authority_policy or {}),
                            canonical_json(agent_notes or {}),
                            record_time,
                            record_time,
                            mode.value,
                            phase.value,
                            canonical_json(horizon),
                            canonical_json(watch_conditions),
                            canonical_json(current_constraints),
                        ),
                    )
                elif intent is None:
                    raise KeyError(f"unknown intent: {intent_id}")
                elif intent["lifecycle"] == IntentLifecycle.CLOSED.value:
                    raise ValueError("intent_closed")

                event_collision = db.execute(
                    "SELECT * FROM events WHERE session_id=? AND event_id=?",
                    (session_id, event_id),
                ).fetchone()
                if event_collision is not None:
                    raise RuntimeError("event_id_exists_without_matching_message")

                if question is not None:
                    if question["status"] != "open":
                        raise ValueError("reply_question_not_open")
                    if intent is None or intent["lifecycle"] != IntentLifecycle.AWAITING_USER.value:
                        raise ValueError("reply_intent_not_awaiting_user")
                    db.execute(
                        "UPDATE questions SET status='answered',answered_at=? WHERE question_id=?",
                        (record_time, question_id),
                    )
                    progress_phase = TaskPhase(intent["phase"])
                    reply_lifecycle = (
                        IntentLifecycle.OPEN
                        if progress_phase == TaskPhase.FULFILLING
                        else IntentLifecycle.WATCHING
                    )
                    reply_phase = (
                        TaskPhase.FULFILLING
                        if progress_phase == TaskPhase.FULFILLING
                        else TaskPhase.RECONCILING
                    )
                    db.execute(
                        """UPDATE intents SET lifecycle=?,phase=?,updated_at=?
                           WHERE intent_id=? AND lifecycle=?""",
                        (
                            reply_lifecycle.value,
                            reply_phase.value,
                            record_time,
                            intent_id,
                            IntentLifecycle.AWAITING_USER.value,
                        ),
                    )
                    if reply_disposition == UserReplyDisposition.DENY:
                        # An older broad delegation must never override the
                        # user's newer explicit refusal of the proposed exact
                        # action.  Conservatively revoke this task's active
                        # grants; a later directive/approval can issue fresh,
                        # causally newer authority.
                        db.execute(
                            """UPDATE authorizations SET status='revoked'
                               WHERE intent_id=? AND status='active'""",
                            (intent_id,),
                        )
                    if authorization_id is not None:
                        collision = db.execute(
                            "SELECT * FROM authorizations WHERE authorization_id=?",
                            (authorization_id,),
                        ).fetchone()
                        expected_source = f"user_reply:{source_ref}"
                        if collision is not None:
                            if (
                                collision["intent_id"] != intent_id
                                or collision["scope_json"] != canonical_json(authorization_scope)
                                or collision["source"] != expected_source
                                or collision["status"] != "active"
                            ):
                                raise ValueError("reply_authorization_id_conflict")
                        else:
                            expires_at = authorization_issued_at + int(
                                authorization_scope["valid_for_ms"]
                            )
                            db.execute(
                                """INSERT INTO authorizations(
                                   authorization_id,intent_id,scope_json,source,status,issued_at,expires_at
                                   ) VALUES(?,?,?,?,?,?,?)""",
                                (
                                    authorization_id,
                                    intent_id,
                                    canonical_json(authorization_scope),
                                    expected_source,
                                    "active",
                                    authorization_issued_at,
                                    expires_at,
                                ),
                            )

                current_lifecycle = (
                    IntentLifecycle(intent["lifecycle"])
                    if intent is not None
                    else lifecycle
                )
                if (
                    current_lifecycle == IntentLifecycle.PAUSED
                    and message_kind == UserMessageKind.FOLLOWUP
                ):
                    raise ValueError("paused_intent_only_accepts_modify_resume_or_close")
                if (
                    message_kind == UserMessageKind.PAUSE
                    and current_lifecycle == IntentLifecycle.PAUSED
                ):
                    raise ValueError("intent_already_paused")
                if (
                    message_kind == UserMessageKind.RESUME
                    and current_lifecycle != IntentLifecycle.PAUSED
                ):
                    raise ValueError("resume_requires_paused_intent")

                directive_lifecycle: IntentLifecycle | None = None
                directive_phase: str | None = None
                if message_kind == UserMessageKind.MODIFY:
                    current_phase = TaskPhase(intent["phase"])
                    if current_lifecycle == IntentLifecycle.AWAITING_USER:
                        directive_lifecycle = (
                            IntentLifecycle.OPEN
                            if current_phase == TaskPhase.FULFILLING
                            else IntentLifecycle.WATCHING
                        )
                    if current_lifecycle != IntentLifecycle.PAUSED:
                        directive_phase = (
                            TaskPhase.FULFILLING.value
                            if current_phase == TaskPhase.FULFILLING
                            else TaskPhase.RECONCILING.value
                        )
                elif message_kind == UserMessageKind.PAUSE:
                    directive_lifecycle = IntentLifecycle.PAUSED
                elif message_kind == UserMessageKind.RESUME:
                    # Pausing initial fulfillment must not bypass the trusted
                    # verifier gate.  Only a task that had already entered its
                    # stewardship/reconciliation phase resumes as WATCHING.
                    current_phase = TaskPhase(intent["phase"])
                    if current_phase == TaskPhase.FULFILLING:
                        directive_lifecycle = IntentLifecycle.OPEN
                        directive_phase = TaskPhase.FULFILLING.value
                    else:
                        directive_lifecycle = IntentLifecycle.WATCHING
                        directive_phase = TaskPhase.RECONCILING.value
                elif message_kind == UserMessageKind.CLOSE:
                    directive_lifecycle = IntentLifecycle.CLOSED

                if directive_id is not None:
                    directive_kwargs: dict[str, Any] = {
                        "session_id": session_id,
                        "intent_id": intent_id,
                        "directive_id": directive_id,
                        "kind": message_kind.value,
                        "text": message_text,
                        "source_message_ref": source_ref,
                        "observed_at": event_time,
                        "normalized_delta": normalized_delta,
                        "supersedes": supersedes,
                        "expected_directive_version": expected_directive_version,
                        "lifecycle": directive_lifecycle,
                        "phase": directive_phase,
                        "updated_at": record_time,
                    }
                    if message_kind == UserMessageKind.CLOSE:
                        directive_kwargs["closure_reason"] = "user_closed"
                    self.store._append_user_directive(db, **directive_kwargs)

                if message_kind in {
                    UserMessageKind.MODIFY,
                    UserMessageKind.PAUSE,
                    UserMessageKind.CLOSE,
                }:
                    dismissal_reason = {
                        UserMessageKind.MODIFY: "intent_modified",
                        UserMessageKind.PAUSE: "intent_paused",
                        UserMessageKind.CLOSE: "intent_closed",
                    }[message_kind]
                    self.store._enqueue_question_dismissals(
                        db,
                        intent_id=intent_id,
                        reason=dismissal_reason,
                        requested_at=record_time,
                    )
                    db.execute(
                        "UPDATE authorizations SET status='revoked' WHERE intent_id=? AND status='active'",
                        (intent_id,),
                    )
                    db.execute(
                        """UPDATE questions SET
                           status=CASE WHEN status='reserved' THEN 'invalidated' ELSE 'dismissed' END,
                           answered_at=?
                           WHERE intent_id=? AND status IN ('reserved','open')""",
                        (record_time, intent_id),
                    )
                if message_kind in {UserMessageKind.PAUSE, UserMessageKind.CLOSE}:
                    self.store._cancel_task_checks_txn(
                        db,
                        intent_id=intent_id,
                        cancelled_at=record_time,
                        reason=(
                            "intent_paused"
                            if message_kind == UserMessageKind.PAUSE
                            else "intent_closed"
                        ),
                    )

                cursor = db.execute(
                    """INSERT INTO events(
                       event_id,session_id,event_type,source,occurred_at,fields_json,visible_to_agent
                       ) VALUES(?,?,?,?,?,?,1)""",
                    (
                        event_id,
                        session_id,
                        event_type,
                        message_source,
                        event_time,
                        encoded_fields,
                    ),
                )
                db.execute(
                    """INSERT INTO history(
                       session_id,message_id,event_id,intent_id,message_kind,source,
                       role,content_json,created_at
                       ) VALUES(?,?,?,?,?,?,?,?,?)""",
                    (
                        session_id,
                        message_id,
                        event_id,
                        intent_id,
                        message_kind.value,
                        message_source,
                        "user",
                        encoded_content,
                        record_time,
                    ),
                )
                self.store._touch_session(db, session_id, record_time)
                persisted_event = db.execute(
                    "SELECT * FROM events WHERE sequence=?",
                    (cursor.lastrowid,),
                ).fetchone()
                created = True

        intent = self.store.get_intent(intent_id)
        if intent.source_message_ref and intent.source_message_ref == source_ref:
            # Validate that an idempotent replay cannot silently refer to a
            # different original instruction after external database tampering.
            if intent.original_request != message_text:
                raise RuntimeError("intent_source_message_mismatch")
        event = self.store._event_from_row(persisted_event)
        # This is deliberately after the Core transaction. Any transport error
        # leaves the question non-authoritative and the durable outbox pending.
        if self.auto_dismissal_recovery_limit > 0:
            try:
                self.recover_pending_question_dismissals(
                    session_id=session_id,
                    limit=self.auto_dismissal_recovery_limit,
                )
            except Exception:
                _LOGGER.exception("question dismissal recovery failed after ingress commit")
        return SessionIngressResult(
            session_id,
            message_id,
            intent_id,
            source_ref,
            event,
            created,
            message_kind,
            authorization_id,
            directive_id,
        )

    @staticmethod
    def _validate_bounded_authorization_scope(scope: Mapping[str, Any]) -> None:
        """Reject empty or wildcard reply grants while preserving scope exactly."""

        validate_bounded_authorization_scope(scope)

    @staticmethod
    def _reply_authorization_id(session_id: str, message_id: str, question_id: str) -> str:
        return "authorization_reply_" + digest({
            "session_id": session_id,
            "message_id": message_id,
            "question_id": question_id,
        })[:40]

    @classmethod
    def _normalize_directive_metadata(
        cls,
        metadata: Mapping[str, Any] | None,
    ) -> dict[str, Any]:
        if metadata is None:
            return {
                "normalized_delta": {},
                "supersedes": (),
                "expected_directive_version": None,
            }
        if not isinstance(metadata, Mapping):
            raise ValueError("directive_metadata_must_be_an_object")
        allowed = {
            "normalized_delta",
            "supersedes",
            "expected_directive_version",
        }
        unknown = set(metadata) - allowed
        if unknown:
            raise ValueError(
                "unsupported_directive_metadata_fields:"
                + ",".join(sorted(str(item) for item in unknown))
            )
        normalized_delta = metadata.get("normalized_delta", {})
        if not isinstance(normalized_delta, Mapping):
            raise ValueError("normalized_delta_must_be_an_object")
        encoded_delta = canonical_json(normalized_delta)
        if len(encoded_delta.encode("utf-8")) > 16_000:
            raise ValueError("normalized_delta_is_too_large")

        raw_supersedes = metadata.get("supersedes", ())
        if (
            isinstance(raw_supersedes, (str, bytes))
            or not isinstance(raw_supersedes, (list, tuple))
            or len(raw_supersedes) > 100
        ):
            raise ValueError("invalid_supersedes")
        supersedes = tuple(
            cls._required_id("superseded_directive_id", value)
            for value in raw_supersedes
        )
        if len(set(supersedes)) != len(supersedes):
            raise ValueError("duplicate_superseded_directive_id")

        expected_version = metadata.get("expected_directive_version")
        if expected_version is not None and (
            isinstance(expected_version, bool)
            or not isinstance(expected_version, int)
            or expected_version < 0
        ):
            raise ValueError("expected_directive_version_must_be_nonnegative_integer")
        return {
            "normalized_delta": dict(normalized_delta),
            "supersedes": supersedes,
            "expected_directive_version": expected_version,
        }

    @classmethod
    def _normalize_task_creation_fields(
        cls,
        *,
        mode: TaskMode | str,
        phase: TaskPhase | str,
        horizon: Mapping[str, Any] | None,
        watch_conditions: tuple[str, ...] | list[str],
        current_constraints: Mapping[str, Any] | None,
    ) -> dict[str, Any]:
        try:
            normalized_mode = TaskMode(mode)
        except ValueError as exc:
            raise ValueError("invalid_task_mode") from exc
        try:
            normalized_phase = TaskPhase(phase)
        except ValueError as exc:
            raise ValueError("invalid_task_phase") from exc
        if horizon is not None and not isinstance(horizon, Mapping):
            raise ValueError("task_horizon_must_be_an_object")
        normalized_horizon = dict(horizon or {})
        expires_at = normalized_horizon.get("expires_at")
        if expires_at is not None and (
            isinstance(expires_at, bool)
            or not isinstance(expires_at, int)
            or expires_at < 0
        ):
            raise ValueError("invalid_task_horizon_expiry")
        if current_constraints is not None and not isinstance(
            current_constraints,
            Mapping,
        ):
            raise ValueError("current_constraints_must_be_an_object")
        normalized_constraints = dict(current_constraints or {})
        if (
            isinstance(watch_conditions, (str, bytes))
            or not isinstance(watch_conditions, (list, tuple))
            or len(watch_conditions) > 1_000
            or not all(
                isinstance(item, str) and item.strip() and len(item.strip()) <= 512
                for item in watch_conditions
            )
        ):
            raise ValueError("invalid_watch_conditions")
        normalized_watch = tuple(dict.fromkeys(
            item.strip() for item in watch_conditions
        ))
        encoded = canonical_json({
            "horizon": normalized_horizon,
            "watch_conditions": normalized_watch,
            "current_constraints": normalized_constraints,
        })
        if len(encoded.encode("utf-8")) > 64_000:
            raise ValueError("task_creation_fields_are_too_large")
        return {
            "mode": normalized_mode,
            "phase": normalized_phase,
            "horizon": normalized_horizon,
            "watch_conditions": normalized_watch,
            "current_constraints": normalized_constraints,
        }

    @staticmethod
    def _required_id(name: str, value: str | None) -> str:
        rendered = str(value or "").strip()
        if not rendered:
            raise ValueError(f"{name} must not be empty")
        if len(rendered) > 512:
            raise ValueError(f"{name} is too long")
        return rendered

    @staticmethod
    def _derived_intent_id(session_id: str, message_id: str) -> str:
        return "intent_" + digest({"session_id": session_id, "message_id": message_id})[:32]

    @staticmethod
    def _derived_directive_id(session_id: str, message_id: str) -> str:
        return "directive_" + digest({
            "session_id": session_id,
            "message_id": message_id,
        })[:40]

    @staticmethod
    def _derived_event_id(session_id: str, message_id: str, event_type: str) -> str:
        return "event_" + digest({
            "session_id": session_id,
            "message_id": message_id,
            "event_type": event_type,
        })[:40]
