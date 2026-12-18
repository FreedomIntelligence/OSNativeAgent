from __future__ import annotations

from typing import Any, Mapping, Protocol

from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import ToolCall, ToolResult, ToolStatus


class SystemStateBridge(Protocol):
    def get_state(self, *, timeout_seconds: float = 30.0) -> dict[str, Any]: ...


def _read_state(
    bridge: SystemStateBridge,
    *,
    timeout_seconds: float = 30.0,
) -> Mapping[str, Any] | ToolResult:
    try:
        state = bridge.get_state(timeout_seconds=timeout_seconds)
    except TypeError as exc:
        if "timeout_seconds" not in str(exc):
            raise
        # Deterministic test bridges and legacy local adapters may not yet
        # accept the timeout keyword; the real Android bridge always does.
        state = bridge.get_state()
    if state.get("ok") is True:
        return state
    error = str(state.get("error") or "system_state_unavailable")
    status = ToolStatus.REJECTED if error.endswith("permission_denied") else ToolStatus.TEMPORARY_ERROR
    return ToolResult(status, error=error, retryable=status == ToolStatus.TEMPORARY_ERROR)


def _select(state: Mapping[str, Any], *fields: str) -> dict[str, Any]:
    return {field: state[field] for field in fields if field in state}


def register_system_tools(gateway: ToolGateway, bridge: SystemStateBridge) -> None:
    """Register narrow, real Android framework observations.

    Each result is filtered before it reaches the model. In particular, the
    location tool is separately authorized so an ordinary battery/network read
    cannot accidentally disclose coordinates returned by the trusted bridge.
    """

    def time_state(_call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = _read_state(bridge, timeout_seconds=float(_ctx["timeout_seconds"]))
        if isinstance(state, ToolResult):
            return state
        return _select(state, "observed_at", "timezone_id")

    def network_state(_call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = _read_state(bridge, timeout_seconds=float(_ctx["timeout_seconds"]))
        if isinstance(state, ToolResult):
            return state
        return _select(
            state,
            "observed_at",
            "network_available",
            "network_validated",
            "network_transports",
            "airplane_mode",
            "wifi_enabled",
        )

    def battery_state(_call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = _read_state(bridge, timeout_seconds=float(_ctx["timeout_seconds"]))
        if isinstance(state, ToolResult):
            return state
        return _select(state, "observed_at", "battery_level", "battery_charging")

    def permission_state(_call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = _read_state(bridge, timeout_seconds=float(_ctx["timeout_seconds"]))
        if isinstance(state, ToolResult):
            return state
        return _select(
            state,
            "observed_at",
            "location_enabled",
            "location_permission",
            "notification_permission",
            "notifications_enabled",
        )

    def location_state(_call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = _read_state(bridge, timeout_seconds=float(_ctx["timeout_seconds"]))
        if isinstance(state, ToolResult):
            return state
        return _select(
            state,
            "observed_at",
            "location_enabled",
            "location_permission",
            "location_available",
            "latitude",
            "longitude",
            "accuracy_meters",
            "location_provider",
            "location_observed_at",
        )

    def focus_state(_call: ToolCall, _ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        state = _read_state(bridge, timeout_seconds=float(_ctx["timeout_seconds"]))
        if isinstance(state, ToolResult):
            return state
        return _select(state, "observed_at", "focus_active", "focus_profile", "interruption_filter")

    intent_schema = {
        "type": "object",
        "properties": {"intent_id": {"type": "string"}},
        "required": ["intent_id"],
    }
    android_read_metadata = {
        "route": "android_framework",
        "risk": "R0",
        "execution_mode": "typed_direct",
        # The current host reaches the fixed provider contract through the
        # Host-evaluator research transport.  Do not mislabel it as a deployed Agent
        # app UID even though the values themselves come from framework APIs.
        "execution_identity": "trusted_research_instrumentation",
        "fallback_policy": "never",
        "verification": "framework_readback",
    }
    gateway.register(ToolSpec(
        "os_get_time",
        time_state,
        requires_intent=True,
        description="Read the real Android device wall-clock timestamp and timezone.",
        input_schema=intent_schema,
        **android_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_network_state",
        network_state,
        requires_intent=True,
        description=(
            "Read current Android connectivity, validation, transport, airplane, "
            "and Wi-Fi state. network_available means Android has an active, "
            "unsuspended network advertising the INTERNET capability; "
            "network_validated separately means Android has validated external "
            "Internet connectivity. Preserve both facts and verify the relevant "
            "App's visible online/offline state when its own readiness matters."
        ),
        input_schema=intent_schema,
        **android_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_battery_state",
        battery_state,
        requires_intent=True,
        description="Read current Android battery percentage and charging state.",
        input_schema=intent_schema,
        **android_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_permission_state",
        permission_state,
        requires_intent=True,
        description="Read bounded Android permission/provider availability without disclosing coordinates.",
        input_schema=intent_schema,
        **android_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_location_state",
        location_state,
        requires_authorization=True,
        requires_intent=True,
        description="Read current Android location state and coordinates; explicit intent-scoped authorization is required.",
        input_schema=intent_schema,
        **(android_read_metadata | {"risk": "R1"}),
    ))
    gateway.register(ToolSpec(
        "os_get_focus_state",
        focus_state,
        requires_intent=True,
        description="Read Android interruption-filter / focus state.",
        input_schema=intent_schema,
        **android_read_metadata,
    ))
