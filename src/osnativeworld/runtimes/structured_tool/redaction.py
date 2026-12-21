"""Exact-value redaction helpers for protected tool results."""

from __future__ import annotations

import hashlib
from typing import Any, Iterable, Mapping, Sequence


def normalized_secrets(values: Iterable[Any]) -> tuple[str, ...]:
    return tuple(sorted({
        str(value)
        for value in values
        if isinstance(value, str) and value
    }, key=len, reverse=True))


def secrets_from_public_results(
    results: Sequence[Mapping[str, object]],
) -> tuple[str, ...]:
    values: list[str] = []
    for result in results:
        raw = result.get("_trace_redactions")
        if isinstance(raw, (list, tuple)):
            values.extend(str(item) for item in raw if isinstance(item, str) and item)
    return normalized_secrets(values)


def redact_text(value: str, secrets: Iterable[str]) -> str:
    rendered = str(value)
    for secret in normalized_secrets(secrets):
        label = hashlib.sha256(secret.encode("utf-8")).hexdigest()[:12]
        rendered = rendered.replace(secret, f"[REDACTED:{label}]")
    return rendered


def redact_value(value: Any, secrets: Iterable[str]) -> Any:
    normalized = normalized_secrets(secrets)
    if not normalized:
        return value
    if isinstance(value, str):
        return redact_text(value, normalized)
    if isinstance(value, Mapping):
        return {
            str(key): redact_value(item, normalized)
            for key, item in value.items()
            if str(key) != "_trace_redactions"
        }
    if isinstance(value, tuple):
        return tuple(redact_value(item, normalized) for item in value)
    if isinstance(value, list):
        return [redact_value(item, normalized) for item in value]
    return value


__all__ = [
    "normalized_secrets",
    "redact_text",
    "redact_value",
    "secrets_from_public_results",
]
