"""Strict, transport-neutral messages for the evaluator-owned World plane.

This module is data-only: no task/checkpoint fields, Agent delivery, network,
ADB, or App implementation details belong here.
"""

from __future__ import annotations

import math
import re
from collections.abc import Mapping
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, TypeAlias


CONTROL_PROTOCOL = "osnativeworld.world.control.v1"
CAPABILITY_PROTOCOL = "osnativeworld.world.app_capability.v1"

JsonScalar: TypeAlias = None | bool | int | float | str
JsonValue: TypeAlias = JsonScalar | list["JsonValue"] | dict[str, "JsonValue"]


class ProtocolValidationError(ValueError):
    """Raised when a World protocol object fails closed validation."""


_APP_ID = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_STABLE_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$")
_NAME = re.compile(r"^[a-z][a-z0-9_]*(?:[.-][a-z0-9_]+)*$")
_FIELD = re.compile(r"^[A-Za-z_][A-Za-z0-9_.-]{0,127}$")


def _object(value: Any, where: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise ProtocolValidationError(f"{where} must be an object")
    return value


def _exact(raw: Mapping[str, Any], fields: set[str], where: str) -> None:
    unknown = set(raw) - fields
    if unknown:
        raise ProtocolValidationError(
            f"{where} contains unsupported fields: {sorted(map(str, unknown))}"
        )


def _text(value: Any, pattern: re.Pattern[str], where: str) -> str:
    if not isinstance(value, str) or pattern.fullmatch(value) is None:
        raise ProtocolValidationError(f"{where} has an invalid identifier")
    return value


def _at(value: Any, where: str) -> str:
    if not isinstance(value, str) or not value or len(value) > 64:
        raise ProtocolValidationError(f"{where} must be a bounded ISO-8601 string")
    normalized = value[:-1] + "+00:00" if value.endswith(("Z", "z")) else value
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError as exc:
        raise ProtocolValidationError(f"{where} must be a valid ISO-8601 timestamp") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ProtocolValidationError(f"{where} must include an explicit UTC offset or Z")
    return value


def _json(value: Any, where: str, active: set[int] | None = None) -> JsonValue:
    """Copy only strict JSON values; reject NaN, non-string keys, and cycles."""

    if value is None or isinstance(value, (bool, str, int)):
        return value
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ProtocolValidationError(f"{where} must not contain NaN or Infinity")
        return value
    containers = active if active is not None else set()
    if isinstance(value, Mapping):
        identity = id(value)
        if identity in containers:
            raise ProtocolValidationError(f"{where} must not contain a cycle")
        containers.add(identity)
        try:
            result: dict[str, JsonValue] = {}
            for key, child in value.items():
                if not isinstance(key, str):
                    raise ProtocolValidationError(f"{where} must contain only string keys")
                result[key] = _json(child, f"{where}.{key}", containers)
            return result
        finally:
            containers.remove(identity)
    if isinstance(value, list):
        identity = id(value)
        if identity in containers:
            raise ProtocolValidationError(f"{where} must not contain a cycle")
        containers.add(identity)
        try:
            return [
                _json(child, f"{where}[{index}]", containers)
                for index, child in enumerate(value)
            ]
        finally:
            containers.remove(identity)
    raise ProtocolValidationError(
        f"{where} contains non-JSON value of type {type(value).__name__}"
    )


def _json_object(value: Any, where: str) -> dict[str, JsonValue]:
    result = _json(_object(value, where), where)
    assert isinstance(result, dict)
    return result


def _names(value: Any, pattern: re.Pattern[str], where: str) -> tuple[str, ...]:
    if not isinstance(value, list):
        raise ProtocolValidationError(f"{where} must be an array")
    result = tuple(
        _text(item, pattern, f"{where}[{index}]")
        for index, item in enumerate(value)
    )
    if len(set(result)) != len(result):
        raise ProtocolValidationError(f"{where} must not contain duplicates")
    return result


@dataclass(frozen=True)
class ResetScene:
    """A baseline plus per-case system/App overlays at one absolute start time."""

    scene_id: str
    seed: str
    start_at: str
    apps: Mapping[str, Mapping[str, JsonValue]] = field(default_factory=dict)
    system: Mapping[str, JsonValue] = field(default_factory=dict)

    def __post_init__(self) -> None:
        object.__setattr__(
            self, "scene_id", _text(self.scene_id, _STABLE_ID, "scene.scene_id")
        )
        object.__setattr__(self, "seed", _text(self.seed, _STABLE_ID, "scene.seed"))
        object.__setattr__(self, "start_at", _at(self.start_at, "scene.start_at"))
        apps: dict[str, dict[str, JsonValue]] = {}
        for raw_app, state in _object(self.apps, "scene.apps").items():
            app = _text(raw_app, _APP_ID, "scene.apps key")
            apps[app] = _json_object(state, f"scene.apps.{app}")
        object.__setattr__(self, "apps", apps)
        object.__setattr__(self, "system", _json_object(self.system, "scene.system"))

    @classmethod
    def from_mapping(cls, value: Any) -> "ResetScene":
        raw = _object(value, "scene")
        _exact(raw, {"scene_id", "seed", "start_at", "apps", "system"}, "scene")
        return cls(
            raw.get("scene_id"),
            raw.get("seed"),
            raw.get("start_at"),
            _object(raw.get("apps", {}), "scene.apps"),
            _object(raw.get("system", {}), "scene.system"),
        )

    def to_dict(self) -> dict[str, JsonValue]:
        return {
            "scene_id": self.scene_id,
            "seed": self.seed,
            "start_at": self.start_at,
            "apps": _json_object(self.apps, "scene.apps"),
            "system": _json_object(self.system, "scene.system"),
        }


@dataclass(frozen=True)
class ResetCommand:
    scene: ResetScene

    def __post_init__(self) -> None:
        if not isinstance(self.scene, ResetScene):
            raise ProtocolValidationError("RESET.scene must be a ResetScene")

    def to_dict(self) -> dict[str, JsonValue]:
        return {
            "protocol": CONTROL_PROTOCOL,
            "command": "RESET",
            "scene": self.scene.to_dict(),
        }


@dataclass(frozen=True)
class ApplyCommand:
    at: str
    event_id: str
    app: str
    operation: str
    payload: Mapping[str, JsonValue]

    def __post_init__(self) -> None:
        object.__setattr__(self, "at", _at(self.at, "APPLY.at"))
        object.__setattr__(
            self, "event_id", _text(self.event_id, _STABLE_ID, "APPLY.event_id")
        )
        object.__setattr__(self, "app", _text(self.app, _APP_ID, "APPLY.app"))
        object.__setattr__(
            self, "operation", _text(self.operation, _NAME, "APPLY.operation")
        )
        object.__setattr__(self, "payload", _json_object(self.payload, "APPLY.payload"))

    def to_dict(self) -> dict[str, JsonValue]:
        return {
            "protocol": CONTROL_PROTOCOL,
            "command": "APPLY",
            "at": self.at,
            "event_id": self.event_id,
            "app": self.app,
            "operation": self.operation,
            "payload": _json_object(self.payload, "APPLY.payload"),
        }


@dataclass(frozen=True)
class ReadbackCommand:
    app: str
    projection: str = "canonical"

    def __post_init__(self) -> None:
        object.__setattr__(self, "app", _text(self.app, _APP_ID, "READBACK.app"))
        object.__setattr__(
            self, "projection", _text(self.projection, _NAME, "READBACK.projection")
        )

    def to_dict(self) -> dict[str, JsonValue]:
        return {
            "protocol": CONTROL_PROTOCOL,
            "command": "READBACK",
            "app": self.app,
            "projection": self.projection,
        }


WorldCommand: TypeAlias = ResetCommand | ApplyCommand | ReadbackCommand


def parse_command(value: Any) -> WorldCommand:
    """Parse one command without performing any side effect."""

    raw = _object(value, "command")
    if raw.get("protocol") != CONTROL_PROTOCOL:
        raise ProtocolValidationError(f"protocol must be {CONTROL_PROTOCOL!r}")
    command = raw.get("command")
    if command == "RESET":
        _exact(raw, {"protocol", "command", "scene"}, "RESET")
        return ResetCommand(ResetScene.from_mapping(raw.get("scene")))
    if command == "APPLY":
        _exact(
            raw,
            {"protocol", "command", "at", "event_id", "app", "operation", "payload"},
            "APPLY",
        )
        return ApplyCommand(
            raw.get("at"),
            raw.get("event_id"),
            raw.get("app"),
            raw.get("operation"),
            _object(raw.get("payload"), "APPLY.payload"),
        )
    if command == "READBACK":
        _exact(raw, {"protocol", "command", "app", "projection"}, "READBACK")
        return ReadbackCommand(raw.get("app"), raw.get("projection", "canonical"))
    raise ProtocolValidationError("command must be RESET, APPLY, or READBACK")


@dataclass(frozen=True)
class OperationCapability:
    """Allowed payload keys for one App-owned APPLY operation."""

    operation: str
    required_payload_fields: tuple[str, ...] = ()
    optional_payload_fields: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        object.__setattr__(
            self, "operation", _text(self.operation, _NAME, "operation.operation")
        )
        required = tuple(
            _text(name, _FIELD, f"operation.required[{index}]")
            for index, name in enumerate(self.required_payload_fields)
        )
        optional = tuple(
            _text(name, _FIELD, f"operation.optional[{index}]")
            for index, name in enumerate(self.optional_payload_fields)
        )
        if len(set(required)) != len(required) or len(set(optional)) != len(optional):
            raise ProtocolValidationError("operation payload fields must be unique")
        overlap = set(required) & set(optional)
        if overlap:
            raise ProtocolValidationError(
                f"operation payload fields cannot be both required and optional: {sorted(overlap)}"
            )
        object.__setattr__(self, "required_payload_fields", required)
        object.__setattr__(self, "optional_payload_fields", optional)

    @classmethod
    def from_mapping(cls, value: Any) -> "OperationCapability":
        raw = _object(value, "operation")
        _exact(raw, {"operation", "required", "optional"}, "operation")
        return cls(
            raw.get("operation"),
            _names(raw.get("required", []), _FIELD, "operation.required"),
            _names(raw.get("optional", []), _FIELD, "operation.optional"),
        )

    def validate_payload(self, value: Any) -> dict[str, JsonValue]:
        payload = _json_object(value, f"{self.operation}.payload")
        required = set(self.required_payload_fields)
        missing = required - set(payload)
        if missing:
            raise ProtocolValidationError(
                f"{self.operation}.payload is missing required fields: {sorted(missing)}"
            )
        unknown = set(payload) - required - set(self.optional_payload_fields)
        if unknown:
            raise ProtocolValidationError(
                f"{self.operation}.payload contains unsupported fields: {sorted(unknown)}"
            )
        return payload

    def to_dict(self) -> dict[str, JsonValue]:
        return {
            "operation": self.operation,
            "required": list(self.required_payload_fields),
            "optional": list(self.optional_payload_fields),
        }


@dataclass(frozen=True)
class AppCapabilityDescriptor:
    """Transport-neutral RESET/APPLY/READBACK discovery for one App."""

    app: str
    reset_supported: bool
    operations: tuple[OperationCapability, ...] = ()
    readback_projections: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        object.__setattr__(self, "app", _text(self.app, _APP_ID, "capability.app"))
        if not isinstance(self.reset_supported, bool):
            raise ProtocolValidationError("capability.reset_supported must be boolean")
        operations = tuple(self.operations)
        if any(not isinstance(item, OperationCapability) for item in operations):
            raise ProtocolValidationError("capability.operations contains an invalid value")
        if len({item.operation for item in operations}) != len(operations):
            raise ProtocolValidationError("capability operations must have unique names")
        projections = tuple(
            _text(name, _NAME, f"capability.readback[{index}]")
            for index, name in enumerate(self.readback_projections)
        )
        if len(set(projections)) != len(projections):
            raise ProtocolValidationError("capability readback projections must be unique")
        object.__setattr__(self, "operations", operations)
        object.__setattr__(self, "readback_projections", projections)

    @classmethod
    def from_mapping(cls, value: Any) -> "AppCapabilityDescriptor":
        raw = _object(value, "capability")
        _exact(
            raw,
            {"protocol", "app", "reset", "operations", "readback"},
            "capability",
        )
        if raw.get("protocol") != CAPABILITY_PROTOCOL:
            raise ProtocolValidationError(f"protocol must be {CAPABILITY_PROTOCOL!r}")
        reset = raw.get("reset")
        if not isinstance(reset, bool):
            raise ProtocolValidationError("capability.reset must be boolean")
        operations = raw.get("operations")
        if not isinstance(operations, list):
            raise ProtocolValidationError("capability.operations must be an array")
        return cls(
            raw.get("app"),
            reset,
            tuple(OperationCapability.from_mapping(item) for item in operations),
            _names(raw.get("readback"), _NAME, "capability.readback"),
        )

    def operation(self, name: str) -> OperationCapability:
        requested = _text(name, _NAME, "operation")
        for operation in self.operations:
            if operation.operation == requested:
                return operation
        raise ProtocolValidationError(
            f"App {self.app!r} does not support APPLY operation {requested!r}"
        )

    def to_dict(self) -> dict[str, JsonValue]:
        return {
            "protocol": CAPABILITY_PROTOCOL,
            "app": self.app,
            "reset": self.reset_supported,
            "operations": [operation.to_dict() for operation in self.operations],
            "readback": list(self.readback_projections),
        }


__all__ = [
    "ApplyCommand",
    "AppCapabilityDescriptor",
    "CAPABILITY_PROTOCOL",
    "CONTROL_PROTOCOL",
    "JsonValue",
    "OperationCapability",
    "ProtocolValidationError",
    "ReadbackCommand",
    "ResetCommand",
    "ResetScene",
    "WorldCommand",
    "parse_command",
]
