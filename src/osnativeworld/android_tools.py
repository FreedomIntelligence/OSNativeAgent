from __future__ import annotations

from typing import Any, Mapping

from .android_bridge import AndroidCalendarBridge
from .core.tool_gateway import ResourceRefresh, ToolGateway, ToolSpec
from .core.types import OperationReceipt, Resource, ToolCall, ToolResult, ToolStatus


def _calendar_handle(call: ToolCall, *, require_resource: bool = False) -> str:
    """Resolve a Calendar handle without letting arguments bypass resource guards."""
    explicit = str(call.arguments.get("handle", "")).strip()
    if call.resource_ref:
        prefix, separator, handle = call.resource_ref.partition(":")
        if separator != ":" or prefix != "calendar" or not handle:
            raise ValueError("invalid_calendar_resource_ref")
        if explicit and explicit != handle:
            raise ValueError("handle_resource_mismatch")
        return handle
    if require_resource:
        raise ValueError("calendar_write_requires_resource_ref")
    if not explicit:
        raise ValueError("missing_handle")
    return explicit


def register_calendar_tools(gateway: ToolGateway, bridge: AndroidCalendarBridge) -> None:
    """Attach live Calendar create/read/cancel capabilities to a ToolGateway."""

    def require_system_readback(result: Mapping[str, Any]) -> None:
        # Older in-memory test doubles do not carry this qualifier. The real
        # Android bridge requires it, while any explicit false value is always
        # fail-closed: the Room mutation may have committed while Android
        # CalendarContract is still stale. Raising keeps ToolGateway's
        # operation at UNKNOWN_OUTCOME so reconciliation reuses the same
        # Android operation ID instead of duplicating an effect.
        if (
            result.get("system_readback_verified") is not True
            and (
                "system_readback_verified" in result
                or isinstance(bridge, AndroidCalendarBridge)
            )
        ):
            raise RuntimeError("calendar_system_readback_unverified")

    def bridge_call(method_name: str, /, *args: Any, ctx: Mapping[str, Any], **kwargs: Any):
        method = getattr(bridge, method_name)
        try:
            return method(
                *args,
                **kwargs,
                timeout_seconds=float(ctx["timeout_seconds"]),
            )
        except TypeError as exc:
            if "timeout_seconds" not in str(exc):
                raise
            return method(*args, **kwargs)

    def create_event(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        # Creation has no pre-existing resource.  In particular, a caller must
        # not smuggle an existing resource/version or a provider operation ID
        # into this capability; ToolGateway owns the operation identity.
        if call.resource_ref:
            return ToolResult(ToolStatus.REJECTED, error="calendar_create_does_not_accept_resource_ref")
        if call.expected_version is not None:
            return ToolResult(ToolStatus.REJECTED, error="calendar_create_does_not_accept_expected_version")
        if "operation_id" in call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")

        title = call.arguments.get("title")
        start_time = call.arguments.get("start_time")
        end_time = call.arguments.get("end_time")
        location = call.arguments.get("location", "")
        description = call.arguments.get("description", "")
        if not isinstance(title, str) or not title.strip():
            return ToolResult(ToolStatus.REJECTED, error="missing_title")
        if (
            not isinstance(start_time, int)
            or isinstance(start_time, bool)
            or not isinstance(end_time, int)
            or isinstance(end_time, bool)
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_time")
        if end_time <= start_time:
            return ToolResult(ToolStatus.REJECTED, error="invalid_time_range")
        if not isinstance(location, str) or not isinstance(description, str):
            return ToolResult(ToolStatus.REJECTED, error="invalid_calendar_text_field")

        return create_with_operation(call, ctx, str(ctx["operation_id"]))

    def create_with_operation(
        call: ToolCall,
        ctx: Mapping[str, Any],
        operation_id: str,
    ) -> ToolResult:
        title = str(call.arguments["title"])
        start_time = int(call.arguments["start_time"])
        end_time = int(call.arguments["end_time"])
        location = str(call.arguments.get("location", ""))
        description = str(call.arguments.get("description", ""))
        result = bridge_call(
            "create_event",
            ctx=ctx,
            operation_id=operation_id,
            title=title,
            start_time=start_time,
            end_time=end_time,
            location=location,
            description=description,
        )
        status = str(result.get("status", "rejected"))
        if status == "conflict":
            return ToolResult(ToolStatus.CONFLICT, data=result, error="calendar_create_conflict")
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                data=result,
                error=str(result.get("error", "rejected")),
            )
        require_system_readback(result)

        # Once the provider reports success, malformed identity/version fields
        # are an unknown outcome rather than a safe rejection: the Android side
        # effect may already exist. Raising lets ToolGateway retain its prior
        # UNKNOWN reservation instead of falsely claiming that nothing happened.
        if str(result.get("operation_id", "")) != operation_id:
            raise RuntimeError("calendar_create_operation_id_mismatch")
        handle = str(result.get("handle", "")).strip()
        event_id = str(result.get("event_id", "")).strip()
        before_version = result.get("before_version")
        raw_version = result.get("after_version")
        if (
            not isinstance(before_version, int)
            or isinstance(before_version, bool)
            or not isinstance(raw_version, int)
            or isinstance(raw_version, bool)
        ):
            raise RuntimeError("invalid_calendar_create_version")
        version = raw_version
        if before_version != 0 or version != 1:
            raise RuntimeError("invalid_calendar_create_version_transition")
        if status != "succeeded" or not handle or not event_id:
            raise RuntimeError("invalid_calendar_create_receipt")

        resource_ref = f"calendar:{handle}"
        state = {
            "event_id": event_id,
            "title": title,
            "start_time": start_time,
            "end_time": end_time,
            "location": location,
            "description": description,
            "status": "confirmed",
        }
        expected_resource = Resource(
            resource_ref,
            "calendar",
            handle,
            version,
            state,
            call.intent_id,
            "calendar",
        )
        try:
            existing = ctx["store"].get_resource(resource_ref)
        except KeyError:
            ctx["store"].add_resource(
                expected_resource,
                session_id=ctx["activation"].session_id,
            )
        else:
            if (
                existing.resource_type != expected_resource.resource_type
                or existing.handle != expected_resource.handle
                or existing.version != expected_resource.version
                or existing.state != expected_resource.state
                or existing.owner_intent_id != expected_resource.owner_intent_id
                or existing.source_app != expected_resource.source_app
            ):
                raise RuntimeError("calendar_created_resource_identity_mismatch")
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data=dict(result) | {
                "created_resource_ref": resource_ref,
                "resource_ref": resource_ref,
                "resource_version": version,
                "state": state,
            },
        )

    def reconcile_create(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        # CalendarDomainService keys create operations by operation_id. Reusing
        # the Core reservation ID is therefore a status/replay operation, not a
        # second creation identity. The provider rejects a changed payload.
        return create_with_operation(call, ctx, receipt.operation_id)

    def core_calendar_resource(
        call: ToolCall,
        ctx: Mapping[str, Any],
    ) -> tuple[str, Resource]:
        if call.resource_ref is None or call.intent_id is None:
            raise ValueError("calendar_refresh_requires_owned_resource")
        activation = ctx.get("activation")
        if activation is None:
            raise ValueError("calendar_refresh_requires_activation")
        snapshot = next((
            resource for resource in activation.resources
            if resource.resource_ref == call.resource_ref
        ), None)
        if snapshot is None:
            raise ValueError("calendar_resource_not_in_activation")
        if snapshot.owner_intent_id != call.intent_id:
            raise ValueError("calendar_resource_not_owned_by_intent")
        if not ctx["store"].resource_belongs_to_session(
            call.resource_ref, activation.session_id,
        ):
            raise ValueError("calendar_resource_out_of_session")

        handle = _calendar_handle(call, require_resource=True)
        resource = ctx["store"].get_resource(call.resource_ref)
        if (
            snapshot.resource_type != "calendar"
            or snapshot.handle != handle
            or resource.resource_type != "calendar"
            or resource.handle != handle
        ):
            raise ValueError("calendar_resource_identity_mismatch")
        if resource.owner_intent_id != call.intent_id:
            raise ValueError("calendar_resource_not_owned_by_intent")
        return handle, resource

    def project_calendar_resource(
        call: ToolCall,
        data: Mapping[str, Any],
        ctx: Mapping[str, Any],
    ) -> ResourceRefresh:
        _handle, resource = core_calendar_resource(call, ctx)

        raw_version = data.get("resource_version")
        if (
            not isinstance(raw_version, int)
            or isinstance(raw_version, bool)
            or raw_version < 0
        ):
            raise ValueError("invalid_calendar_resource_version")
        if raw_version < resource.version:
            raise ValueError("calendar_resource_version_regressed")

        returned_event_id = str(data.get("event_id", "")).strip()
        core_event_id = resource.state.get("event_id")
        if not returned_event_id or (
            core_event_id is not None and returned_event_id != core_event_id
        ):
            raise ValueError("calendar_event_id_mismatch")
        state = dict(resource.state)
        for field in (
            "event_id", "title", "start_time", "end_time", "location",
            "description", "recurrence_rule", "status",
        ):
            if field in data:
                state[field] = data[field]
        if raw_version == resource.version and state != resource.state:
            raise ValueError("calendar_state_changed_without_version")
        return ResourceRefresh(
            call.resource_ref,
            resource.version,
            raw_version,
            state,
        )

    def get_event(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        try:
            handle, _resource = core_calendar_resource(call, ctx)
        except ValueError as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        result = bridge_call("get_event", handle, ctx=ctx)
        if not result.get("ok"):
            return ToolResult(ToolStatus.REJECTED, data=result, error=str(result.get("error", "not_found")))
        if call.resource_ref:
            try:
                project_calendar_resource(call, result, ctx)
            except ValueError as exc:
                error = str(exc)
                status = (
                    ToolStatus.TEMPORARY_ERROR
                    if error == "invalid_calendar_resource_version"
                    else ToolStatus.CONFLICT
                )
                return ToolResult(status, data=result, error=error)
        return ToolResult(ToolStatus.SUCCEEDED, data=result)

    def update_event(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        return update_with_operation(call, ctx, str(ctx["operation_id"]))

    def update_with_operation(
        call: ToolCall,
        ctx: Mapping[str, Any],
        operation_id: str,
    ) -> ToolResult:
        try:
            handle, resource = core_calendar_resource(call, ctx)
        except ValueError as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        expected_version = call.expected_version
        if (
            not isinstance(expected_version, int)
            or isinstance(expected_version, bool)
            or expected_version < 0
        ):
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_calendar_update_expected_version",
            )
        mutable_fields = {
            "title", "start_time", "end_time", "location", "description",
        }
        if not mutable_fields.intersection(call.arguments):
            return ToolResult(ToolStatus.REJECTED, error="calendar_update_has_no_changes")
        state = dict(resource.state)
        for field in mutable_fields:
            if field in call.arguments:
                state[field] = call.arguments[field]
        title = state.get("title")
        start_time = state.get("start_time")
        end_time = state.get("end_time")
        location = state.get("location", "")
        description = state.get("description", "")
        recurrence_rule = state.get("recurrence_rule", "")
        if not isinstance(title, str) or not title.strip():
            return ToolResult(ToolStatus.REJECTED, error="missing_title")
        if (
            not isinstance(start_time, int)
            or isinstance(start_time, bool)
            or not isinstance(end_time, int)
            or isinstance(end_time, bool)
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_time")
        if end_time <= start_time:
            return ToolResult(ToolStatus.REJECTED, error="invalid_time_range")
        if not all(
            isinstance(value, str)
            for value in (location, description, recurrence_rule)
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_calendar_text_field")
        assert call.resource_ref is not None
        core_event_id = str(resource.state.get("event_id", "")).strip()
        result = bridge_call(
            "update_event",
            ctx=ctx,
            operation_id=operation_id,
            handle=handle,
            expected_version=expected_version,
            title=title,
            start_time=start_time,
            end_time=end_time,
            location=location,
            description=description,
            recurrence_rule=recurrence_rule,
        )
        status = str(result.get("status", "rejected"))
        if status == "conflict":
            return ToolResult(
                ToolStatus.CONFLICT,
                data=result,
                error="resource_version_conflict",
            )
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                data=result,
                error=str(result.get("error", "rejected")),
            )
        require_system_readback(result)
        if str(result.get("operation_id", "")) != operation_id:
            raise RuntimeError("calendar_update_operation_id_mismatch")
        if str(result.get("handle", "")).strip() != handle:
            raise RuntimeError("calendar_update_handle_mismatch")
        event_id = str(result.get("event_id", "")).strip()
        if not event_id or (core_event_id and event_id != core_event_id):
            raise RuntimeError("calendar_update_event_id_mismatch")
        before_version = result.get("before_version")
        after_version = result.get("after_version")
        if (
            not isinstance(before_version, int)
            or isinstance(before_version, bool)
            or not isinstance(after_version, int)
            or isinstance(after_version, bool)
        ):
            raise RuntimeError("invalid_calendar_update_version")
        if before_version != expected_version:
            raise RuntimeError("calendar_update_before_version_mismatch")
        if after_version != before_version + 1:
            raise RuntimeError("invalid_calendar_update_version_transition")
        if status != "succeeded":
            raise RuntimeError("invalid_calendar_update_receipt")
        state["event_id"] = event_id
        state["status"] = "confirmed"
        if resource.version != expected_version:
            raise RuntimeError("calendar_update_core_version_mismatch")
        resource = ctx["store"].update_resource(
            call.resource_ref,
            expected_version=resource.version,
            version=after_version,
            state=state,
        )
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data=dict(result) | {
                "resource_ref": resource.resource_ref,
                "resource_version": resource.version,
                "state": dict(resource.state),
            },
        )

    def reconcile_update(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        return update_with_operation(call, ctx, receipt.operation_id)

    def cancel_event(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        return cancel_with_operation(call, ctx, str(ctx["operation_id"]))

    def cancel_with_operation(
        call: ToolCall,
        ctx: Mapping[str, Any],
        operation_id: str,
    ) -> ToolResult:
        try:
            handle, resource = core_calendar_resource(call, ctx)
        except ValueError as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        expected_version = call.expected_version
        if (
            not isinstance(expected_version, int)
            or isinstance(expected_version, bool)
            or expected_version < 0
        ):
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_calendar_cancel_expected_version",
            )
        assert call.resource_ref is not None
        core_event_id = resource.state.get("event_id")
        result = bridge_call(
            "cancel_event",
            ctx=ctx,
            operation_id=operation_id,
            handle=handle,
            expected_version=expected_version,
        )
        status = str(result.get("status", "rejected"))
        if status == "conflict":
            return ToolResult(ToolStatus.CONFLICT, data=result, error="resource_version_conflict")
        if not result.get("ok"):
            return ToolResult(ToolStatus.REJECTED, data=result, error=str(result.get("error", "rejected")))
        require_system_readback(result)
        if str(result.get("operation_id", "")) != operation_id:
            raise RuntimeError("calendar_cancel_operation_id_mismatch")
        returned_handle = str(result.get("handle", "")).strip()
        if returned_handle != handle:
            raise RuntimeError("calendar_cancel_handle_mismatch")
        event_id = str(result.get("event_id", "")).strip()
        before_version = result.get("before_version")
        after_version = result.get("after_version")
        if (
            not isinstance(before_version, int)
            or isinstance(before_version, bool)
            or not isinstance(after_version, int)
            or isinstance(after_version, bool)
        ):
            raise RuntimeError("invalid_calendar_cancel_version")
        if before_version != expected_version:
            raise RuntimeError("calendar_cancel_before_version_mismatch")
        if after_version not in {before_version, before_version + 1}:
            raise RuntimeError("invalid_calendar_cancel_version_transition")
        if status != "succeeded" or not event_id:
            raise RuntimeError("invalid_calendar_cancel_receipt")

        # The Core-owned resource is the authority for identity. Android may
        # advance its version/state, but it may not retarget an operation ID to
        # another event or return a receipt for another scoped handle.
        if core_event_id is not None and event_id != core_event_id:
            raise RuntimeError("calendar_cancel_event_id_mismatch")
        state = dict(resource.state)
        state["status"] = "cancelled"
        if after_version == resource.version + 1:
            resource = ctx["store"].update_resource(
                call.resource_ref,
                expected_version=resource.version,
                version=after_version,
                state=state,
            )
        elif after_version == resource.version and state != resource.state:
            raise RuntimeError("calendar_cancel_state_changed_without_version")
        elif after_version != resource.version:
            # The gateway checked expected_version against the live Core
            # resource immediately before the effect. Reaching this branch
            # means the Android receipt cannot be reconciled monotonically.
            raise RuntimeError("calendar_cancel_core_version_mismatch")
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data=dict(result) | {
                "resource_ref": resource.resource_ref,
                "resource_version": resource.version,
                "state": dict(resource.state),
            },
        )

    def reconcile_cancel(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        return cancel_with_operation(call, ctx, receipt.operation_id)

    gateway.register(ToolSpec(
        "calendar_create_event",
        create_event,
        read_only=False,
        side_effect=True,
        requires_authorization=True,
        reconciler=reconcile_create,
        risk="R2",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="versioned_domain_receipt_and_readback",
        description=(
            "Create one Calendar event under the active intent. The Core supplies "
            "the hidden operation identity and links the returned calendar resource."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "title": {"type": "string"},
                "start_time": {"type": "integer"},
                "end_time": {"type": "integer"},
                "location": {"type": "string"},
                "description": {"type": "string"},
            },
            "required": ["intent_id", "title", "start_time", "end_time"],
        },
    ))
    gateway.register(ToolSpec(
        "calendar_get_event",
        get_event,
        read_only=True,
        resource_projector=project_calendar_resource,
        risk="R0",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="versioned_domain_readback",
        description="Read a current Calendar event and resource version.",
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string", "description": "Active intent that owns this read."},
                "resource_ref": {"type": "string", "description": "Exact calendar:<handle> resource_ref."},
            },
            "required": ["intent_id", "resource_ref"],
        },
    ))
    gateway.register(ToolSpec(
        "calendar_update_event",
        update_event,
        read_only=False,
        side_effect=True,
        requires_authorization=True,
        reconciler=reconcile_update,
        risk="R2",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="versioned_domain_receipt_and_readback",
        description=(
            "Update one owned Calendar event using its exact resource_ref and "
            "latest expected_version. Omitted fields retain their current values."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "resource_ref": {
                    "type": "string",
                    "description": "Exact authorized calendar:<handle> resource_ref.",
                },
                "expected_version": {
                    "type": "integer",
                    "description": "Latest resource_version returned by calendar_get_event.",
                },
                "title": {"type": "string"},
                "start_time": {"type": "integer"},
                "end_time": {"type": "integer"},
                "location": {"type": "string"},
                "description": {"type": "string"},
                "unique_key": {
                    "type": "string",
                    "description": "Stable idempotency key for this update decision.",
                },
            },
            "required": [
                "intent_id", "resource_ref", "expected_version", "unique_key",
            ],
        },
    ))
    gateway.register(ToolSpec("calendar_cancel_event", cancel_event, read_only=False, side_effect=True,
                              requires_authorization=True,
                              reconciler=reconcile_cancel,
                              risk="R2",
                              execution_mode="typed_direct",
                              execution_identity="trusted_research_instrumentation",
                              fallback_policy="never",
                              verification="versioned_domain_receipt_and_readback",
                              description="Cancel one Calendar event using expected_version and scoped authority.",
                              input_schema={
                                  "type": "object",
                                  "properties": {
                                      "intent_id": {"type": "string"},
                                      "resource_ref": {
                                          "type": "string",
                                          "description": "Exact authorized calendar:<handle> resource_ref.",
                                      },
                                      "expected_version": {
                                          "type": "integer",
                                          "description": "resource_version returned by calendar_get_event.",
                                      },
                                      "unique_key": {
                                          "type": "string",
                                          "description": "Stable idempotency key for this cancellation decision.",
                                      },
                                  },
                                  "required": ["intent_id", "resource_ref", "expected_version", "unique_key"],
                              }))
