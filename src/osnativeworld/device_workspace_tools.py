"""Device-local workspace execution for mixed CLI/GUI/OS agent workflows.

The workspace uses an Android App package UID (normally Termux) under the
research transport's ``runas_app`` SELinux domain, not the host shell or
Android's ADB ``shell`` UID. This keeps broad file, network, and compute
capabilities separate from privileged Android framework actions, which
continue to use typed OS tools and platform permissions.
"""

from __future__ import annotations

from typing import Any, Mapping, Protocol

from .core.tool_gateway import ToolGateway, ToolSpec
from .core.types import ToolCall, ToolResult, ToolStatus


class DeviceWorkspaceBridge(Protocol):
    def execute_workspace_shell(
        self,
        *,
        operation_id: str,
        command: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...

    def execute_workspace_python(
        self,
        *,
        operation_id: str,
        code: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]: ...


def _execute(
    call: ToolCall,
    ctx: Mapping[str, Any],
    bridge: DeviceWorkspaceBridge,
    *,
    method_name: str,
    field_name: str,
    maximum: int,
) -> ToolResult:
    value = call.arguments.get(field_name)
    if not isinstance(value, str) or not value.strip() or len(value) > maximum or "\x00" in value:
        return ToolResult(ToolStatus.REJECTED, error=f"invalid_workspace_{field_name}")
    if "operation_id" in call.arguments or "operation_key" in call.arguments:
        return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")
    operation_id = str(ctx["operation_id"])
    method = getattr(bridge, method_name)
    try:
        result = method(
            operation_id=operation_id,
            timeout_seconds=float(ctx["timeout_seconds"]),
            **{field_name: value},
        )
    except TypeError as exc:
        if "timeout_seconds" not in str(exc):
            raise
        result = method(operation_id=operation_id, **{field_name: value})
    if not isinstance(result, Mapping):
        raise RuntimeError("invalid_device_workspace_response")
    data = dict(result)
    data.pop("workspace_package", None)
    if str(data.get("operation_id", "")) != operation_id:
        if data.get("attempted") is True or data.get("ok") is True:
            raise RuntimeError("device_workspace_operation_id_mismatch")
        data["operation_id"] = operation_id
    if data.get("ok") is True:
        if data.get("command_delivered") is not True:
            raise RuntimeError("device_workspace_delivery_not_verified")
        if data.get("exit_code") != 0:
            raise RuntimeError("device_workspace_success_with_nonzero_exit")
        if data.get("execution_identity") != "device_workspace_app_uid":
            raise RuntimeError("device_workspace_identity_mismatch")
        return ToolResult(ToolStatus.SUCCEEDED, data=data)

    error = str(data.get("error") or "device_workspace_command_failed")
    if data.get("attempted") is True and data.get("outcome_known") is not True:
        return ToolResult(ToolStatus.UNKNOWN_OUTCOME, data=data, error=error)
    # A delivered process that exits non-zero has a known process outcome and
    # bounded stdout/stderr.  Let the model inspect and repair the command in
    # the same activation instead of turning the whole activation into an
    # UNKNOWN_OUTCOME retry.  Timeouts remain indeterminate because a command
    # may have produced partial workspace effects before it was terminated.
    if error == "device_workspace_command_timeout":
        return ToolResult(
            ToolStatus.UNKNOWN_OUTCOME,
            data=data,
            error=error,
            retryable=False,
        )
    status = (
        ToolStatus.REJECTED
        if error in {
            "device_workspace_unavailable",
            "device_workspace_command_failed",
            "invalid_workspace_command",
            "invalid_workspace_code",
        }
        else ToolStatus.TEMPORARY_ERROR
    )
    return ToolResult(
        status,
        data=data,
        error=error,
        retryable=status == ToolStatus.TEMPORARY_ERROR,
    )


def register_device_workspace_tools(
    gateway: ToolGateway,
    bridge: DeviceWorkspaceBridge,
) -> None:
    """Register broad device-side compute without exposing host execution."""

    metadata = {
        "read_only": False,
        "side_effect": True,
        # The workspace uses the App package UID and a separately validated
        # SELinux domain. Android permissions remain the authority boundary for
        # contacts, SMS, precise location, camera, etc.
        "requires_authorization": False,
        "route": "device_workspace",
        "risk": "R1",
        "execution_mode": "device_cli",
        "execution_identity": "device_workspace_app_uid",
        "fallback_policy": "never",
        "verification": "process_exit_and_captured_output",
    }
    base_schema = {
        "type": "object",
        "properties": {"intent_id": {"type": "string"}},
        "required": ["intent_id"],
        "additionalProperties": False,
    }
    gateway.register(ToolSpec(
        "os_device_shell_exec",
        lambda call, ctx: _execute(
            call,
            ctx,
            bridge,
            method_name="execute_workspace_shell",
            field_name="command",
            maximum=16_000,
        ),
        requires_intent=True,
        description=(
            "Execute a shell command inside the device's App-package-UID workspace "
            "(normally Termux). Use it for workspace files, text processing, and installed "
            "local CLI programs. Network availability is a versioned emulator/snapshot "
            "capability and must pass the environment gate. It is not host shell, ADB shell, GUI "
            "input, or a privileged Android service. A zero exit code verifies command "
            "completion only; verify requested phone effects separately."
        ),
        input_schema=base_schema | {
            "properties": base_schema["properties"] | {
                "command": {"type": "string", "maxLength": 16_000},
            },
            "required": ["intent_id", "command"],
        },
        **metadata,
    ))
    gateway.register(ToolSpec(
        "os_device_python_exec",
        lambda call, ctx: _execute(
            call,
            ctx,
            bridge,
            method_name="execute_workspace_python",
            field_name="code",
            maximum=32_000,
        ),
        requires_intent=True,
        description=(
            "Run Python code inside the same device App-UID workspace for general "
            "local computation and file transformation. It cannot access host/evaluator files "
            "or bypass Android permissions. Process exit is not proof of a phone effect."
        ),
        input_schema=base_schema | {
            "properties": base_schema["properties"] | {
                "code": {"type": "string", "maxLength": 32_000},
            },
            "required": ["intent_id", "code"],
        },
        **metadata,
    ))


__all__ = ["DeviceWorkspaceBridge", "register_device_workspace_tools"]
