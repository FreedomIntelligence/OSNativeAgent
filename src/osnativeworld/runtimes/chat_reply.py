"""Provider response compatibility, independent of user and task semantics."""
from typing import Any, Mapping


def tool_call_fields(message: Mapping[str, Any]) -> tuple[Any, Any]:
    """Treat an explicit empty modern call list as absence; keep malformed values.

    Return fields without changing the provider response saved in raw traces.
    Consumers still validate real calls and their own content schema.
    """
    calls = message.get("tool_calls")
    if isinstance(calls, list) and not calls:
        calls = None
    return calls, message.get("function_call")
