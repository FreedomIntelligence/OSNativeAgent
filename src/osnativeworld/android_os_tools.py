"""Model-visible tools for the generic Android OS-native Agent body.

The schemas expose stable user/device capabilities only.  They never expose an
ADB binary, host shell, arbitrary Android component, or App database interface.
The generic Activity-Intent tool accepts an action but cannot address a
component, service, or broadcast and requires exact user authorization. Every
call still passes through ``ToolGateway`` and the activation's frozen manifest.
"""

from __future__ import annotations

from typing import Any, Mapping, Protocol

from .android_app_registry import AndroidAppIdentity, AndroidAppRegistry
from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import ToolCall, ToolResult, ToolStatus


class AndroidOSController(Protocol):
    app_registry: AndroidAppRegistry | None

    def list_installed_apps(
        self, *, include_system: bool = False, max_results: int = 200,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def get_app_info(
        self, package_name: str, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def get_foreground_app(
        self, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def get_screen_state(
        self, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def capture_screenshot(
        self, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def get_accessibility_hierarchy(
        self, *, max_nodes: int = 200, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def open_app(
        self, *, operation_id: str, app_name: str = "", app_id: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def stop_app(
        self, *, operation_id: str, app_name: str = "", app_id: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def start_activity_intent(
        self, *, operation_id: str, action: str, data_uri: str = "",
        mime_type: str = "", app_id: str = "",
        string_extras: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_screen_state(
        self, *, operation_id: str, state: str, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def press_system_key(
        self, *, operation_id: str, key: str, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def open_intent_surface(
        self, *, operation_id: str, surface: str, uri: str = "",
        app_id: str = "", query: str = "", phone_number: str = "",
        email: str = "", subject: str = "", body: str = "", text: str = "",
        title: str = "", location: str = "", display_name: str = "",
        start_time: int | None = None, end_time: int | None = None,
        start_time_iso: str = "", end_time_iso: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def tap(
        self, *, operation_id: str, x: int | None = None, y: int | None = None,
        resource_id: str = "", node_id: int | None = None,
        hierarchy_sha256: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def tap_normalized(
        self, *, operation_id: str, x: int, y: int,
        resource_id: str = "", node_id: int | None = None,
        hierarchy_sha256: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def type_text(
        self, *, operation_id: str, text: str, node_id: int | None = None,
        hierarchy_sha256: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def swipe(
        self, *, operation_id: str, x1: int, y1: int, x2: int, y2: int,
        duration_ms: int = 350, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def swipe_normalized(
        self, *, operation_id: str, x1: int, y1: int, x2: int, y2: int,
        duration_ms: int = 350, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def back(
        self, *, operation_id: str, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def open_notification_shade(
        self, *, operation_id: str, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def scroll_notification_shade(
        self, *, operation_id: str, direction: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def close_notification_shade(
        self, *, operation_id: str, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def open_document_picker(
        self, *, operation_id: str, mode: str, mime_type: str,
        suggested_name: str = "", timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def open_document_manager(
        self, *, operation_id: str, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def open_clock(
        self, *, operation_id: str, surface: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_alarm(
        self, *, operation_id: str, hour: int, minute: int, message: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def set_timer(
        self, *, operation_id: str, seconds: int, message: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


_INTENT_PROPERTY = {"intent_id": {"type": "string"}}
_INTENT_REQUIRED = ["intent_id"]
_SURFACES = [
    "settings",
    "wifi_settings",
    "bluetooth_settings",
    "notification_settings",
    "app_details_settings",
    "browser",
    "map_search",
    "dialer",
    "sms_composer",
    "email_composer",
    "contact_insert",
    "calendar_insert",
    "share_text",
]

# The GUI baseline without Accessibility may use public Intents only as ordinary
# navigation entry points.  Composer/editor/share surfaces remain an
# OS-native capability because they carry structured business content into a
# target surface.  This map is used by both the model schema and the handler's
# independent enforcement path.
_GUI_NAVIGATION_SURFACE_FIELDS = {
    "settings": frozenset({"app_id"}),
    "wifi_settings": frozenset({"app_id"}),
    "bluetooth_settings": frozenset({"app_id"}),
    "notification_settings": frozenset({"app_id"}),
    "app_details_settings": frozenset({"app_id"}),
    "browser": frozenset({"uri"}),
    "map_search": frozenset({"query"}),
    "dialer": frozenset({"phone_number"}),
}
_GUI_NAVIGATION_SURFACES = tuple(sorted(_GUI_NAVIGATION_SURFACE_FIELDS))


def _schema(properties: Mapping[str, Any], required: list[str]) -> dict[str, Any]:
    return {
        "type": "object",
        "properties": dict(_INTENT_PROPERTY) | dict(properties),
        "required": list(dict.fromkeys(_INTENT_REQUIRED + required)),
        "additionalProperties": False,
    }


def _bridge_read(
    bridge: AndroidOSController,
    method_name: str,
    ctx: Mapping[str, Any],
    **kwargs: Any,
) -> Mapping[str, Any] | ToolResult:
    result = _invoke_bridge_read(bridge, method_name, ctx, **kwargs)
    if result.get("ok") is True:
        return result
    return _bridge_read_failure(result)


def _invoke_bridge_read(
    bridge: AndroidOSController,
    method_name: str,
    ctx: Mapping[str, Any],
    **kwargs: Any,
) -> dict[str, Any]:
    method = getattr(bridge, method_name)
    try:
        result = method(
            timeout_seconds=float(ctx["timeout_seconds"]),
            **kwargs,
        )
    except TypeError as exc:
        if "timeout_seconds" not in str(exc):
            raise
        result = method(**kwargs)
    if not isinstance(result, Mapping):
        raise RuntimeError("invalid_android_os_bridge_response")
    return dict(result)


def _bridge_read_failure(
    result: Mapping[str, Any],
    *,
    data: Mapping[str, Any] | None = None,
) -> ToolResult:
    error = str(result.get("error") or "android_os_observation_unavailable")
    rejected = (
        error.startswith("invalid_")
        or error.endswith("_out_of_range")
        or error in {
            "app_not_installed",
            "foreground_activity_unavailable",
            "max_nodes_out_of_range",
            "max_results_out_of_range",
        }
    )
    return ToolResult(
        ToolStatus.REJECTED if rejected else ToolStatus.TEMPORARY_ERROR,
        data=dict(result if data is None else data),
        error=error,
        retryable=not rejected,
    )


def _app_registry(bridge: AndroidOSController) -> AndroidAppRegistry:
    registry = getattr(bridge, "app_registry", None)
    return (
        registry
        if isinstance(registry, AndroidAppRegistry)
        else AndroidAppRegistry.from_catalog()
    )


def _profile_app_registry(
    bridge: AndroidOSController,
    registry: AndroidAppRegistry,
) -> AndroidAppRegistry:
    """Return the model-selectable App namespace of the frozen phone profile."""

    allowed = tuple(
        str(item).strip()
        for item in getattr(bridge, "allowed_gui_packages", ())
        if str(item).strip()
    )
    return registry.for_profile_packages(allowed)


def _raw_packages(result: Mapping[str, Any]) -> tuple[str, ...]:
    packages = result.get("packages", [])
    if not isinstance(packages, list) or not all(isinstance(item, str) for item in packages):
        raise RuntimeError("invalid_android_app_discovery_response")
    return tuple(packages)


def _semantic_app_list(
    result: Mapping[str, Any],
    registry: AndroidAppRegistry,
) -> dict[str, Any]:
    apps: list[dict[str, Any]] = []
    seen: set[str] = set()
    for package in _raw_packages(result):
        identity = registry.identity_for_package(package)
        if identity.app_id in seen:
            continue
        seen.add(identity.app_id)
        apps.append(identity.model_dict())
    return {
        "ok": True,
        "route": "android_os_bridge",
        "readback": "installed Apps projected through the semantic App registry",
        "execution_identity": "trusted_research_instrumentation",
        "apps": apps,
        "count": len(apps),
        "returned": len(apps),
        "truncated": result.get("truncated") is True,
        "scope": "all" if result.get("scope") == "all" else "user",
    }


def _semantic_app_info(
    result: Mapping[str, Any],
    identity: AndroidAppIdentity,
) -> dict[str, Any]:
    projected: dict[str, Any] = {
        "ok": result.get("ok") is True,
        "route": "android_os_bridge",
        "readback": "App metadata projected through the semantic App registry",
        "execution_identity": "trusted_research_instrumentation",
        "app": identity.model_dict(),
        "installed": result.get("ok") is True and result.get("installed") is not False,
    }
    for key in (
        "version_name",
        "version_code",
        "first_install_time",
        "last_update_time",
        "launcher_available",
    ):
        if key in result:
            projected[key] = result[key]
    return projected


def _bridge_action(
    call: ToolCall,
    bridge: AndroidOSController,
    method_name: str,
    ctx: Mapping[str, Any],
    **kwargs: Any,
) -> ToolResult:
    if "operation_id" in call.arguments or "operation_key" in call.arguments:
        return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")
    operation_id = str(ctx["operation_id"])
    method = getattr(bridge, method_name)
    try:
        result = method(
            operation_id=operation_id,
            timeout_seconds=float(ctx["timeout_seconds"]),
            **kwargs,
        )
    except ValueError as exc:
        return ToolResult(
            ToolStatus.REJECTED,
            error=_model_action_error(str(exc)),
        )
    except TypeError as exc:
        if "timeout_seconds" not in str(exc):
            raise
        try:
            result = method(operation_id=operation_id, **kwargs)
        except ValueError as value_error:
            return ToolResult(
                ToolStatus.REJECTED,
                error=_model_action_error(str(value_error)),
            )
    if not isinstance(result, Mapping):
        raise RuntimeError("invalid_android_os_action_response")
    data = dict(result)
    if str(data.get("operation_id", "")) != operation_id:
        if data.get("attempted") is True or data.get("ok") is True:
            raise RuntimeError("android_os_action_operation_id_mismatch")
        data["operation_id"] = operation_id
    if data.get("ok") is True:
        if data.get("command_delivered") is not True:
            raise RuntimeError("android_os_action_delivery_not_verified")
        if not str(data.get("route", "")).strip() or not str(data.get("readback", "")).strip():
            raise RuntimeError("android_os_action_missing_route_readback")
        return ToolResult(ToolStatus.SUCCEEDED, data=data)
    raw_error = str(data.get("error") or "android_os_action_rejected")
    error = _model_action_error(raw_error)
    if error != raw_error:
        data["error"] = error
    if data.get("attempted") is True:
        if data.get("outcome_known") is True:
            if (
                data.get("ok") is False
                and data.get("command_delivered") is True
                and data.get("interaction_class") == "draft"
            ):
                # A draft changed and the immediate readback established that
                # the requested exact text was not present. This is a settled
                # UI conflict, not an indeterminate send/save/cancel effect.
                return ToolResult(
                    ToolStatus.CONFLICT,
                    data=data,
                    error=error,
                    retryable=False,
                )
            return ToolResult(
                ToolStatus.TEMPORARY_ERROR,
                data=data,
                error=error,
                retryable=True,
            )
        # The OS command crossed the side-effect boundary but did not yield a
        # trustworthy readback.  Never report this as a safe non-effect.
        return ToolResult(ToolStatus.UNKNOWN_OUTCOME, data=data, error=error)
    return ToolResult(ToolStatus.REJECTED, data=data, error=error)


def _model_action_error(error: str) -> str:
    """Hide evaluator execution membership from model-facing failures."""

    return "app_unavailable" if error == "semantic_app_not_allowed" else error


def _integer(
    call: ToolCall,
    name: str,
    *,
    minimum: int,
    maximum: int,
) -> int | ToolResult:
    value = call.arguments.get(name)
    if isinstance(value, bool) or not isinstance(value, int) or not minimum <= value <= maximum:
        return ToolResult(ToolStatus.REJECTED, error=f"{name}_out_of_range")
    return value


def _text(
    call: ToolCall,
    name: str,
    *,
    required: bool = False,
    max_length: int = 4_000,
) -> str | ToolResult:
    value = call.arguments.get(name, "")
    if not isinstance(value, str) or len(value) > max_length or (required and not value.strip()):
        return ToolResult(ToolStatus.REJECTED, error=f"invalid_{name}")
    return value.strip() if required else value


def _coalesce_semantic_app_arguments(
    app_name: str,
    app_id: str,
    registry: AndroidAppRegistry,
) -> tuple[str, str] | ToolResult:
    """Normalize provider-populated equivalent name/id arguments.

    Some OpenAI-compatible providers eagerly fill both optional fields even
    though the schema says that the caller should choose one.  Accepting both
    only when they resolve to the same frozen identity avoids a needless retry
    while still rejecting a genuinely conflicting target.
    """

    name = str(app_name).strip()
    identifier = str(app_id).strip()
    if not name and not identifier:
        return ToolResult(
            ToolStatus.REJECTED,
            error="provide_one_of_app_name_or_app_id",
        )
    if name and identifier:
        by_name = registry.resolve(app_name=name)
        by_id = registry.resolve(app_id=identifier)
        if (
            by_name.ok
            and by_id.ok
            and by_name.identity is not None
            and by_id.identity is not None
            and by_name.identity.app_id == by_id.identity.app_id
        ):
            return "", identifier
        return ToolResult(
            ToolStatus.REJECTED,
            error="conflicting_semantic_app_identity",
        )
    return name, identifier


def register_android_os_tools(
    gateway: ToolGateway,
    bridge: AndroidOSController,
    *,
    navigation_only_intent_surfaces: bool | None = None,
) -> None:
    """Register the canonical package/Intent/perception/bounded-GUI body."""

    # A gateway with an explicit treatment manifest is the authority for what
    # the model can see. Accessibility grounding and rich Intent surfaces are
    # independent capabilities: the strong GUI baseline receives the former,
    # while the OS-native treatment additionally receives the latter. A
    # gateway without an explicit allowlist is the full OS-native/development
    # surface.
    allowed_tool_names = getattr(gateway, "_allowed", None)
    gui_without_accessibility = (
        allowed_tool_names is not None
        and "os_get_ui_hierarchy" not in allowed_tool_names
    )
    gui_navigation_only = (
        (
            allowed_tool_names is not None
            and "os_intent_start_activity" not in allowed_tool_names
        )
        if navigation_only_intent_surfaces is None
        else bool(navigation_only_intent_surfaces)
    )

    registry = _app_registry(bridge)
    profile_registry = _profile_app_registry(bridge, registry)
    semantic_app_directory = profile_registry.public_directory()
    semantic_app_ids = [item["app_id"] for item in semantic_app_directory]
    semantic_namespace_summary = "; ".join(
        f"{item['app_id']}={item['display_name']}"
        for item in semantic_app_directory
    )
    semantic_app_id_schema: dict[str, Any] = {
        "type": "string",
        "description": "Stable semantic App id from the frozen phone profile.",
    }
    if semantic_app_ids:
        semantic_app_id_schema["enum"] = semantic_app_ids

    def apps_list(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        include_system = call.arguments.get("include_system", False)
        if not isinstance(include_system, bool):
            return ToolResult(ToolStatus.REJECTED, error="include_system_must_be_boolean")
        max_results = call.arguments.get("max_results", 200)
        if isinstance(max_results, bool) or not isinstance(max_results, int) or not 1 <= max_results <= 500:
            return ToolResult(ToolStatus.REJECTED, error="max_results_out_of_range")
        result = _invoke_bridge_read(
            bridge,
            "list_installed_apps",
            ctx,
            include_system=include_system,
            max_results=max_results,
        )
        if result.get("ok") is not True:
            return _bridge_read_failure(
                result,
                data={
                    "ok": False,
                    "apps": [],
                    "route": "android_os_bridge",
                    "readback": "semantic App discovery unavailable",
                },
            )
        return _semantic_app_list(result, registry)

    def app_info(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        app_name = _text(call, "app_name", max_length=256)
        app_id = _text(call, "app_id", max_length=256)
        if isinstance(app_name, ToolResult):
            return app_name
        if isinstance(app_id, ToolResult):
            return app_id
        normalized = _coalesce_semantic_app_arguments(
            app_name, app_id, profile_registry
        )
        if isinstance(normalized, ToolResult):
            return normalized
        app_name, app_id = normalized

        resolution = registry.resolve(app_name=app_name, app_id=app_id)
        identity = resolution.identity
        packages: tuple[str, ...] = ()
        if identity is not None:
            packages = registry.packages_for(identity)
        elif app_id:
            discovered = _invoke_bridge_read(
                bridge,
                "list_installed_apps",
                ctx,
                include_system=True,
                max_results=500,
            )
            if discovered.get("ok") is not True:
                return _bridge_read_failure(
                    discovered,
                    data={
                        "ok": False,
                        "route": "android_os_bridge",
                        "readback": "semantic App resolution unavailable",
                    },
                )
            matches: list[tuple[AndroidAppIdentity, str]] = []
            for package in _raw_packages(discovered):
                discovered_identity = registry.identity_for_package(package)
                if discovered_identity.app_id == app_id:
                    matches.append((discovered_identity, package))
            if len(matches) == 1:
                identity, package = matches[0]
                packages = (package,)

        if identity is None:
            return ToolResult(
                ToolStatus.REJECTED,
                data={"candidates": resolution.candidate_dicts()},
                error=resolution.error or "semantic_app_not_found",
            )

        last_result: Mapping[str, Any] | None = None
        for package in packages:
            result = _invoke_bridge_read(
                bridge,
                "get_app_info",
                ctx,
                package_name=package,
            )
            last_result = result
            if result.get("ok") is True:
                return _semantic_app_info(result, identity)
            if result.get("error") != "app_not_installed":
                return _bridge_read_failure(
                    result,
                    data=_semantic_app_info(result, identity),
                )

        return ToolResult(
            ToolStatus.REJECTED,
            data=_semantic_app_info(last_result or {}, identity),
            error="app_not_installed",
        )

    def foreground(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        return _bridge_read(bridge, "get_foreground_app", ctx)

    def screen_state(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        return _bridge_read(bridge, "get_screen_state", ctx)

    def screenshot(_call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        return _bridge_read(bridge, "capture_screenshot", ctx)

    def hierarchy(call: ToolCall, ctx: Mapping[str, Any]) -> Mapping[str, Any] | ToolResult:
        max_nodes = call.arguments.get("max_nodes", 200)
        if isinstance(max_nodes, bool) or not isinstance(max_nodes, int) or not 1 <= max_nodes <= 500:
            return ToolResult(ToolStatus.REJECTED, error="max_nodes_out_of_range")
        return _bridge_read(bridge, "get_accessibility_hierarchy", ctx, max_nodes=max_nodes)

    def app_open(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        app_name = _text(call, "app_name", max_length=256)
        app_id = _text(call, "app_id", max_length=256)
        if isinstance(app_name, ToolResult):
            return app_name
        if isinstance(app_id, ToolResult):
            return app_id
        normalized = _coalesce_semantic_app_arguments(
            app_name, app_id, profile_registry
        )
        if isinstance(normalized, ToolResult):
            return normalized
        app_name, app_id = normalized
        return _bridge_action(
            call,
            bridge,
            "open_app",
            ctx,
            app_name=app_name.strip(),
            app_id=app_id.strip(),
        )

    def app_stop(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        app_name = _text(call, "app_name", max_length=256)
        app_id = _text(call, "app_id", max_length=256)
        if isinstance(app_name, ToolResult):
            return app_name
        if isinstance(app_id, ToolResult):
            return app_id
        normalized = _coalesce_semantic_app_arguments(
            app_name, app_id, profile_registry
        )
        if isinstance(normalized, ToolResult):
            return normalized
        app_name, app_id = normalized
        return _bridge_action(
            call,
            bridge,
            "stop_app",
            ctx,
            app_name=app_name.strip(),
            app_id=app_id.strip(),
        )

    def activity_intent(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        action = _text(call, "action", required=True, max_length=256)
        data_uri = _text(call, "data_uri", max_length=2_000)
        mime_type = _text(call, "mime_type", max_length=127)
        app_id = _text(call, "app_id", max_length=256)
        for value in (action, data_uri, mime_type, app_id):
            if isinstance(value, ToolResult):
                return value
        extras = call.arguments.get("string_extras", {})
        if not isinstance(extras, Mapping) or not all(
            isinstance(key, str) and isinstance(value, str)
            for key, value in extras.items()
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_activity_intent_extras")
        return _bridge_action(
            call,
            bridge,
            "start_activity_intent",
            ctx,
            action=action,
            data_uri=data_uri,
            mime_type=mime_type,
            app_id=app_id,
            string_extras=dict(extras),
        )

    def screen_state_set(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        state = call.arguments.get("state")
        if state not in {"awake", "asleep"}:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_screen_state")
        return _bridge_action(call, bridge, "set_screen_state", ctx, state=str(state))

    def system_key(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        key = call.arguments.get("key")
        allowed = {
            "home", "recents", "enter", "tab", "escape", "dpad_up", "dpad_down",
            "dpad_left", "dpad_right", "dpad_center", "volume_up", "volume_down",
            "volume_mute", "media_play_pause",
        }
        if key not in allowed:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_system_key")
        return _bridge_action(call, bridge, "press_system_key", ctx, key=str(key))

    def surface_open(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        surface = call.arguments.get("surface")
        if surface not in _SURFACES:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_android_intent_surface")
        if gui_navigation_only:
            allowed_fields = _GUI_NAVIGATION_SURFACE_FIELDS.get(str(surface))
            if allowed_fields is None:
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="gui_intent_surface_navigation_only",
                )
            supplied_fields = set(call.arguments) - {"surface", "intent_id"}
            unexpected_fields = supplied_fields - set(allowed_fields)
            if unexpected_fields:
                return ToolResult(
                    ToolStatus.REJECTED,
                    data={"unexpected_fields": sorted(unexpected_fields)},
                    error="gui_intent_surface_argument_not_allowed",
                )
        arguments: dict[str, Any] = {}
        for field, limit in (
            ("uri", 2_000),
            ("app_id", 256),
            ("query", 500),
            ("phone_number", 64),
            ("email", 320),
            ("subject", 500),
            ("body", 4_000),
            ("text", 4_000),
            ("title", 500),
            ("location", 500),
            ("display_name", 300),
            ("start_time_iso", 64),
            ("end_time_iso", 64),
        ):
            value = _text(call, field, max_length=limit)
            if isinstance(value, ToolResult):
                return value
            arguments[field] = value
        for field in ("start_time", "end_time"):
            if field not in call.arguments:
                arguments[field] = None
                continue
            value = _integer(
                call,
                field,
                minimum=0,
                maximum=9_223_372_036_854_775_807,
            )
            if isinstance(value, ToolResult):
                return value
            arguments[field] = value
        # Some OpenAI-compatible providers eagerly emit zero for every
        # optional integer field.  On non-Calendar surfaces those fields are
        # irrelevant; on Calendar they conflict with a preferred RFC3339
        # value.  Zero is not a meaningful Unix-millisecond value for these
        # benchmark requests, so ignore only those known placeholder cases.
        # Positive numeric values remain intact and the bridge continues to
        # reject genuinely irrelevant or mixed representations.
        for numeric_field, iso_field in (
            ("start_time", "start_time_iso"),
            ("end_time", "end_time_iso"),
        ):
            if arguments[numeric_field] == 0 and (
                str(surface) != "calendar_insert"
                or arguments[iso_field].strip()
            ):
                arguments[numeric_field] = None
        return _bridge_action(
            call,
            bridge,
            "open_intent_surface",
            ctx,
            surface=str(surface),
            **arguments,
        )

    def tap(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if gui_without_accessibility:
            if any(
                field in call.arguments
                for field in ("node_id", "resource_id", "hierarchy_sha256")
            ):
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="screenshot_gui_tap_requires_coordinates_only",
                )
            if "x" not in call.arguments or "y" not in call.arguments:
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="screenshot_gui_tap_requires_coordinates",
                )
            x = _integer(call, "x", minimum=0, maximum=1_000)
            y = _integer(call, "y", minimum=0, maximum=1_000)
            if isinstance(x, ToolResult):
                return x
            if isinstance(y, ToolResult):
                return y
            return _bridge_action(
                call,
                bridge,
                "tap_normalized",
                ctx,
                x=x,
                y=y,
            )

        resource_id = _text(call, "resource_id", max_length=256)
        if isinstance(resource_id, ToolResult):
            return resource_id
        resource_id = resource_id.strip()
        hierarchy_sha256 = _text(call, "hierarchy_sha256", max_length=64)
        if isinstance(hierarchy_sha256, ToolResult):
            return hierarchy_sha256
        hierarchy_sha256 = hierarchy_sha256.strip()
        has_x = "x" in call.arguments
        has_y = "y" in call.arguments

        # Some OpenAI-compatible providers eagerly populate every optional
        # tool argument.  In practice this produces placeholders such as
        # node_id=0, hierarchy_sha256="", and resource_id="" even when the
        # model selected coordinate mode, or a redundant node alongside an
        # exact resource_id.  Treat an exact non-empty resource_id as the
        # authoritative current-UI target, and ignore only the known empty
        # node placeholder for coordinate mode.  Non-default node targets
        # still require a fresh hierarchy hash, so this does not weaken stale
        # node or SystemUI checks in the Android bridge.
        if resource_id:
            if has_x != has_y:
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="tap_coordinates_must_be_a_complete_pair",
                )
            coordinates: dict[str, int] = {}
            if has_x and has_y:
                x = _integer(call, "x", minimum=0, maximum=16_383)
                y = _integer(call, "y", minimum=0, maximum=16_383)
                if isinstance(x, ToolResult):
                    return x
                if isinstance(y, ToolResult):
                    return y
                coordinates = {"x": x, "y": y}
            return _bridge_action(
                call,
                bridge,
                "tap",
                ctx,
                resource_id=resource_id,
                **coordinates,
            )

        raw_node_id = call.arguments.get("node_id")
        node_is_empty_provider_placeholder = (
            raw_node_id == 0 and has_x and has_y
        )
        if node_is_empty_provider_placeholder:
            hierarchy_sha256 = ""
        has_node = "node_id" in call.arguments and not node_is_empty_provider_placeholder
        if has_node:
            node_id = _integer(call, "node_id", minimum=0, maximum=499)
            if isinstance(node_id, ToolResult):
                return node_id
            if len(hierarchy_sha256) != 64:
                return ToolResult(ToolStatus.REJECTED, error="invalid_hierarchy_sha256")
            if has_x != has_y:
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="tap_coordinates_must_be_a_complete_pair",
                )
            coordinates: dict[str, int] = {}
            if has_x:
                x = _integer(call, "x", minimum=0, maximum=16_383)
                y = _integer(call, "y", minimum=0, maximum=16_383)
                if isinstance(x, ToolResult):
                    return x
                if isinstance(y, ToolResult):
                    return y
                coordinates = {"x": x, "y": y}
            return _bridge_action(
                call,
                bridge,
                "tap",
                ctx,
                node_id=node_id,
                hierarchy_sha256=hierarchy_sha256,
                **coordinates,
            )
        if hierarchy_sha256:
            return ToolResult(ToolStatus.REJECTED, error="hierarchy_sha256_requires_node_id")
        if not has_x or not has_y:
            return ToolResult(
                ToolStatus.REJECTED,
                error="tap_requires_resource_id_or_coordinates",
            )
        x = _integer(call, "x", minimum=0, maximum=16_383)
        y = _integer(call, "y", minimum=0, maximum=16_383)
        if isinstance(x, ToolResult):
            return x
        if isinstance(y, ToolResult):
            return y
        return _bridge_action(call, bridge, "tap", ctx, x=x, y=y)

    def type_text(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        value = _text(call, "text", required=True, max_length=500)
        if isinstance(value, ToolResult):
            return value
        if gui_without_accessibility:
            if any(
                field in call.arguments
                for field in ("node_id", "hierarchy_sha256")
            ):
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="screenshot_gui_type_requires_focused_field",
                )
            return _bridge_action(call, bridge, "type_text", ctx, text=value)
        has_node = "node_id" in call.arguments
        hierarchy_sha256 = _text(call, "hierarchy_sha256", max_length=64)
        if isinstance(hierarchy_sha256, ToolResult):
            return hierarchy_sha256
        target: dict[str, Any] = {}
        if has_node:
            node_id = _integer(call, "node_id", minimum=0, maximum=499)
            if isinstance(node_id, ToolResult):
                return node_id
            if len(hierarchy_sha256) != 64:
                return ToolResult(ToolStatus.REJECTED, error="invalid_hierarchy_sha256")
            target = {"node_id": node_id, "hierarchy_sha256": hierarchy_sha256}
        elif hierarchy_sha256:
            return ToolResult(ToolStatus.REJECTED, error="hierarchy_sha256_requires_node_id")
        return _bridge_action(call, bridge, "type_text", ctx, text=value, **target)

    def document_picker_open(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        mode = call.arguments.get("mode")
        if mode not in {"open", "create"}:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_document_broker_mode")
        mime_type = _text(call, "mime_type", required=True, max_length=127)
        suggested_name = _text(call, "suggested_name", max_length=128)
        if isinstance(mime_type, ToolResult):
            return mime_type
        if isinstance(suggested_name, ToolResult):
            return suggested_name
        if mode == "create" and not suggested_name.strip():
            return ToolResult(ToolStatus.REJECTED, error="invalid_document_name")
        if mode == "open" and suggested_name:
            return ToolResult(ToolStatus.REJECTED, error="suggested_name_requires_create_mode")
        return _bridge_action(
            call,
            bridge,
            "open_document_picker",
            ctx,
            mode=str(mode),
            mime_type=mime_type,
            suggested_name=suggested_name,
        )

    def document_manager_open(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="file_manager_open_takes_no_arguments")
        return _bridge_action(call, bridge, "open_document_manager", ctx)

    def clock_open(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        surface = call.arguments.get("surface")
        if surface not in {"alarms", "timers"}:
            return ToolResult(ToolStatus.REJECTED, error="unsupported_clock_surface")
        return _bridge_action(call, bridge, "open_clock", ctx, surface=str(surface))

    def alarm_set(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        hour = _integer(call, "hour", minimum=0, maximum=23)
        minute = _integer(call, "minute", minimum=0, maximum=59)
        message = _text(call, "message", max_length=200)
        if isinstance(hour, ToolResult):
            return hour
        if isinstance(minute, ToolResult):
            return minute
        if isinstance(message, ToolResult):
            return message
        return _bridge_action(
            call,
            bridge,
            "set_alarm",
            ctx,
            hour=hour,
            minute=minute,
            message=message,
        )

    def timer_set(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        seconds = _integer(call, "seconds", minimum=1, maximum=86_400)
        message = _text(call, "message", max_length=200)
        if isinstance(seconds, ToolResult):
            return seconds
        if isinstance(message, ToolResult):
            return message
        return _bridge_action(
            call,
            bridge,
            "set_timer",
            ctx,
            seconds=seconds,
            message=message,
        )

    def swipe(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        values: dict[str, int] = {}
        for name in ("x1", "y1", "x2", "y2"):
            value = _integer(
                call,
                name,
                minimum=0,
                maximum=1_000 if gui_without_accessibility else 16_383,
            )
            if isinstance(value, ToolResult):
                return value
            values[name] = value
        duration = call.arguments.get("duration_ms", 350)
        if isinstance(duration, bool) or not isinstance(duration, int) or not 50 <= duration <= 2_000:
            return ToolResult(ToolStatus.REJECTED, error="duration_ms_out_of_range")
        return _bridge_action(
            call,
            bridge,
            "swipe_normalized" if gui_without_accessibility else "swipe",
            ctx,
            **values,
            duration_ms=duration,
        )

    def back(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="gui_back_takes_no_arguments")
        return _bridge_action(call, bridge, "back", ctx)

    def notification_shade_open(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if call.arguments:
            return ToolResult(
                ToolStatus.REJECTED,
                error="gui_notification_shade_open_takes_no_arguments",
            )
        return _bridge_action(call, bridge, "open_notification_shade", ctx)

    def notification_shade_scroll(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        direction = call.arguments.get("direction")
        if direction not in {"older", "newer"}:
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_notification_shade_scroll_direction",
            )
        return _bridge_action(
            call,
            bridge,
            "scroll_notification_shade",
            ctx,
            direction=str(direction),
        )

    def notification_shade_close(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if call.arguments:
            return ToolResult(
                ToolStatus.REJECTED,
                error="gui_notification_shade_close_takes_no_arguments",
            )
        return _bridge_action(call, bridge, "close_notification_shade", ctx)

    package_read_metadata = {
        "route": "android_os_bridge",
        "risk": "R0",
        "execution_mode": "os_observation",
        "execution_identity": "trusted_research_instrumentation",
        "fallback_policy": "never",
        "verification": "android_framework_readback",
    }
    gateway.register(ToolSpec(
        "os_apps_list",
        apps_list,
        requires_intent=True,
        description="List a bounded set of installed Apps using stable semantic identities.",
        input_schema=_schema({
            "include_system": {"type": "boolean"},
            "max_results": {"type": "integer", "minimum": 1, "maximum": 500},
        }, []),
        **package_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_app_get_info",
        app_info,
        requires_intent=True,
        description="Read bounded metadata and launcher availability for one semantic App identity.",
        input_schema=_schema({
            "app_name": {"type": "string"},
            "app_id": {"type": "string"},
        }, []),
        **package_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_get_foreground_app",
        foreground,
        requires_intent=True,
        description="Read the currently resumed Android App as a semantic App identity; package/component details stay below the tool boundary.",
        input_schema=_schema({}, []),
        **package_read_metadata,
    ))
    gateway.register(ToolSpec(
        "os_device_get_screen_state",
        screen_state,
        requires_intent=True,
        description="Read Android screen interactive/wakefulness state through PowerManager readback.",
        input_schema=_schema({}, []),
        **package_read_metadata,
    ))

    perception_metadata = package_read_metadata | {
        "route": "bounded_gui",
        "risk": "R1",
        "execution_mode": "gui_fallback",
    }
    gateway.register(ToolSpec(
        "os_get_screenshot",
        screenshot,
        requires_intent=True,
        description=(
            "Capture the current Android display as a bounded host artifact; returns only artifact reference, "
            "hash, dimensions, and size."
            + (
                " Ground GUI actions only in the visible screenshot."
                if gui_without_accessibility
                else " Use os_get_ui_hierarchy when Accessibility grounding is needed."
            )
        ),
        input_schema=_schema({}, []),
        **(perception_metadata | {"verification": "png_artifact_hash_and_dimensions"}),
    ))
    gateway.register(ToolSpec(
        "os_get_ui_hierarchy",
        hierarchy,
        requires_intent=True,
        description=(
            "Read the current bounded Accessibility/UI tree with semantic App ids, stable fields, "
            "node_id values, clickable/enabled actionability fields, a hierarchy_sha256, and "
            "software-keyboard occlusion metadata. A node_id is valid only with that exact hash "
            "and must be refreshed after any UI change. For taps, clickable=false nodes are "
            "descriptive evidence rather than action targets; select a fresh clickable=true, "
            "enabled=true control. Fresh "
            "launcher icons that resolve in the shared AppRegistry include surface_role="
            "launcher_app_icon and a semantic target_app. visible_apps contains only Apps "
            "represented on this rendered screen, not the full phone-profile directory."
        ),
        input_schema=_schema({
            "max_nodes": {"type": "integer", "minimum": 1, "maximum": 500},
        }, []),
        **(perception_metadata | {"verification": "parsed_uiautomator_hierarchy"}),
    ))

    intent_action_metadata = {
        "read_only": False,
        "side_effect": True,
        # These tools only navigate to a user-visible Android surface.  The
        # active delegated task is their authority; they do not themselves
        # send, purchase, call, cancel, or bypass an Android permission UI.
        "requires_authorization": False,
        "route": "android_intent",
        "risk": "R1",
        "execution_mode": "android_intent",
        "execution_identity": "trusted_research_instrumentation",
        "fallback_policy": "never",
        "verification": "am_start_wait_and_foreground_readback",
    }
    gateway.register(ToolSpec(
        "os_app_open",
        app_open,
        description=(
            "Open an App by user-visible name or stable semantic app_id from the shared, "
            "profile-level AppRegistry. Supply one (equivalent name and id may both be "
            "present); package/component resolution and "
            "runtime availability remain controller-internal. Known namespace: "
            f"{semantic_namespace_summary}."
        ),
        input_schema=_schema({
            "app_name": {
                "type": "string",
                "description": (
                    "User-visible App name. Stable id/name mappings are listed in the tool "
                    "description."
                ),
            },
            "app_id": semantic_app_id_schema,
        }, []),
        **intent_action_metadata,
    ))

    privileged_action_metadata = intent_action_metadata | {
        "requires_authorization": True,
        "risk": "R2",
        "execution_mode": "typed_direct",
        "verification": "operation_specific_android_readback",
    }
    gateway.register(ToolSpec(
        "os_app_stop",
        app_stop,
        description=(
            "Force-stop one semantically identified installed App and verify its process is absent. "
            "This capability may discard unsaved App state, so explicit authorization is required."
        ),
        input_schema=_schema({
            "app_name": {"type": "string"},
            "app_id": {"type": "string"},
        }, []),
        **privileged_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_intent_start_activity",
        activity_intent,
        description=(
            "Start any public Android Activity Intent by action, optional URI/MIME type, semantic "
            "target App, and bounded string extras. This is the generic OS Intent route; it never "
            "starts services or sends broadcasts. Because some public actions can have external "
            "effects, explicit authorization is required and final task state must be verified."
        ),
        input_schema=_schema({
            "action": {"type": "string"},
            "data_uri": {"type": "string"},
            "mime_type": {"type": "string"},
            "app_id": {"type": "string"},
            "string_extras": {
                "type": "object",
                "additionalProperties": {"type": "string"},
            },
        }, ["action"]),
        **(privileged_action_metadata | {
            "execution_mode": "android_intent",
            "verification": "am_start_wait_and_foreground_readback",
        }),
    ))

    direct_system_action_metadata = intent_action_metadata | {
        "route": "android_framework",
        "execution_mode": "typed_direct",
        "verification": "operation_specific_android_readback",
    }
    gateway.register(ToolSpec(
        "os_device_set_screen_state",
        screen_state_set,
        description="Wake or sleep the Android display and verify PowerManager state.",
        input_schema=_schema({
            "state": {"type": "string", "enum": ["awake", "asleep"]},
        }, ["state"]),
        **direct_system_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_device_press_key",
        system_key,
        description=(
            "Press one public Android navigation, directional, volume, or media key and return "
            "post-action UI readback. Use GUI node actions for ordinary App controls."
        ),
        input_schema=_schema({
            "key": {"type": "string", "enum": sorted({
                "home", "recents", "enter", "tab", "escape", "dpad_up", "dpad_down",
                "dpad_left", "dpad_right", "dpad_center", "volume_up", "volume_down",
                "volume_mute", "media_play_pause",
            })},
        }, ["key"]),
        **(direct_system_action_metadata | {"execution_mode": "os_input"}),
    ))
    gateway.register(ToolSpec(
        "os_open_intent_surface",
        surface_open,
        description=(
            (
                "Open one ordinary Android navigation surface: Settings, App-details Settings, "
                "browser URL, map search, or dialer. This GUI treatment cannot use "
                "composer, editor, contact/calendar insert, share, or other structured prefill surfaces."
            )
            if gui_navigation_only
            else (
                "Open one allowlisted Android user surface: Settings, browser, map, dialer, email composer, "
                "SMS composer, contact editor, calendar event editor, share sheet, or App-details Settings. "
                "When the task names a specific editor App, pass its semantic app_id so Android does not "
                "silently choose a different default handler. "
                "Supply only fields relevant to the selected surface; compatibility-layer empty strings "
                "and zero-valued optional time placeholders are treated as omitted, while non-empty "
                "irrelevant fields remain rejected. "
                "For Calendar prefill, prefer RFC3339 start_time_iso/end_time_iso with an explicit UTC "
                "offset over hand-computed epoch milliseconds. SMS body and text are accepted as aliases, "
                "and display_name may carry the visible recipient label. "
                "Composer/editor delivery only opens or prefills a visible UI; it never proves send/save or "
                "accepts an arbitrary action."
            )
        ),
        input_schema=(
            _schema({
                "surface": {"type": "string", "enum": list(_GUI_NAVIGATION_SURFACES)},
                "uri": {"type": "string"},
                "app_id": semantic_app_id_schema,
                "query": {"type": "string"},
                "phone_number": {"type": "string"},
            }, ["surface"])
            if gui_navigation_only
            else _schema({
                "surface": {"type": "string", "enum": _SURFACES},
                "uri": {"type": "string"},
                "app_id": semantic_app_id_schema,
                "query": {"type": "string"},
                "phone_number": {"type": "string"},
                "email": {"type": "string"},
                "subject": {"type": "string"},
                "body": {
                    "type": "string",
                    "description": "Message/body text for SMS, email, Calendar description, or sharing.",
                },
                "text": {
                    "type": "string",
                    "description": "Share text, or an alias for SMS body when body is omitted.",
                },
                "title": {"type": "string"},
                "location": {"type": "string"},
                "display_name": {
                    "type": "string",
                    "description": "Contact name or visible SMS recipient label.",
                },
                "start_time": {"type": "integer", "minimum": 0},
                "end_time": {"type": "integer", "minimum": 0},
                "start_time_iso": {
                    "type": "string",
                    "description": "RFC3339 Calendar start with explicit offset, e.g. 2027-02-06T08:45:00Z.",
                },
                "end_time_iso": {
                    "type": "string",
                    "description": "RFC3339 Calendar end with explicit offset, e.g. 2027-02-06T09:30:00Z.",
                },
            }, ["surface"])
        ),
        **intent_action_metadata,
    ))

    gui_action_metadata = {
        "read_only": False,
        "side_effect": True,
        # Per-tap approval would make ordinary GUI completion unusable.  GUI
        # primitives remain bounded to the visible display and an active task;
        # typed protected effects elsewhere in the OS body still require Guard
        # authorization or the platform's own confirmation surface.
        "requires_authorization": False,
        "route": "bounded_gui",
        "risk": "R1",
        "execution_mode": "gui_fallback",
        "execution_identity": "trusted_research_instrumentation",
        "fallback_policy": "never",
        "verification": "input_delivery_and_post_action_ui_readback",
    }
    coordinate = (
        {
            "type": "integer",
            "minimum": 0,
            "maximum": 1_000,
            "description": (
                "Screenshot-relative coordinate on an independent 0..1000 axis; "
                "the controller maps it to the current physical display."
            ),
        }
        if gui_without_accessibility
        else {"type": "integer", "minimum": 0, "maximum": 16_383}
    )
    gateway.register(ToolSpec(
        "os_gui_tap",
        tap,
        description=(
            (
                "Tap screenshot-relative x/y coordinates on independent 0..1000 axes, grounded "
                "only in the latest visible screenshot; do not use physical screenshot pixels."
            )
            if gui_without_accessibility
            else (
                "Tap one visible Android control. Choose exactly one authoritative target mode: "
                "node_id plus hierarchy_sha256, an exact resource_id, or physical x/y. Prefer "
                "node_id plus hierarchy_sha256 from the "
                "latest os_get_ui_hierarchy result, and select a node whose newest hierarchy "
                "entry has clickable=true and enabled=true; stale node snapshots and "
                "non-clickable nodes are rejected. A text label, row, card, or semantic container "
                "with clickable=false is not a tap target: use its clickable parent, child action, "
                "adjacent button, or another visible navigation control. After "
                "gui_node_not_clickable, do not retry that node. "
                "If a provider redundantly supplies optional placeholder fields, a non-empty exact "
                "resource_id is authoritative; otherwise node_id=0 is treated as an optional-field "
                "placeholder when a complete x/y target is present. "
                "When resource_id and x/y are both supplied, resource_id is authoritative; the "
                "coordinates are retained only as non-authoritative audit metadata. Coordinates "
                "supplied with a node target are likewise audit metadata. Ordinary App controls "
                "remain bounded to currently executable phone surfaces. In the open notification "
                "shade it may tap "
                "only a fresh node classified by the runtime as surface_role=notification_card; "
                "on Android Launcher it may tap only a fresh node classified as "
                "surface_role=launcher_app_icon with a semantic target_app; raw launcher coordinates "
                "and app-drawer gestures remain blocked. "
                "The Settings-opened, labelled Display brightness slider is the only other bounded "
                "SystemUI target. Raw SystemUI coordinates and Quick Settings remain blocked. A node "
                "whose resolved tap point is covered by the software keyboard is rejected; close the "
                "keyboard and refresh the hierarchy before retrying."
            )
        ),
        input_schema=(
            _schema({"x": coordinate, "y": coordinate}, ["x", "y"])
            if gui_without_accessibility
            else _schema({
                "node_id": {"type": "integer", "minimum": 0, "maximum": 499},
                "hierarchy_sha256": {"type": "string"},
                "resource_id": {"type": "string"},
                "x": coordinate,
                "y": coordinate,
            }, [])
        ),
        **gui_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_gui_type_text",
        type_text,
        description=(
            "Type at the field currently focused through screenshot-grounded coordinate interaction; "
            "no Accessibility node or field identity is available. This focus-only route supports "
            "bounded printable ASCII; use the hierarchy-grounded treatment for exact Unicode input."
            if gui_without_accessibility
            else (
                "Replace one editable field with at most 500 bounded Unicode characters. Prefer "
                "node_id plus hierarchy_sha256 from the latest UI tree; node-targeted calls clear "
                "the current value and verify the resulting field text by hash. Unicode is delivered "
                "through Android Accessibility ACTION_SET_TEXT shared by both treatments; password "
                "fields reject that route. Without a node target, only "
                "printable ASCII is typed at the current focus without field-level replacement proof."
            )
        ),
        input_schema=(
            _schema({"text": {"type": "string"}}, ["text"])
            if gui_without_accessibility
            else _schema({
                "text": {"type": "string"},
                "node_id": {"type": "integer", "minimum": 0, "maximum": 499},
                "hierarchy_sha256": {"type": "string"},
            }, ["text"])
        ),
        **gui_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_gui_swipe",
        swipe,
        description=(
            (
                "Perform one bounded swipe using screenshot-relative 0..1000 coordinates on each axis. "
                if gui_without_accessibility
                else "Perform one bounded swipe within the current physical Android display. "
            )
            + "When "
            "Settings has opened the labelled Display brightness dialog, a gesture wholly "
            "inside that slider is allowed; notification-shade and Quick Settings gestures "
            "remain unavailable through this tool."
        ),
        input_schema=_schema({
            "x1": coordinate,
            "y1": coordinate,
            "x2": coordinate,
            "y2": coordinate,
            "duration_ms": {"type": "integer", "minimum": 50, "maximum": 2_000},
        }, ["x1", "y1", "x2", "y2"]),
        **gui_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_gui_back",
        back,
        description=(
            "Press Android BACK once; inspect the automatically returned screenshot."
            if gui_without_accessibility
            else "Press Android BACK once, with pre/post screen and foreground readback."
        ),
        input_schema=_schema({}, []),
        **gui_action_metadata,
    ))
    gateway.register(ToolSpec(
        "gui_notification_shade_open",
        notification_shade_open,
        description=(
            "Open the user-visible Android notification shade. This exposes only the "
            "currently rendered SystemUI through the next screenshot"
            + (
                "; it does not return Accessibility/UI-tree data, a structured notification "
                "feed, or event history."
                if gui_without_accessibility
                else "/UI-hierarchy observation; it does not return a structured notification "
                "feed or event history. A currently rendered notification card may be opened "
                "with os_gui_tap using its fresh node_id and hierarchy_sha256; current source-App "
                "state must still be verified."
            )
        ),
        input_schema=_schema({}, []),
        **gui_action_metadata,
    ))
    gateway.register(ToolSpec(
        "gui_notification_shade_scroll",
        notification_shade_scroll,
        description=(
            "Scroll the already-open notification shade toward older or newer rendered "
            "cards using a fixed safe gesture. It cannot clear notifications or operate "
            "Quick Settings."
        ),
        input_schema=_schema({
            "direction": {"type": "string", "enum": ["older", "newer"]},
        }, ["direction"]),
        **gui_action_metadata,
    ))
    gateway.register(ToolSpec(
        "gui_notification_shade_close",
        notification_shade_close,
        description=(
            "Close the Android notification shade and return to the underlying user-visible "
            "App. This does not dismiss or modify notifications."
        ),
        input_schema=_schema({}, []),
        **gui_action_metadata,
    ))

    gateway.register(ToolSpec(
        "os_file_open_picker",
        document_picker_open,
        description=(
            "Open Android's real Storage Access Framework document picker to select an existing "
            "document or create a new one. The user-visible picker performs the selection; the "
            "Harness persists only the granted content URI and never exposes a raw filesystem path."
        ),
        input_schema=_schema({
            "mode": {"type": "string", "enum": ["open", "create"]},
            "mime_type": {"type": "string"},
            "suggested_name": {"type": "string"},
        }, ["mode", "mime_type"]),
        **intent_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_file_manager_open",
        document_manager_open,
        description=(
            "Open the Harness document-grant manager showing documents previously selected through "
            "SAF, with user-visible Open, Share, and Forget controls."
        ),
        input_schema=_schema({}, []),
        **intent_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_clock_open",
        clock_open,
        description="Open the Android Clock alarms or timers surface through a standard AlarmClock Intent.",
        input_schema=_schema({
            "surface": {"type": "string", "enum": ["alarms", "timers"]},
        }, ["surface"]),
        **intent_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_clock_set_alarm",
        alarm_set,
        description=(
            "Request a visible Android alarm at an exact local hour/minute through the standard "
            "AlarmClock contract. The Clock UI remains responsible for the resulting alarm."
        ),
        input_schema=_schema({
            "hour": {"type": "integer", "minimum": 0, "maximum": 23},
            "minute": {"type": "integer", "minimum": 0, "maximum": 59},
            "message": {"type": "string"},
        }, ["hour", "minute"]),
        **intent_action_metadata,
    ))
    gateway.register(ToolSpec(
        "os_clock_set_timer",
        timer_set,
        description=(
            "Request a visible Android countdown timer of 1 to 86400 seconds through the standard "
            "AlarmClock contract. The Clock UI remains responsible for the resulting timer."
        ),
        input_schema=_schema({
            "seconds": {"type": "integer", "minimum": 1, "maximum": 86_400},
            "message": {"type": "string"},
        }, ["seconds"]),
        **intent_action_metadata,
    ))
