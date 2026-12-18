"""OS/Core-owned Personal Profile capabilities with scoped disclosure.

The model may discover which fields exist without seeing their values. Raw
values are released only through an exact, one-shot user approval. The durable
observation and disclosure ledgers retain field names and hashes, never the raw
values themselves.
"""

from __future__ import annotations

import hashlib
from typing import Any, Mapping

from .core.intent_store import IntentStore
from .core.serde import digest
from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import ProfileDisclosure, ToolCall, ToolResult, ToolStatus


_MAX_DISCLOSED_FIELDS = 8


def _bounded_text(name: str, value: Any, *, maximum: int) -> str:
    rendered = str(value).strip()
    if not rendered:
        raise ValueError(f"{name}_must_not_be_empty")
    if len(rendered) > maximum:
        raise ValueError(f"{name}_is_too_long")
    return rendered


def _requested_fields(value: Any) -> tuple[str, ...]:
    if isinstance(value, (str, bytes)) or not isinstance(value, (list, tuple)):
        raise ValueError("profile_fields_must_be_an_array")
    fields = tuple(dict.fromkeys(str(item).strip() for item in value))
    if not 1 <= len(fields) <= _MAX_DISCLOSED_FIELDS:
        raise ValueError("profile_fields_count_out_of_range")
    for field_name in fields:
        IntentStore._profile_field_name(field_name)
    return fields


def provision_profile(store: IntentStore, document: Mapping[str, Any]) -> int:
    """Import one trusted, private profile document outside the model plane."""

    profile_id = _bounded_text(
        "profile_id", document.get("profile_id", "primary"), maximum=128
    )
    raw_fields = document.get("fields")
    if not isinstance(raw_fields, list) or not raw_fields:
        raise ValueError("profile_document_fields_must_be_a_non_empty_array")
    if len(raw_fields) > 64:
        raise ValueError("profile_document_has_too_many_fields")
    seen: set[str] = set()
    for raw in raw_fields:
        if not isinstance(raw, Mapping):
            raise ValueError("profile_document_field_must_be_an_object")
        allowed = {"field_name", "value", "sensitivity", "source", "verified"}
        if set(raw) - allowed:
            raise ValueError("profile_document_field_has_unknown_keys")
        field_name = IntentStore._profile_field_name(raw.get("field_name", ""))
        if field_name in seen:
            raise ValueError("profile_document_field_is_duplicated")
        seen.add(field_name)
        store.upsert_profile_field(
            profile_id=profile_id,
            field_name=field_name,
            value=str(raw.get("value", "")),
            sensitivity=str(raw.get("sensitivity", "personal")),
            source=str(raw.get("source", "user_provisioned")),
            verified=raw.get("verified", False),
        )
    return len(seen)


def register_profile_tools(gateway: ToolGateway) -> None:
    def list_fields(_call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        store: IntentStore = ctx["store"]
        fields = store.list_profile_fields("primary")
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data={
                "profile_id": "primary",
                "field_count": len(fields),
                "fields": [
                    {
                        "field_name": field.field_name,
                        "sensitivity": field.sensitivity,
                        "source": field.source,
                        "verified": field.verified,
                        "updated_at": field.updated_at,
                    }
                    for field in fields
                ],
                "values_included": False,
            },
        )

    gateway.register(ToolSpec(
        "os_profile_list_fields",
        list_fields,
        read_only=True,
        side_effect=False,
        requires_authorization=False,
        route="os_personal_profile",
        requires_intent=True,
        risk="R0",
        execution_mode="typed_direct",
        execution_identity="agent_core",
        fallback_policy="never",
        verification="observation_receipt_without_values",
        description=(
            "List available OS Personal Profile field names and sensitivity metadata. "
            "This never returns field values. Use it to request only the minimum fields "
            "needed for the current user task."
        ),
        input_schema={
            "type": "object",
            "properties": {"intent_id": {"type": "string"}},
            "required": ["intent_id"],
            "additionalProperties": False,
        },
    ))

    def read_fields(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        store: IntentStore = ctx["store"]
        activation = ctx.get("activation")
        authorization_id = str(ctx.get("authorization_id") or "").strip()
        if activation is None:
            return ToolResult(ToolStatus.REJECTED, error="missing_activation")
        if not call.intent_id or not authorization_id:
            return ToolResult(
                ToolStatus.REJECTED,
                error="profile_read_requires_consumed_authorization",
            )
        try:
            names = _requested_fields(call.arguments.get("fields"))
            purpose = _bounded_text(
                "profile_purpose", call.arguments.get("purpose"), maximum=500
            )
            destination = _bounded_text(
                "profile_destination", call.arguments.get("destination"), maximum=300
            )
            available = {
                field.field_name: field
                for field in store.list_profile_fields("primary")
            }
            missing = [name for name in names if name not in available]
            if missing:
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="profile_fields_not_found:" + ",".join(missing),
                )
            selected = [available[name] for name in names]
            value_digests = {
                field.field_name: hashlib.sha256(
                    field.value.encode("utf-8")
                ).hexdigest()
                for field in selected
            }
            disclosure_id = "profile_disclosure_" + digest({
                "activation_id": activation.activation_id,
                "call_id": call.call_id,
                "intent_id": call.intent_id,
                "fields": names,
                "authorization_id": authorization_id,
            })[:32]
            disclosed_at = store.next_causal_time()
            disclosure = ProfileDisclosure(
                disclosure_id=disclosure_id,
                profile_id="primary",
                intent_id=call.intent_id,
                activation_id=activation.activation_id,
                call_id=call.call_id,
                field_names=names,
                purpose=purpose,
                destination=destination,
                authorization_id=authorization_id,
                value_digests=value_digests,
                disclosed_at=disclosed_at,
            )
            store.record_profile_disclosure(
                disclosure,
                session_id=gateway.session_id,
            )
            values = {
                field.field_name: {
                    "value": field.value,
                    "sensitivity": field.sensitivity,
                    "source": field.source,
                    "verified": field.verified,
                }
                for field in selected
            }
            audit_facts = {
                "profile_id": "primary",
                "disclosure_id": disclosure_id,
                "field_names": list(names),
                "purpose": purpose,
                "destination": destination,
                "value_sha256": value_digests,
                "authorization_id": authorization_id,
                "raw_values_persisted": False,
            }
            return ToolResult(
                ToolStatus.SUCCEEDED,
                data={
                    "profile_id": "primary",
                    "disclosure_id": disclosure_id,
                    "purpose": purpose,
                    "destination": destination,
                    "fields": values,
                },
                receipt_data=audit_facts,
                trace_redactions=tuple(field.value for field in selected),
            )
        except (KeyError, ValueError) as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))

    gateway.register(ToolSpec(
        "os_profile_read_fields",
        read_fields,
        read_only=True,
        side_effect=False,
        requires_authorization=True,
        protected_data=True,
        route="os_personal_profile",
        requires_intent=True,
        risk="R1",
        execution_mode="typed_direct",
        execution_identity="agent_core",
        fallback_policy="never",
        verification="scoped_disclosure_receipt",
        description=(
            "Read a minimal set of OS Personal Profile values for one stated purpose "
            "and destination. Requires an exact one-shot user approval whose arguments "
            "match this call. Values are returned to this activation only; durable "
            "receipts and traces retain hashes instead of raw values."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "fields": {
                    "type": "array",
                    "items": {"type": "string"},
                    "minItems": 1,
                    "maxItems": _MAX_DISCLOSED_FIELDS,
                },
                "purpose": {"type": "string", "maxLength": 500},
                "destination": {"type": "string", "maxLength": 300},
            },
            "required": ["intent_id", "fields", "purpose", "destination"],
            "additionalProperties": False,
        },
    ))


__all__ = ["provision_profile", "register_profile_tools"]
