"""Bounded observation of Android Storage Access Framework document grants.

The model receives opaque DocumentRefs and minimal user-visible metadata. Raw
content URIs, filesystem paths, provider identities, file contents, and direct
read/write primitives deliberately remain below this contract.
"""

from __future__ import annotations

import hashlib
import json
import re
import struct
from typing import Any, Mapping, Protocol

from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import ToolCall, ToolResult, ToolStatus


class DocumentGrantBridge(Protocol):
    def list_document_grants(
        self, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


_DOCUMENT_REF = re.compile(r"document_[0-9a-f]{64}")
_SHA256 = re.compile(r"[0-9a-f]{64}")
_SET_DIGEST_SCHEMA = "osnative-document-current-set.v1"
_RESEARCH_IDENTITY = "trusted_research_instrumentation"
_VERIFICATION = "android_persisted_uri_permission_current_set"
_MAX_DOCUMENTS = 500


def _length_prefixed_digest(values: list[str]) -> str:
    digest = hashlib.sha256()
    for value in values:
        encoded = value.encode("utf-8")
        digest.update(struct.pack(">I", len(encoded)))
        digest.update(encoded)
    return digest.hexdigest()


def _current_set_digest(document_refs: list[str]) -> str:
    return _length_prefixed_digest(
        [_SET_DIGEST_SCHEMA, *sorted(document_refs)],
    )


def _integer(value: Any, *, field: str, minimum: int = 0) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise RuntimeError(f"invalid_document_{field}")
    return value


def _string(value: Any, *, field: str, maximum: int) -> str:
    if (
        not isinstance(value, str)
        or len(value) > maximum
        or "\x00" in value
    ):
        raise RuntimeError(f"invalid_document_{field}")
    return value


def _bridge_call(
    bridge: DocumentGrantBridge,
    *,
    timeout_seconds: float,
) -> Mapping[str, Any]:
    try:
        result = bridge.list_document_grants(timeout_seconds=timeout_seconds)
    except TypeError as exc:
        if "timeout_seconds" not in str(exc):
            raise
        result = bridge.list_document_grants()
    if not isinstance(result, Mapping):
        raise RuntimeError("invalid_document_bridge_response")
    return result


def _parse_document_grants(result: Mapping[str, Any]) -> dict[str, Any] | ToolResult:
    if result.get("ok") is not True:
        error = str(result.get("error") or "document_grants_unavailable")
        status = (
            ToolStatus.REJECTED
            if error.endswith("permission_denied")
            else ToolStatus.TEMPORARY_ERROR
        )
        return ToolResult(
            status,
            data=dict(result),
            error=error,
            retryable=status == ToolStatus.TEMPORARY_ERROR,
        )
    if str(result.get("execution_mode", "")) != "typed_direct":
        raise RuntimeError("document_list_execution_mode_mismatch")
    if str(result.get("execution_identity", "")) != _RESEARCH_IDENTITY:
        raise RuntimeError("document_list_execution_identity_mismatch")
    if str(result.get("verification", "")) != _VERIFICATION:
        raise RuntimeError("document_list_verification_mismatch")

    raw = result.get("documents", result.get("documents_json"))
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_documents_json") from exc
    if not isinstance(raw, list) or len(raw) > _MAX_DOCUMENTS:
        raise RuntimeError("invalid_documents_json")

    documents: list[dict[str, Any]] = []
    refs: list[str] = []
    for item in raw:
        if not isinstance(item, Mapping):
            raise RuntimeError("invalid_document_item")
        document_ref = item.get("document_ref")
        if (
            not isinstance(document_ref, str)
            or _DOCUMENT_REF.fullmatch(document_ref) is None
        ):
            raise RuntimeError("invalid_document_ref")
        if document_ref in refs:
            raise RuntimeError("duplicate_document_ref")
        refs.append(document_ref)
        mode = _string(item.get("mode"), field="mode", maximum=16)
        if mode not in {"open", "create"}:
            raise RuntimeError("invalid_document_mode")
        can_read = item.get("can_read")
        can_write = item.get("can_write")
        verified_present = item.get("verified_present")
        if not isinstance(can_read, bool) or not isinstance(can_write, bool):
            raise RuntimeError("invalid_document_permission_flags")
        if verified_present is not True:
            raise RuntimeError("document_not_verified_present")
        size_bytes = item.get("size_bytes")
        if size_bytes is not None:
            size_bytes = _integer(size_bytes, field="size_bytes")

        # Rebuild from a strict allow-list so URI/provider/internal metadata
        # cannot leak if the bridge or Android provider accidentally adds it.
        public = {
            "document_ref": document_ref,
            "display_name": _string(
                item.get("display_name"), field="display_name", maximum=160,
            ),
            "mime_type": _string(
                item.get("mime_type"), field="mime_type", maximum=127,
            ),
            "mode": mode,
            "acquired_at": _integer(
                item.get("acquired_at"), field="acquired_at", minimum=1,
            ),
            "can_read": can_read,
            "can_write": can_write,
            "verified_present": True,
        }
        if size_bytes is not None:
            public["size_bytes"] = size_bytes
        documents.append(public)

    observed_at = _integer(result.get("observed_at"), field="observed_at", minimum=1)
    count = _integer(result.get("count"), field="count")
    if count != len(documents):
        raise RuntimeError("document_count_mismatch")
    current_set_digest = str(result.get("current_set_digest", ""))
    if _SHA256.fullmatch(current_set_digest) is None:
        raise RuntimeError("invalid_document_current_set_digest")
    if current_set_digest != _current_set_digest(refs):
        raise RuntimeError("document_current_set_digest_mismatch")
    return {
        "observed_at": observed_at,
        "count": count,
        "current_set_digest": current_set_digest,
        "documents": documents,
        "authority": "android_user_granted_document_presence",
        "task_effect_proof": False,
        "execution_mode": "typed_direct",
        "execution_identity": _RESEARCH_IDENTITY,
        "verification": _VERIFICATION,
    }


def register_document_tools(
    gateway: ToolGateway,
    bridge: DocumentGrantBridge,
) -> None:
    def list_grants(
        _call: ToolCall,
        ctx: Mapping[str, Any],
    ) -> Mapping[str, Any] | ToolResult:
        result = _bridge_call(
            bridge,
            timeout_seconds=float(ctx["timeout_seconds"]),
        )
        return _parse_document_grants(result)

    gateway.register(ToolSpec(
        "os_file_list_grants",
        list_grants,
        requires_intent=True,
        description=(
            "List the Android SAF documents the user has already selected for the Harness. "
            "Returns opaque DocumentRefs and bounded metadata only—never a content URI, path, "
            "provider identity, or file contents. verified_present proves only that the persisted "
            "grant currently exists; it does not prove document contents or a task outcome."
        ),
        input_schema={
            "type": "object",
            "properties": {"intent_id": {"type": "string"}},
            "required": ["intent_id"],
        },
        route="android_storage_access_framework",
        risk="R1",
        execution_mode="typed_direct",
        execution_identity=_RESEARCH_IDENTITY,
        fallback_policy="never",
        verification=_VERIFICATION,
    ))
