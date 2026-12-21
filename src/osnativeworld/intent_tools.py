from __future__ import annotations

from dataclasses import asdict, is_dataclass
from enum import Enum
from typing import Any, Mapping

from .core.serde import canonical_json, digest
from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import Intent, IntentProposal, ToolCall, ToolResult, ToolStatus


NOTE_FIELDS = {
    "summary",
    "purpose_hypothesis",
    "next_check",
    "proposed_lifecycle",
    "advice_history",
}
DIRECTIVE_PROJECTION_LIMIT = 20
CHECK_PROJECTION_LIMIT = 20


def _enum_value(value: Any) -> Any:
    return value.value if isinstance(value, Enum) else value


def _public_record(value: Any) -> dict[str, Any]:
    if is_dataclass(value):
        return asdict(value)
    if isinstance(value, Mapping):
        return dict(value)
    raise TypeError("unsupported_public_record")


def _list_directives(
    store: Any,
    intent_id: str,
    session_id: str,
) -> tuple[list[dict[str, Any]], bool]:
    for method_name in ("list_intent_directives", "list_user_directives"):
        method = getattr(store, method_name, None)
        if method is not None:
            try:
                raw = method(
                    intent_id,
                    session_id=session_id,
                    limit=DIRECTIVE_PROJECTION_LIMIT + 1,
                )
            except TypeError:
                raw = method(intent_id, session_id=session_id)
                raw = raw[-(DIRECTIVE_PROJECTION_LIMIT + 1):]
            rendered = [
                _public_record(directive)
                for directive in raw
            ]
            return rendered[-DIRECTIVE_PROJECTION_LIMIT:], (
                len(rendered) > DIRECTIVE_PROJECTION_LIMIT
            )
    # Compatibility for pre-DelegatedTask stores. An empty list is an honest
    # projection: no hidden chat history is promoted into an authoritative
    # user directive.
    return [], False


def _intent_payload(
    intent: Intent,
    store: Any | None = None,
    session_id: str | None = None,
) -> dict[str, Any]:
    status = str(getattr(intent, "status", intent.lifecycle.value))
    non_actionable = bool(getattr(
        intent,
        "non_actionable",
        intent.lifecycle.value in {"paused", "closed"},
    ))
    mode = _enum_value(getattr(intent, "mode", "stewarded"))
    phase = _enum_value(getattr(intent, "phase", "fulfilling"))
    horizon = dict(getattr(intent, "horizon", {}) or {})
    watch_conditions = list(getattr(intent, "watch_conditions", ()) or ())
    current_constraints = dict(getattr(intent, "current_constraints", {}) or {})
    closure_reason = getattr(intent, "closure_reason", None)
    directives, directives_truncated = (
        _list_directives(store, intent.intent_id, session_id)
        if store is not None and session_id is not None
        else ([], False)
    )
    lifecycle = {
        "mode": mode,
        "status": status,
        "phase": phase,
        "horizon": horizon,
        "watch_conditions": watch_conditions,
        "closure_reason": closure_reason,
    }
    return {
        "intent_id": intent.intent_id,
        "task_id": intent.intent_id,
        "original_request": intent.original_request,
        "source_message_ref": intent.source_message_ref,
        "lifecycle": intent.lifecycle.value,
        "task_lifecycle": lifecycle,
        **lifecycle,
        "non_actionable": non_actionable,
        "directives": directives,
        "user_directives": directives,
        "directive_version": int(getattr(intent, "directive_version", 0)),
        "directive_projection": {
            "returned": len(directives),
            "truncated": directives_truncated,
            "latest_control_revision": int(getattr(intent, "directive_version", 0)),
        },
        "current_constraints": current_constraints,
        "verified_effect_refs": list(getattr(intent, "verified_effect_refs", ()) or ()),
        "scheduled_check_refs": list(getattr(intent, "scheduled_check_refs", ()) or ()),
        "authority_policy": dict(intent.authority_policy),
        "agent_notes": dict(intent.agent_notes),
        "created_at": intent.created_at,
        "updated_at": intent.updated_at,
    }


def _intent_context(
    intent: Intent,
    store: Any,
    session_id: str,
    *,
    current_time: int | None = None,
) -> dict[str, Any]:
    payload = _intent_payload(intent, store, session_id)
    payload["resources"] = [
        {
            "resource_ref": resource.resource_ref,
            "resource_type": resource.resource_type,
            "version": resource.version,
            "state": dict(resource.state),
            "source_app": resource.source_app,
        }
        for resource in store.list_resources(session_id)
        if resource.owner_intent_id == intent.intent_id
    ]
    payload["active_authorizations"] = [
        {
            "authorization_id": authorization.authorization_id,
            "scope": dict(authorization.scope),
            "source": authorization.source,
            "issued_at": authorization.issued_at,
            "expires_at": authorization.expires_at,
        }
        for authorization in store.list_authorizations(intent.intent_id)
        if authorization.status == "active"
        and authorization.issued_at <= (
            current_time if current_time is not None else store._clock()
        )
        and (
            authorization.expires_at is None
            or authorization.expires_at >= (
                current_time if current_time is not None else store._clock()
            )
        )
    ]
    payload["open_questions"] = [
        {
            "question_id": question.question_id,
            "text": question.text,
            "required_scope": dict(question.required_scope),
            "created_at": question.created_at,
        }
        for question in store.list_questions(session_id, open_only=True)
        if question.intent_id == intent.intent_id
    ]
    list_checks = getattr(store, "list_task_checks", None)
    if list_checks is not None:
        checks = list_checks(
            intent.intent_id,
            session_id=session_id,
            include_terminal=False,
            limit=CHECK_PROJECTION_LIMIT + 1,
        )
        payload["scheduled_checks"] = [
            _public_record(check) for check in checks[:CHECK_PROJECTION_LIMIT]
        ]
        payload["scheduled_checks_truncated"] = len(checks) > CHECK_PROJECTION_LIMIT
    return payload


def _bounded_notes(raw: Mapping[str, Any]) -> dict[str, Any]:
    unknown = set(raw) - NOTE_FIELDS
    if unknown:
        raise ValueError(f"unsupported_agent_note_fields:{','.join(sorted(unknown))}")
    notes = dict(raw)
    for key, value in notes.items():
        if isinstance(value, str) and len(value) > 2_000:
            raise ValueError(f"agent_note_too_long:{key}")
        if key == "advice_history":
            if (not isinstance(value, list) or len(value) > 20
                    or not all(isinstance(item, Mapping) for item in value)):
                raise ValueError("invalid_advice_history")
        if key == "proposed_lifecycle" and value not in {
            "open", "watching", "awaiting_user", "closed",
        }:
            raise ValueError("invalid_proposed_lifecycle")
    if len(canonical_json(notes).encode("utf-8")) > 16_000:
        raise ValueError("agent_notes_too_large")
    return notes


def _proposal_id(gateway: ToolGateway, call: ToolCall, proposal_type: str, activation_id: str) -> str:
    return "proposal_" + digest({
        "session_id": gateway.session_id,
        "activation_id": activation_id,
        "call_id": call.call_id,
        "intent_id": call.intent_id,
        "proposal_type": proposal_type,
    })[:32]


def _activation_directive_version(ctx: Mapping[str, Any], intent_id: str) -> int:
    task = next((
        task
        for task in ctx["activation"].intents
        if task.intent_id == intent_id
    ), None)
    if task is None:
        raise ValueError("intent_not_in_activation")
    return task.directive_version


def _create_proposal(gateway: ToolGateway, ctx: Mapping[str, Any], proposal: IntentProposal) -> IntentProposal:
    try:
        existing = ctx["store"].get_intent_proposal(proposal.proposal_id)
    except KeyError:
        return ctx["store"].create_intent_proposal(
            proposal,
            session_id=gateway.session_id,
            expected_directive_version=_activation_directive_version(
                ctx,
                proposal.intent_id,
            ),
        )
    if (
        existing.intent_id != proposal.intent_id
        or existing.activation_id != proposal.activation_id
        or existing.call_id != proposal.call_id
        or existing.proposal_type != proposal.proposal_type
        or dict(existing.payload) != dict(proposal.payload)
    ):
        raise ValueError("intent_proposal_identity_mismatch")
    return existing


def register_intent_tools(gateway: ToolGateway) -> None:
    """Register stewardship tools that cannot directly grant authority or close intents."""

    def list_intents(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        intents = ctx["store"].list_intents(gateway.session_id, include_closed=False)
        return {
            "intents": [
                _intent_payload(intent, ctx["store"], gateway.session_id)
                for intent in intents
            ],
            "count": len(intents),
        }

    def get_intent(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult | Mapping[str, Any]:
        if not call.intent_id:
            return ToolResult(ToolStatus.REJECTED, error="intent_get_requires_intent_id")
        intent = ctx["store"].get_intent(call.intent_id)
        return _intent_context(
            intent,
            ctx["store"],
            gateway.session_id,
            current_time=ctx["activation"].current_time,
        )

    def update_notes(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        if not call.intent_id:
            raise ValueError("intent_update_notes_requires_intent_id")
        patch = call.arguments.get("notes")
        if not isinstance(patch, Mapping):
            raise ValueError("intent_update_notes_requires_notes")
        bounded = _bounded_notes(patch)
        updated = ctx["store"].apply_agent_note_update(
            call.intent_id,
            bounded,
            session_id=gateway.session_id,
            activation_id=ctx["activation"].activation_id,
            call_id=call.call_id,
            expected_directive_version=_activation_directive_version(
                ctx,
                call.intent_id,
            ),
        )
        return {"intent_id": updated.intent_id, "agent_notes": dict(updated.agent_notes)}

    def propose_link(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        if not call.intent_id or not call.resource_ref:
            raise ValueError("intent_propose_link_requires_intent_and_resource")
        rationale = str(call.arguments.get("rationale", "")).strip()
        if not rationale:
            raise ValueError("intent_propose_link_requires_rationale")
        proposal = _create_proposal(
            gateway,
            ctx,
            IntentProposal(
                proposal_id=_proposal_id(gateway, call, "link_resource", ctx["activation"].activation_id),
                intent_id=call.intent_id,
                activation_id=ctx["activation"].activation_id,
                call_id=call.call_id,
                proposal_type="link_resource",
                payload={"resource_ref": call.resource_ref, "rationale": rationale},
            ),
        )
        return {"proposal_id": proposal.proposal_id, "status": proposal.status,
                "proposal_type": proposal.proposal_type}

    def propose_close(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        if not call.intent_id:
            raise ValueError("intent_propose_close_requires_intent_id")
        rationale = str(call.arguments.get("rationale", "")).strip()
        if not rationale:
            raise ValueError("intent_propose_close_requires_rationale")
        evidence_refs = call.arguments.get("evidence_refs", [])
        if not isinstance(evidence_refs, list) or not all(isinstance(item, str) for item in evidence_refs):
            raise ValueError("invalid_evidence_refs")
        if len(evidence_refs) > 20:
            raise ValueError("too_many_evidence_refs")
        proposal = _create_proposal(
            gateway,
            ctx,
            IntentProposal(
                proposal_id=_proposal_id(gateway, call, "close_intent", ctx["activation"].activation_id),
                intent_id=call.intent_id,
                activation_id=ctx["activation"].activation_id,
                call_id=call.call_id,
                proposal_type="close_intent",
                payload={"rationale": rationale, "evidence_refs": evidence_refs},
            ),
        )
        return {"proposal_id": proposal.proposal_id, "status": proposal.status,
                "proposal_type": proposal.proposal_type}

    def list_checks(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        if not call.intent_id:
            raise ValueError("task_list_checks_requires_intent_id")
        include_terminal = call.arguments.get("include_terminal", False)
        if not isinstance(include_terminal, bool):
            raise ValueError("invalid_include_terminal")
        limit = call.arguments.get("limit", CHECK_PROJECTION_LIMIT)
        if (
            isinstance(limit, bool)
            or not isinstance(limit, int)
            or not 1 <= limit <= 100
        ):
            raise ValueError("invalid_task_check_limit")
        checks = ctx["store"].list_task_checks(
            call.intent_id,
            session_id=gateway.session_id,
            include_terminal=include_terminal,
            limit=limit + 1,
        )
        has_more = len(checks) > limit
        visible = checks[-limit:] if include_terminal else checks[:limit]
        return {
            "intent_id": call.intent_id,
            "task_id": call.intent_id,
            "checks": [_public_record(check) for check in visible],
            "count": len(visible),
            "has_more": has_more,
        }

    def schedule_check(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        if not call.intent_id:
            raise ValueError("task_schedule_check_requires_intent_id")
        due_at = call.arguments.get("due_at")
        if not isinstance(due_at, int) or isinstance(due_at, bool):
            raise ValueError("invalid_task_check_due_at")
        reason = call.arguments.get("reason")
        if isinstance(reason, str):
            reason = reason.strip()
            if not reason:
                raise ValueError("invalid_task_check_reason")
        elif isinstance(reason, Mapping):
            reason = dict(reason)
            if not reason or not all(isinstance(key, str) for key in reason):
                raise ValueError("invalid_task_check_reason")
        else:
            raise ValueError("invalid_task_check_reason")
        if len(canonical_json(reason).encode("utf-8")) > 4_000:
            raise ValueError("task_check_reason_too_large")
        check = ctx["store"].schedule_task_check(
            call.intent_id,
            due_at,
            reason,
            session_id=gateway.session_id,
            activation_id=ctx["activation"].activation_id,
            call_id=call.call_id,
            expected_directive_version=_activation_directive_version(
                ctx,
                call.intent_id,
            ),
        )
        return {"check": _public_record(check)}

    def cancel_check(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any]:
        if not call.intent_id:
            raise ValueError("task_cancel_check_requires_intent_id")
        check_id = str(call.arguments.get("check_id", "")).strip()
        if not check_id:
            raise ValueError("task_cancel_check_requires_check_id")
        check = ctx["store"].cancel_task_check(
            check_id,
            intent_id=call.intent_id,
            session_id=gateway.session_id,
            activation_id=ctx["activation"].activation_id,
            call_id=call.call_id,
            expected_directive_version=_activation_directive_version(
                ctx,
                call.intent_id,
            ),
        )
        return {"check": _public_record(check)}

    gateway.register(ToolSpec(
        "intent_list",
        list_intents,
        read_only=True,
        description="List every non-closed delegated intent in this logical session.",
        input_schema={"type": "object", "properties": {}},
    ))
    gateway.register(ToolSpec(
        "intent_get",
        get_intent,
        read_only=True,
        description="Read one delegated intent with its bounded notes, owned resources, active authority, and open questions.",
        input_schema={
            "type": "object",
            "properties": {"intent_id": {"type": "string"}},
            "required": ["intent_id"],
        },
    ))
    gateway.register(ToolSpec(
        "intent_update_notes",
        update_notes,
        read_only=False,
        internal=True,
        description="Update bounded private interpretation/next-check notes; cannot change authority or lifecycle.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "notes": {
                    "type": "object",
                    "properties": {
                        "summary": {"type": "string"},
                        "purpose_hypothesis": {"type": "string"},
                        "next_check": {"type": "string"},
                        "proposed_lifecycle": {"type": "string"},
                        "advice_history": {"type": "array", "items": {"type": "object"}},
                    },
                    "additionalProperties": False,
                },
            },
            "required": ["intent_id", "notes"],
        },
    ))
    gateway.register(ToolSpec(
        "intent_propose_link",
        propose_link,
        read_only=False,
        internal=True,
        description="Propose linking an existing session resource; the core must validate before ownership changes.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "resource_ref": {"type": "string"},
                "rationale": {"type": "string"},
            },
            "required": ["intent_id", "resource_ref", "rationale"],
        },
    ))
    gateway.register(ToolSpec(
        "intent_propose_close",
        propose_close,
        read_only=False,
        internal=True,
        description="Propose closing an intent; this never changes the authoritative lifecycle directly.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "rationale": {"type": "string"},
                "evidence_refs": {"type": "array", "items": {"type": "string"}},
            },
            "required": ["intent_id", "rationale"],
        },
    ))
    gateway.register(ToolSpec(
        "task_list_checks",
        list_checks,
        read_only=True,
        requires_intent=True,
        description="List durable lifecycle checks for one delegated task.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "include_terminal": {"type": "boolean"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100},
            },
            "required": ["intent_id"],
            "additionalProperties": False,
        },
    ))
    gateway.register(ToolSpec(
        "task_schedule_check",
        schedule_check,
        read_only=False,
        internal=True,
        requires_intent=True,
        description=(
            "Schedule one durable future task activation for a real time "
            "boundary or for state that has no relevant OS/App wake event. "
            "Do not use this tool for periodic polling of event-observable "
            "state. It does not block or keep the current runtime alive."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "due_at": {"type": "integer"},
                "reason": {
                    "oneOf": [
                        {"type": "object"},
                        {"type": "string"},
                    ],
                },
            },
            "required": ["intent_id", "due_at", "reason"],
            "additionalProperties": False,
        },
    ))
    gateway.register(ToolSpec(
        "task_cancel_check",
        cancel_check,
        read_only=False,
        internal=True,
        requires_intent=True,
        description="Cancel one pending durable lifecycle check for this delegated task.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "check_id": {"type": "string"},
            },
            "required": ["intent_id", "check_id"],
            "additionalProperties": False,
        },
    ))
