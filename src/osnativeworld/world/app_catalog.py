"""Declarative inventory of evaluator-owned App world controls.

The catalog is deliberately transport-neutral.  It says which business
operation exists and which payload fields it accepts; the Android backend is
responsible for translating a binding into an existing App receiver/adapter.
Nothing in this module is an Agent capability.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from importlib.resources import files
from pathlib import Path
from typing import Any, Mapping


CATALOG_PROTOCOL = "osnativeworld.world.app_catalog.v1"
EXPECTED_APPS = frozenset(
    {
        "calendar",
        "fooddelivery",
        "shopping",
        "payment",
        "ticketbooking",
        "hotelbooking",
        "healthmanager",
        "smarthome",
        "sms",
        "mqq",
        "mdidi",
        "mweibo",
        "mgaode",
    }
)
SUPPORT_LEVELS = frozenset({"implemented", "app_change_required"})
NOTIFICATION_POLICIES = frozenset({"none", "app_policy", "always"})
RESET_MODES = frozenset({"arbitrary_state", "fixed_seed_plus_events"})
READBACK_TRANSPORTS = frozenset({"content_provider", "run_as_sqlite"})
BINDING_KINDS = frozenset(
    {
        "legacy_merge",
        "messages_receive",
        "phoneworld_event",
        "calendar_world_event",
        "smarthome_member_set",
        "smarthome_access_set",
    }
)


class AppCatalogError(ValueError):
    """The checked-in App control catalog is malformed or inconsistent."""


def _mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise AppCatalogError(f"{label} must be an object")
    return value


def _only(raw: Mapping[str, Any], allowed: set[str], label: str) -> None:
    unknown = set(raw) - allowed
    if unknown:
        raise AppCatalogError(f"{label} contains unsupported fields: {sorted(unknown)}")


def _string(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise AppCatalogError(f"{label} must be a non-empty string")
    return value


def _string_tuple(value: Any, label: str) -> tuple[str, ...]:
    if not isinstance(value, list):
        raise AppCatalogError(f"{label} must be an array")
    result = tuple(_string(item, f"{label}[{index}]") for index, item in enumerate(value))
    if len(set(result)) != len(result):
        raise AppCatalogError(f"{label} must not contain duplicates")
    return result


@dataclass(frozen=True)
class OperationBinding:
    kind: str
    target: str | None = None
    identity_field: str | None = None
    event_kind: str | None = None
    fixed_changes: Mapping[str, Any] | None = None

    @classmethod
    def from_mapping(cls, value: Any, label: str) -> "OperationBinding":
        raw = _mapping(value, label)
        _only(
            raw,
            {"kind", "target", "identity_field", "event_kind", "fixed_changes"},
            label,
        )
        kind = _string(raw.get("kind"), f"{label}.kind")
        if kind not in BINDING_KINDS:
            raise AppCatalogError(f"{label}.kind is unsupported: {kind}")
        target = raw.get("target")
        if target is not None:
            target = _string(target, f"{label}.target")
        identity_field = raw.get("identity_field")
        if identity_field is not None:
            identity_field = _string(identity_field, f"{label}.identity_field")
        event_kind = raw.get("event_kind")
        if event_kind is not None:
            event_kind = _string(event_kind, f"{label}.event_kind")
        fixed_changes = raw.get("fixed_changes")
        if fixed_changes is not None:
            fixed_changes = dict(_mapping(fixed_changes, f"{label}.fixed_changes"))

        if kind in {
            "legacy_merge",
            "messages_receive",
            "phoneworld_event",
            "smarthome_member_set",
            "smarthome_access_set",
        } and target is None:
            raise AppCatalogError(f"{label}.target is required for {kind}")
        if kind == "phoneworld_event" and event_kind is None:
            raise AppCatalogError(f"{label}.event_kind is required for phoneworld_event")
        return cls(kind, target, identity_field, event_kind, fixed_changes)

    def to_dict(self) -> dict[str, Any]:
        result: dict[str, Any] = {"kind": self.kind}
        for key in ("target", "identity_field", "event_kind"):
            value = getattr(self, key)
            if value is not None:
                result[key] = value
        if self.fixed_changes is not None:
            result["fixed_changes"] = dict(self.fixed_changes)
        return result


@dataclass(frozen=True)
class AppOperation:
    operation_id: str
    support: str
    entity: str
    required: tuple[str, ...]
    mutable_fields: tuple[str, ...]
    notification: str
    binding: OperationBinding | None

    @classmethod
    def from_mapping(cls, operation_id: str, value: Any, label: str) -> "AppOperation":
        raw = _mapping(value, label)
        _only(
            raw,
            {
                "support",
                "entity",
                "required",
                "mutable_fields",
                "notification",
                "binding",
            },
            label,
        )
        support = _string(raw.get("support"), f"{label}.support")
        if support not in SUPPORT_LEVELS:
            raise AppCatalogError(f"{label}.support is unsupported: {support}")
        notification = _string(raw.get("notification"), f"{label}.notification")
        if notification not in NOTIFICATION_POLICIES:
            raise AppCatalogError(f"{label}.notification is unsupported: {notification}")
        required = _string_tuple(raw.get("required"), f"{label}.required")
        mutable_fields = _string_tuple(raw.get("mutable_fields"), f"{label}.mutable_fields")
        # Upsert contracts legitimately require a subset of their writable
        # fields (for example title/start/end on a newly seeded calendar
        # event), so required and mutable may overlap.
        raw_binding = raw.get("binding")
        binding = (
            None
            if raw_binding is None
            else OperationBinding.from_mapping(raw_binding, f"{label}.binding")
        )
        if support == "implemented" and binding is None:
            raise AppCatalogError(f"{label} is implemented but has no binding")
        if support == "app_change_required" and binding is not None:
            raise AppCatalogError(f"{label} needs an App change and must not claim a binding")
        return cls(
            operation_id=_string(operation_id, f"{label}.operation_id"),
            support=support,
            entity=_string(raw.get("entity"), f"{label}.entity"),
            required=required,
            mutable_fields=mutable_fields,
            notification=notification,
            binding=binding,
        )

    @property
    def executable(self) -> bool:
        return self.support == "implemented" and self.binding is not None

    def validate_payload(self, payload: Mapping[str, Any]) -> None:
        raw = _mapping(payload, f"payload for {self.operation_id}")
        missing = set(self.required) - set(raw)
        if missing:
            raise AppCatalogError(
                f"{self.operation_id} payload is missing required fields: {sorted(missing)}"
            )

        # Operations with a `changes` object expose mutable fields inside that
        # object.  Other operations expose them directly at the top level.
        top_level_allowed = set(self.required)
        if "changes" not in self.required:
            top_level_allowed.update(self.mutable_fields)
        unknown = set(raw) - top_level_allowed
        if unknown:
            raise AppCatalogError(
                f"{self.operation_id} payload contains unsupported fields: {sorted(unknown)}"
            )
        if "changes" in self.required:
            changes = _mapping(raw.get("changes"), f"{self.operation_id}.changes")
            if not changes:
                raise AppCatalogError(f"{self.operation_id}.changes must not be empty")
            unsupported = set(changes) - set(self.mutable_fields)
            if unsupported:
                raise AppCatalogError(
                    f"{self.operation_id}.changes contains unsupported fields: "
                    f"{sorted(unsupported)}"
                )


@dataclass(frozen=True)
class AppCapability:
    app_id: str
    package_name: str
    state_key: str
    reset_mode: str
    reset_entities: tuple[str, ...]
    accepted_reset_keys: tuple[str, ...]
    readback_transport: str
    operations: Mapping[str, AppOperation]

    def operation(self, operation_id: str, *, executable: bool = False) -> AppOperation:
        try:
            operation = self.operations[operation_id]
        except KeyError as exc:
            raise AppCatalogError(
                f"App {self.app_id!r} has no operation {operation_id!r}"
            ) from exc
        if executable and not operation.executable:
            raise AppCatalogError(
                f"{self.app_id}.{operation_id} requires an App-side change before it can run"
            )
        return operation


@dataclass(frozen=True)
class AppControlCatalog:
    schema_version: int
    catalog_id: str
    apps: Mapping[str, AppCapability]

    @classmethod
    def load(cls, path: str | Path | None = None) -> "AppControlCatalog":
        if path is None:
            resource = files("osnativeworld.world").joinpath("apps_v1.json")
            raw = json.loads(resource.read_text(encoding="utf-8"))
        else:
            raw = json.loads(Path(path).read_text(encoding="utf-8"))
        return cls.from_mapping(raw)

    @classmethod
    def from_mapping(cls, value: Any) -> "AppControlCatalog":
        raw = _mapping(value, "App control catalog")
        _only(raw, {"schema_version", "catalog_id", "support_levels", "apps"}, "catalog")
        if raw.get("schema_version") != 1:
            raise AppCatalogError("catalog.schema_version must be 1")
        declared_support = frozenset(
            _string_tuple(raw.get("support_levels"), "catalog.support_levels")
        )
        if declared_support != SUPPORT_LEVELS:
            raise AppCatalogError(
                "catalog.support_levels must declare implemented and app_change_required"
            )
        raw_apps = _mapping(raw.get("apps"), "catalog.apps")
        if set(raw_apps) != EXPECTED_APPS:
            missing = sorted(EXPECTED_APPS - set(raw_apps))
            extra = sorted(set(raw_apps) - EXPECTED_APPS)
            raise AppCatalogError(
                f"catalog.apps must contain the frozen 13 Apps; missing={missing}, extra={extra}"
            )
        apps: dict[str, AppCapability] = {}
        for app_id, value in raw_apps.items():
            label = f"catalog.apps.{app_id}"
            app = _mapping(value, label)
            _only(
                app,
                {"package_name", "state_key", "reset", "readback", "operations"},
                label,
            )
            reset = _mapping(app.get("reset"), f"{label}.reset")
            _only(
                reset,
                {"mode", "entities", "accepted_overlay_keys"},
                f"{label}.reset",
            )
            reset_mode = _string(reset.get("mode"), f"{label}.reset.mode")
            if reset_mode not in RESET_MODES:
                raise AppCatalogError(f"{label}.reset.mode is unsupported: {reset_mode}")
            readback = _mapping(app.get("readback"), f"{label}.readback")
            _only(readback, {"canonical", "transport"}, f"{label}.readback")
            if readback.get("canonical") is not True:
                raise AppCatalogError(f"{label}.readback.canonical must be true")
            readback_transport = _string(
                readback.get("transport"), f"{label}.readback.transport"
            )
            if readback_transport not in READBACK_TRANSPORTS:
                raise AppCatalogError(
                    f"{label}.readback.transport is unsupported: {readback_transport}"
                )
            raw_operations = _mapping(app.get("operations"), f"{label}.operations")
            if not raw_operations:
                raise AppCatalogError(f"{label}.operations must not be empty")
            operations = {
                operation_id: AppOperation.from_mapping(
                    operation_id,
                    operation,
                    f"{label}.operations.{operation_id}",
                )
                for operation_id, operation in raw_operations.items()
            }
            apps[app_id] = AppCapability(
                app_id=app_id,
                package_name=_string(app.get("package_name"), f"{label}.package_name"),
                state_key=_string(app.get("state_key"), f"{label}.state_key"),
                reset_mode=reset_mode,
                reset_entities=_string_tuple(reset.get("entities"), f"{label}.reset.entities"),
                accepted_reset_keys=_string_tuple(
                    reset.get("accepted_overlay_keys", reset.get("entities")),
                    f"{label}.reset.accepted_overlay_keys",
                ),
                readback_transport=readback_transport,
                operations=operations,
            )
        return cls(1, _string(raw.get("catalog_id"), "catalog.catalog_id"), apps)

    def app(self, app_id: str) -> AppCapability:
        try:
            return self.apps[app_id]
        except KeyError as exc:
            raise AppCatalogError(f"unknown App: {app_id}") from exc

    def listing(self) -> dict[str, Any]:
        return {
            "protocol": CATALOG_PROTOCOL,
            "catalog_id": self.catalog_id,
            "apps": {
                app_id: {
                    "package_name": app.package_name,
                    "reset": {
                        "mode": app.reset_mode,
                        "entities": list(app.reset_entities),
                        "accepted_keys": list(app.accepted_reset_keys),
                    },
                    "readback": {
                        "canonical": True,
                        "transport": app.readback_transport,
                    },
                    "operations": {
                        operation_id: {
                            "support": operation.support,
                            "required": list(operation.required),
                            "mutable_fields": list(operation.mutable_fields),
                            "notification": operation.notification,
                        }
                        for operation_id, operation in sorted(app.operations.items())
                    },
                }
                for app_id, app in sorted(self.apps.items())
            },
        }


__all__ = [
    "AppCapability",
    "AppCatalogError",
    "AppControlCatalog",
    "AppOperation",
    "CATALOG_PROTOCOL",
    "EXPECTED_APPS",
    "OperationBinding",
]
