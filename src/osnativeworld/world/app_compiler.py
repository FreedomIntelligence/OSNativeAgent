"""Compile semantic App operations into small Android-backend instructions."""

from __future__ import annotations

import copy
from dataclasses import dataclass
from typing import Any, Mapping

from .app_catalog import AppCatalogError, AppOperation, OperationBinding


@dataclass(frozen=True)
class CompiledAppOperation:
    """One backend instruction produced from a catalog operation.

    ``mutation_operation`` and ``arguments`` are compatible with the existing
    evaluator-side Android adapters.  ``direct_payload`` is used only when an
    App already has a dedicated evaluator WORLD_EVENT receiver (Calendar).
    """

    binding_kind: str
    target: str | None
    mutation_operation: str | None
    arguments: Mapping[str, Any]
    direct_payload: Mapping[str, Any] | None = None


def _format_target(binding: OperationBinding, payload: Mapping[str, Any]) -> str:
    assert binding.target is not None
    try:
        return binding.target.format_map(payload)
    except KeyError as exc:
        raise AppCatalogError(
            f"binding target {binding.target!r} needs missing payload field {exc.args[0]!r}"
        ) from exc


def compile_app_operation(
    operation: AppOperation,
    payload: Mapping[str, Any],
    *,
    event_id: str,
    at_epoch_ms: int,
) -> CompiledAppOperation:
    """Validate and compile one semantic operation without doing I/O."""

    if not operation.executable or operation.binding is None:
        raise AppCatalogError(
            f"{operation.operation_id} requires an App-side change before it can run"
        )
    operation.validate_payload(payload)
    value = copy.deepcopy(dict(payload))
    binding = operation.binding

    if binding.kind == "legacy_merge":
        changes = value.get("changes")
        if changes is None:
            changes = {}
        if not isinstance(changes, Mapping):
            raise AppCatalogError(f"{operation.operation_id}.changes must be an object")
        arguments = copy.deepcopy(dict(changes))
        if binding.fixed_changes:
            arguments.update(copy.deepcopy(dict(binding.fixed_changes)))
        if not arguments:
            raise AppCatalogError(f"{operation.operation_id} compiles to an empty mutation")
        return CompiledAppOperation(
            binding_kind=binding.kind,
            target=_format_target(binding, value),
            mutation_operation="merge",
            arguments=arguments,
        )

    if binding.kind == "messages_receive":
        message_id = value.pop("message_id")
        value.setdefault("timestamp", at_epoch_ms)
        return CompiledAppOperation(
            binding_kind=binding.kind,
            target=_format_target(binding, {"message_id": message_id}),
            mutation_operation="set",
            arguments={"value": value},
        )

    if binding.kind == "phoneworld_event":
        # The old PhoneWorld receivers require these two transport fields.
        # They remain derived control metadata and are never duplicated in a
        # benchmark template payload.
        value["event_id"] = event_id
        value["logical_ts"] = at_epoch_ms
        return CompiledAppOperation(
            binding_kind=binding.kind,
            target=_format_target(binding, value),
            mutation_operation="append",
            arguments=value,
        )

    if binding.kind == "calendar_world_event":
        direct = value
        direct["event_id"] = event_id
        direct["occurred_at"] = at_epoch_ms
        return CompiledAppOperation(
            binding_kind=binding.kind,
            target=None,
            mutation_operation=None,
            arguments={},
            direct_payload=direct,
        )

    if binding.kind == "smarthome_member_set":
        changes = value["changes"]
        assert isinstance(changes, Mapping)
        if "status" not in changes:
            raise AppCatalogError("household_member.update.changes requires status")
        arguments = {"value": copy.deepcopy(changes["status"])}
        if "reason" in changes:
            arguments["reason"] = copy.deepcopy(changes["reason"])
        return CompiledAppOperation(
            binding_kind=binding.kind,
            target=_format_target(binding, value),
            mutation_operation="set",
            arguments=arguments,
        )

    if binding.kind == "smarthome_access_set":
        changes = value["changes"]
        assert isinstance(changes, Mapping)
        if "can_control" not in changes:
            raise AppCatalogError("device_access.update.changes requires can_control")
        arguments = {"value": copy.deepcopy(changes["can_control"])}
        if "reason" in changes:
            arguments["reason"] = copy.deepcopy(changes["reason"])
        return CompiledAppOperation(
            binding_kind=binding.kind,
            target=_format_target(binding, value),
            mutation_operation="set",
            arguments=arguments,
        )

    raise AppCatalogError(f"unsupported binding compiler: {binding.kind}")


__all__ = ["CompiledAppOperation", "compile_app_operation"]
