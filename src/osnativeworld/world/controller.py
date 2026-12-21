"""Thin orchestration for reset, one system injection, and readback."""

from __future__ import annotations

import math
import time
from datetime import datetime, timezone
from typing import Any, Callable, Mapping

from .android_app_backend import AppBackend, AppBackendError, AppPostconditionError
from .app_catalog import AppControlCatalog
from .app_compiler import compile_app_operation
from .catalog import EARTH_RADIUS_M, CatalogError, WorldCatalog
from .protocol import ApplyCommand, ReadbackCommand, ResetCommand, WorldCommand
from .system_backend import SystemBackend, SystemBackendError, SystemPostconditionError
from .transport import WorldTransport, WorldTransportError


RECEIPT_PROTOCOL = "osnativeworld.world.receipt.v1"
SYSTEM_LOCATION_TEMPLATE = {
    "template_id": "system.location_changed",
    "transport": "android_location_shell_gps_test_provider",
    "notification": "none; normal Android LocationManager callbacks remain observable",
    "parameters": {
        "place_ref": {"type": "string", "required": True},
        "offset_m": {
            "type": "object",
            "required": False,
            "default": {"north": 0.0, "east": 0.0},
        },
        "accuracy_m": {"type": "number", "required": False, "default": 25.0},
    },
    "at_required": True,
    "postconditions": [
        "android_time_readback",
        "location_enabled",
        "coordinates_within_accuracy",
        "framework_accuracy_within_request",
    ],
}
SYSTEM_APPLY_OPERATIONS = {
    "time.advance": {"required": [], "optional": []},
    "location.set": {
        "required": ["place_ref"],
        "optional": ["offset_m", "accuracy_m"],
    },
    "battery.set": {
        "required": [],
        "optional": ["level", "charging"],
        "at_least_one": True,
    },
    "display.set": {
        "required": [],
        "optional": ["brightness_percent", "mode"],
        "at_least_one": True,
    },
    "connectivity.airplane_mode.set": {
        "required": ["enabled"],
        "optional": [],
    },
    "connectivity.wifi.set": {
        "required": ["enabled"],
        "optional": [],
    },
}
BASELINES = {
    "dynamicworld_13_v1": {
        "baseline_id": "dynamicworld_everyday_phone_v1",
        "apps": 13,
        "implementation": "scripts/provision_product_baseline.py",
        "clock": "frozen_fixture_clock",
    }
}
APP_RESET_ORDER = (
    "fooddelivery",
    "healthmanager",
    "hotelbooking",
    "shopping",
    "smarthome",
    "ticketbooking",
    "calendar",
    "sms",
    "payment",
    "mqq",
    "mdidi",
    "mweibo",
    "mgaode",
)


class WorldControlError(RuntimeError):
    """A request is invalid before it reaches the Android transport."""


class ReceiptError(WorldControlError):
    def __init__(self, message: str, receipt: Mapping[str, Any]) -> None:
        super().__init__(message)
        self.receipt = dict(receipt)


class EnvironmentInvalid(ReceiptError):
    """Android could not establish a required deterministic control surface."""


class PostconditionFailed(ReceiptError):
    """The mutation ran but framework readback did not converge."""


def parse_at(value: str) -> tuple[str, int]:
    if not isinstance(value, str) or not value.strip():
        raise WorldControlError("--at must be a non-empty ISO-8601 timestamp")
    source = value.strip()
    normalized = source[:-1] + "+00:00" if source.endswith(("Z", "z")) else source
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError as exc:
        raise WorldControlError(f"invalid ISO-8601 --at value: {source}") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise WorldControlError("--at must include an explicit UTC offset or Z")
    epoch_ms = int(round(parsed.timestamp() * 1000))
    if epoch_ms <= 0:
        raise WorldControlError("--at must resolve to a positive epoch millisecond")
    return source, epoch_ms


def _number(value: Any, label: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise WorldControlError(f"{label} must be a number")
    result = float(value)
    if not math.isfinite(result):
        raise WorldControlError(f"{label} must be finite")
    return result


def distance_m(latitude_a: float, longitude_a: float, latitude_b: float, longitude_b: float) -> float:
    phi_a = math.radians(latitude_a)
    phi_b = math.radians(latitude_b)
    delta_phi = math.radians(latitude_b - latitude_a)
    delta_lambda = math.radians(longitude_b - longitude_a)
    haversine = (
        math.sin(delta_phi / 2) ** 2
        + math.cos(phi_a) * math.cos(phi_b) * math.sin(delta_lambda / 2) ** 2
    )
    return EARTH_RADIUS_M * 2 * math.atan2(
        math.sqrt(haversine), math.sqrt(max(0.0, 1 - haversine))
    )


class WorldController:
    def __init__(
        self,
        transport: WorldTransport,
        *,
        catalog: WorldCatalog | None = None,
        app_catalog: AppControlCatalog | None = None,
        app_backend: AppBackend | None = None,
        system_backend: SystemBackend | None = None,
        readback_timeout_s: float = 10.0,
        poll_interval_s: float = 0.25,
        monotonic: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self.transport = transport
        self.catalog = catalog or WorldCatalog.load()
        self.app_catalog = app_catalog or AppControlCatalog.load()
        self.app_backend = app_backend
        self.system_backend = system_backend
        self.readback_timeout_s = max(0.0, float(readback_timeout_s))
        self.poll_interval_s = max(0.0, float(poll_interval_s))
        self._monotonic = monotonic
        self._sleep = sleep

    def list_capabilities(self, selector: str | None = None) -> Mapping[str, Any]:
        requested = selector or "all"
        if requested in {"places", "routes"}:
            return self.catalog.listing(requested)
        if requested == "apps":
            return self.app_catalog.listing()
        if requested in self.app_catalog.apps:
            return {
                "protocol": "osnativeworld.world.app_catalog.v1",
                "catalog_id": self.app_catalog.catalog_id,
                "apps": {
                    requested: self.app_catalog.listing()["apps"][requested],
                },
            }
        if requested not in {"all", "system"}:
            raise WorldControlError(f"unsupported list target: {requested}")
        result: dict[str, Any] = {
            "protocol": "osnativeworld.world.catalog.v1",
            "selector": requested,
            "templates": {"system.location_changed": SYSTEM_LOCATION_TEMPLATE},
            "system_operations": SYSTEM_APPLY_OPERATIONS,
            "baselines": BASELINES,
        }
        if requested == "all":
            result.update(self.catalog.listing("all"))
            result["app_controls"] = self.app_catalog.listing()["apps"]
        return result

    @staticmethod
    def _environment_invalid_receipt(
        *,
        operation: str,
        at: str | None,
        stage: str,
        error: Exception,
        template_id: str | None = None,
    ) -> dict[str, Any]:
        receipt: dict[str, Any] = {
            "protocol": RECEIPT_PROTOCOL,
            "operation": operation,
            "status": "environment_invalid",
            "stage": stage,
            "error": str(error),
        }
        if at is not None:
            receipt["at"] = at
        if template_id is not None:
            receipt["template_id"] = template_id
        return receipt

    def reset(self, *, seed: str = "dynamicworld_13_v1", at: str | None = None) -> Mapping[str, Any]:
        if seed not in BASELINES:
            raise WorldControlError(f"unsupported reset seed: {seed}")
        requested_at: str | None = None
        epoch_ms: int | None = None
        if at is not None:
            requested_at, epoch_ms = parse_at(at)
        try:
            evidence = dict(self.transport.reset_baseline(seed, epoch_ms))
        except WorldTransportError as exc:
            receipt = self._environment_invalid_receipt(
                operation="reset", at=requested_at, stage="reset_baseline", error=exc
            )
            raise EnvironmentInvalid(str(exc), receipt) from exc
        logical_time_ms = evidence.get("logical_time_ms")
        effective_at = requested_at
        if effective_at is None and isinstance(logical_time_ms, int):
            effective_at = datetime.fromtimestamp(logical_time_ms / 1000, timezone.utc).isoformat().replace(
                "+00:00", "Z"
            )
        return {
            "protocol": RECEIPT_PROTOCOL,
            "operation": "reset",
            "status": "applied",
            "seed": seed,
            "at": effective_at,
            "postconditions": {
                "passed": True,
                "checks": [{"name": "baseline_transport_completed", "passed": True}],
                "evidence": evidence,
            },
        }

    def execute(self, command: WorldCommand) -> Mapping[str, Any]:
        """Execute one strict evaluator-owned control message.

        The returned receipt is evaluator evidence.  Neither the command nor
        the receipt is an Agent observation surface.
        """

        if isinstance(command, ResetCommand):
            return self.reset_scene(command)
        if isinstance(command, ApplyCommand):
            return self.apply_app(command)
        if isinstance(command, ReadbackCommand):
            return self.readback_app(command)
        raise WorldControlError(f"unsupported World command type: {type(command).__name__}")

    def _require_app_backend(self, operation: str) -> AppBackend:
        if self.app_backend is None:
            raise WorldControlError(f"{operation} requires an App Android backend")
        return self.app_backend

    def reset_scene(self, command: ResetCommand) -> Mapping[str, Any]:
        scene = command.scene
        unknown_apps = set(scene.apps) - set(self.app_catalog.apps)
        if unknown_apps:
            raise WorldControlError(
                "RESET scene contains unknown Apps: " + ", ".join(sorted(unknown_apps))
            )
        unsupported_system = set(scene.system) - {
            "timezone",
            "location",
            "battery",
            "display",
            "connectivity",
        }
        if unsupported_system:
            raise WorldControlError(
                "RESET scene contains unsupported system fields: "
                + ", ".join(sorted(unsupported_system))
            )
        requested_at, epoch_ms = parse_at(scene.start_at)

        # Reject structural/catalog mistakes before the destructive baseline
        # reset.  App domain schemas still perform their authoritative checks
        # when each sparse override is submitted.
        for app_id, state in scene.apps.items():
            if not isinstance(state, Mapping):
                raise WorldControlError(f"RESET state for {app_id} must be an object")
            capability = self.app_catalog.app(app_id)
            unknown = set(state) - set(capability.accepted_reset_keys)
            if unknown:
                raise WorldControlError(
                    f"RESET state for {app_id} contains unsupported keys: "
                    + ", ".join(sorted(str(item) for item in unknown))
                )
        declared_timezone = scene.system.get("timezone")
        if declared_timezone is not None and (
            not isinstance(declared_timezone, str) or not declared_timezone.strip()
        ):
            raise WorldControlError("RESET system.timezone must be a non-empty string")
        if "location" in scene.system:
            location = scene.system["location"]
            if not isinstance(location, Mapping):
                raise WorldControlError("RESET system.location must be an object")
            if "parameters" in location:
                unsupported = set(location) - {"template", "parameters"}
                if unsupported:
                    raise WorldControlError(
                        "RESET system.location contains unsupported fields: "
                        + ", ".join(sorted(str(item) for item in unsupported))
                    )
                if location.get("template", "system.location_changed") != (
                    "system.location_changed"
                ):
                    raise WorldControlError(
                        "RESET system.location must use system.location_changed parameters"
                    )
                location_parameters = location.get("parameters")
            else:
                location_parameters = location
            if not isinstance(location_parameters, Mapping):
                raise WorldControlError(
                    "RESET system.location must use system.location_changed parameters"
                )
            self._location_parameters(location_parameters)
        if "battery" in scene.system or "display" in scene.system or "connectivity" in scene.system:
            if self.system_backend is None:
                raise WorldControlError(
                    "RESET battery/display/connectivity requires the system Android backend"
                )
        if "battery" in scene.system:
            battery = scene.system["battery"]
            if not isinstance(battery, Mapping):
                raise WorldControlError("RESET battery.set payload must be an object")
            try:
                assert self.system_backend is not None
                self.system_backend.validate("battery.set", battery)
            except SystemBackendError as exc:
                raise WorldControlError(str(exc)) from exc
        if "display" in scene.system:
            display = scene.system["display"]
            if not isinstance(display, Mapping):
                raise WorldControlError("RESET display.set payload must be an object")
            try:
                assert self.system_backend is not None
                self.system_backend.validate("display.set", display)
            except SystemBackendError as exc:
                raise WorldControlError(str(exc)) from exc
        if "connectivity" in scene.system:
            connectivity = scene.system["connectivity"]
            if not isinstance(connectivity, Mapping):
                raise WorldControlError("RESET system.connectivity must be an object")
            unknown = set(connectivity) - {"airplane_mode", "wifi_enabled"}
            if unknown:
                raise WorldControlError(
                    "RESET system.connectivity contains unsupported fields: "
                    + ", ".join(sorted(str(item) for item in unknown))
                )
            try:
                assert self.system_backend is not None
                if "airplane_mode" in connectivity:
                    self.system_backend.validate(
                        "connectivity.airplane_mode.set",
                        {"enabled": connectivity["airplane_mode"]},
                    )
                if "wifi_enabled" in connectivity:
                    self.system_backend.validate(
                        "connectivity.wifi.set",
                        {"enabled": connectivity["wifi_enabled"]},
                    )
            except SystemBackendError as exc:
                raise WorldControlError(str(exc)) from exc

        # A complete deterministic product reset remains the root of every
        # scene.  Sparse App states below are explicit overrides, not a second
        # shared database or a replacement baseline.
        baseline_receipt = self.reset(seed=scene.seed, at=requested_at)
        backend = self._require_app_backend("RESET")
        try:
            backend.begin_scene(scene.scene_id, epoch_ms)
        except AppBackendError as exc:
            receipt = self._environment_invalid_receipt(
                operation="reset",
                at=requested_at,
                stage="begin_app_scene",
                error=exc,
            )
            receipt["scene_id"] = scene.scene_id
            raise EnvironmentInvalid(str(exc), receipt) from exc

        app_receipts: dict[str, Any] = {}
        for app_id in APP_RESET_ORDER:
            if app_id not in scene.apps:
                continue
            try:
                app_receipts[app_id] = dict(
                    backend.reset_app(
                        app_id,
                        scene.apps[app_id],
                        scene_id=scene.scene_id,
                        at_epoch_ms=epoch_ms,
                    )
                )
            except AppBackendError as exc:
                receipt = self._environment_invalid_receipt(
                    operation="reset",
                    at=requested_at,
                    stage=f"reset_app:{app_id}",
                    error=exc,
                )
                receipt.update(
                    {
                        "scene_id": scene.scene_id,
                        "baseline": baseline_receipt,
                        "apps_completed": app_receipts,
                    }
                )
                raise EnvironmentInvalid(str(exc), receipt) from exc

        system_receipts: dict[str, Any] = {}
        if declared_timezone is not None:
            baseline_timezone = (
                baseline_receipt.get("postconditions", {})
                .get("evidence", {})
                .get("timezone")
            )
            if baseline_timezone is not None and baseline_timezone != declared_timezone:
                raise WorldControlError(
                    "the frozen baseline timezone cannot be changed by RESET v1: "
                    f"requested={declared_timezone}, baseline={baseline_timezone}"
                )
            system_receipts["timezone"] = {
                "requested": declared_timezone,
                "baseline": baseline_timezone,
                "passed": baseline_timezone in {None, declared_timezone},
            }

        if "location" in scene.system:
            location = scene.system["location"]
            if not isinstance(location, Mapping):
                raise WorldControlError("RESET system.location must be an object")
            # Accept the direct v1 shape and the older Case wrapper while old
            # cases are migrated.  Both resolve to the same normal system
            # template and neither form reaches an Agent prompt.
            if "parameters" in location:
                unsupported = set(location) - {"template", "parameters"}
                if unsupported:
                    raise WorldControlError(
                        "RESET system.location contains unsupported fields: "
                        + ", ".join(sorted(str(item) for item in unsupported))
                    )
                template = location.get("template", "system.location_changed")
                parameters = location.get("parameters")
            else:
                template = "system.location_changed"
                parameters = location
            if template != "system.location_changed" or not isinstance(parameters, Mapping):
                raise WorldControlError(
                    "RESET system.location must use system.location_changed parameters"
                )
            system_receipts["location"] = self.inject(
                template_id="system.location_changed",
                parameters=parameters,
                at=requested_at,
            )

        if "battery" in scene.system:
            system_receipts["battery"] = self._reset_system_backend_state(
                "battery.set", scene.system["battery"], epoch_ms
            )
        if "display" in scene.system:
            system_receipts["display"] = self._reset_system_backend_state(
                "display.set", scene.system["display"], epoch_ms
            )
        if "connectivity" in scene.system:
            connectivity = scene.system["connectivity"]
            if not isinstance(connectivity, Mapping):
                raise WorldControlError("RESET system.connectivity must be an object")
            unknown = set(connectivity) - {"airplane_mode", "wifi_enabled"}
            if unknown:
                raise WorldControlError(
                    "RESET system.connectivity contains unsupported fields: "
                    + ", ".join(sorted(str(item) for item in unknown))
                )
            connectivity_receipts: dict[str, Any] = {}
            if "airplane_mode" in connectivity:
                connectivity_receipts["airplane_mode"] = self._reset_system_backend_state(
                    "connectivity.airplane_mode.set",
                    {"enabled": connectivity["airplane_mode"]},
                    epoch_ms,
                )
            if "wifi_enabled" in connectivity:
                connectivity_receipts["wifi_enabled"] = self._reset_system_backend_state(
                    "connectivity.wifi.set",
                    {"enabled": connectivity["wifi_enabled"]},
                    epoch_ms,
                )
            system_receipts["connectivity"] = connectivity_receipts

        return {
            "protocol": RECEIPT_PROTOCOL,
            "operation": "reset",
            "status": "applied",
            "scene_id": scene.scene_id,
            "seed": scene.seed,
            "at": requested_at,
            "at_epoch_ms": epoch_ms,
            "baseline": baseline_receipt,
            "apps": app_receipts,
            "system": system_receipts,
            "postconditions": {
                "passed": True,
                "checks": [
                    {"name": "baseline_reset", "passed": True},
                    {"name": "sparse_app_overrides", "passed": True},
                    {"name": "declared_system_state", "passed": True},
                ],
            },
        }

    def _reset_system_backend_state(
        self,
        operation: str,
        payload: Any,
        at_epoch_ms: int,
    ) -> Mapping[str, Any]:
        if self.system_backend is None:
            raise WorldControlError(
                f"RESET system state {operation} requires the system Android backend"
            )
        if not isinstance(payload, Mapping):
            raise WorldControlError(f"RESET {operation} payload must be an object")
        try:
            self.system_backend.validate(operation, payload)
            return dict(self.system_backend.apply(operation, payload, at_epoch_ms))
        except SystemPostconditionError as exc:
            receipt = dict(exc.receipt)
            receipt.update({"operation": "reset", "stage": f"reset_system:{operation}"})
            raise PostconditionFailed(str(exc), receipt) from exc
        except SystemBackendError as exc:
            receipt = self._environment_invalid_receipt(
                operation="reset",
                at=None,
                stage=f"reset_system:{operation}",
                error=exc,
            )
            raise EnvironmentInvalid(str(exc), receipt) from exc

    def apply_app(self, command: ApplyCommand) -> Mapping[str, Any]:
        if command.app == "system":
            return self.apply_system(command)
        try:
            capability = self.app_catalog.app(command.app)
            operation = capability.operation(command.operation, executable=True)
            operation.validate_payload(command.payload)
        except ValueError as exc:
            raise WorldControlError(str(exc)) from exc
        requested_at, epoch_ms = parse_at(command.at)
        compiled = compile_app_operation(
            operation,
            command.payload,
            event_id=command.event_id,
            at_epoch_ms=epoch_ms,
        )
        try:
            # Ordering is the core dynamic-world invariant: Android observes
            # the event time before the App receives the business change.
            time_evidence = dict(self.transport.set_time(epoch_ms))
        except WorldTransportError as exc:
            receipt = self._environment_invalid_receipt(
                operation="apply",
                at=requested_at,
                stage="set_android_time",
                error=exc,
                template_id=f"{command.app}.{command.operation}",
            )
            receipt["event_id"] = command.event_id
            raise EnvironmentInvalid(str(exc), receipt) from exc

        backend = self._require_app_backend("APPLY")
        try:
            app_evidence = dict(backend.apply(command, compiled))
        except AppPostconditionError as exc:
            receipt = {
                "protocol": RECEIPT_PROTOCOL,
                "operation": "apply",
                "status": "postcondition_failed",
                "stage": "app_canonical_readback",
                "at": requested_at,
                "at_epoch_ms": epoch_ms,
                "event_id": command.event_id,
                "app": command.app,
                "app_operation": command.operation,
                "time": time_evidence,
                "error": str(exc),
            }
            raise PostconditionFailed(str(exc), receipt) from exc
        except AppBackendError as exc:
            receipt = self._environment_invalid_receipt(
                operation="apply",
                at=requested_at,
                stage="apply_app_domain_event",
                error=exc,
                template_id=f"{command.app}.{command.operation}",
            )
            receipt.update(
                {
                    "at_epoch_ms": epoch_ms,
                    "event_id": command.event_id,
                    "app": command.app,
                    "app_operation": command.operation,
                    "time": time_evidence,
                }
            )
            raise EnvironmentInvalid(str(exc), receipt) from exc
        return {
            "protocol": RECEIPT_PROTOCOL,
            "operation": "apply",
            "status": "applied",
            "at": requested_at,
            "at_epoch_ms": epoch_ms,
            "event_id": command.event_id,
            "app": command.app,
            "app_operation": command.operation,
            "transport": {"time": time_evidence, "app": app_evidence.get("transport", {})},
            "readback": app_evidence.get("readback", {}),
            "postconditions": {
                "passed": True,
                "checks": [
                    {"name": "android_time_written_first", "passed": True},
                    {
                        "name": "app_canonical_readback",
                        "passed": bool(
                            app_evidence.get("postcondition", {}).get("passed", True)
                        ),
                    },
                ],
                "evidence": app_evidence,
            },
        }

    def apply_system(self, command: ApplyCommand) -> Mapping[str, Any]:
        if command.operation not in SYSTEM_APPLY_OPERATIONS:
            raise WorldControlError(f"unsupported system operation: {command.operation}")
        if command.operation == "time.advance":
            if command.payload:
                raise WorldControlError("time.advance payload must be empty")
            resolved_location: tuple[str, float, float, float] | None = None
        elif command.operation == "location.set":
            resolved_location = self._location_parameters(command.payload)
        else:
            resolved_location = None
            if self.system_backend is None:
                raise WorldControlError(
                    f"{command.operation} requires the system Android backend"
                )
            try:
                # Fail closed before changing the clock.
                self.system_backend.validate(command.operation, command.payload)
            except SystemBackendError as exc:
                raise WorldControlError(str(exc)) from exc

        requested_at, epoch_ms = parse_at(command.at)
        try:
            time_evidence = dict(self.transport.set_time(epoch_ms))
        except WorldTransportError as exc:
            receipt = self._environment_invalid_receipt(
                operation="apply",
                at=requested_at,
                stage="set_android_time",
                error=exc,
                template_id=f"system.{command.operation}",
            )
            receipt["event_id"] = command.event_id
            raise EnvironmentInvalid(str(exc), receipt) from exc

        if command.operation == "time.advance":
            try:
                after = dict(self.transport.read_system())
            except WorldTransportError as exc:
                receipt = self._environment_invalid_receipt(
                    operation="apply",
                    at=requested_at,
                    stage="readback_system_time",
                    error=exc,
                    template_id="system.time.advance",
                )
                raise EnvironmentInvalid(str(exc), receipt) from exc
            app_evidence: Mapping[str, Any] = {
                "status": "applied",
                "operation": command.operation,
                "after": after,
                "postconditions": {"passed": True},
            }
        elif command.operation == "location.set":
            assert resolved_location is not None
            place_ref, north, east, accuracy = resolved_location
            try:
                place, latitude, longitude = self.catalog.resolve_coordinates(
                    place_ref, north_m=north, east_m=east
                )
                mutation = dict(
                    self.transport.set_location(
                        latitude=latitude,
                        longitude=longitude,
                        accuracy_m=accuracy,
                        at_epoch_ms=int(time_evidence.get("observed_epoch_ms", epoch_ms)),
                    )
                )
            except CatalogError as exc:
                raise WorldControlError(str(exc)) from exc
            except WorldTransportError as exc:
                receipt = self._environment_invalid_receipt(
                    operation="apply",
                    at=requested_at,
                    stage="set_android_location",
                    error=exc,
                    template_id="system.location.set",
                )
                receipt.update({"event_id": command.event_id, "time": time_evidence})
                raise EnvironmentInvalid(str(exc), receipt) from exc
            deadline = self._monotonic() + self.readback_timeout_s
            after: Mapping[str, Any] = {}
            checks: list[dict[str, Any]] = []
            while True:
                try:
                    after = dict(self.transport.read_system())
                except WorldTransportError as exc:
                    receipt = self._environment_invalid_receipt(
                        operation="apply",
                        at=requested_at,
                        stage="readback_system_location",
                        error=exc,
                        template_id="system.location.set",
                    )
                    raise EnvironmentInvalid(str(exc), receipt) from exc
                checks = self._postcondition_checks(
                    readback=after,
                    expected_latitude=latitude,
                    expected_longitude=longitude,
                    expected_accuracy_m=accuracy,
                    expected_epoch_ms=int(time_evidence.get("observed_epoch_ms", epoch_ms)),
                )
                if all(check["passed"] for check in checks):
                    break
                if self._monotonic() >= deadline:
                    receipt = {
                        "protocol": RECEIPT_PROTOCOL,
                        "operation": "apply",
                        "status": "postcondition_failed",
                        "stage": "system_location_readback",
                        "event_id": command.event_id,
                        "at": requested_at,
                        "time": time_evidence,
                        "mutation": mutation,
                        "readback": after,
                        "postconditions": {"passed": False, "checks": checks},
                    }
                    raise PostconditionFailed(
                        "system location readback did not converge", receipt
                    )
                self._sleep(self.poll_interval_s)
            app_evidence = {
                "status": "applied",
                "operation": command.operation,
                "resolved": {
                    "place_ref": place.place_id,
                    "place_name": place.name,
                    "latitude": latitude,
                    "longitude": longitude,
                    "accuracy_m": accuracy,
                },
                "mutation": mutation,
                "after": after,
                "postconditions": {"passed": True, "checks": checks},
            }
        else:
            assert self.system_backend is not None
            try:
                app_evidence = dict(
                    self.system_backend.apply(command.operation, command.payload, epoch_ms)
                )
            except SystemPostconditionError as exc:
                receipt = dict(exc.receipt)
                receipt.update(
                    {
                        "protocol": RECEIPT_PROTOCOL,
                        "operation": "apply",
                        "status": "postcondition_failed",
                        "stage": "system_canonical_readback",
                        "event_id": command.event_id,
                        "at": requested_at,
                        "time": time_evidence,
                    }
                )
                raise PostconditionFailed(str(exc), receipt) from exc
            except SystemBackendError as exc:
                receipt = self._environment_invalid_receipt(
                    operation="apply",
                    at=requested_at,
                    stage="apply_system_state",
                    error=exc,
                    template_id=f"system.{command.operation}",
                )
                receipt.update({"event_id": command.event_id, "time": time_evidence})
                raise EnvironmentInvalid(str(exc), receipt) from exc

        return {
            "protocol": RECEIPT_PROTOCOL,
            "operation": "apply",
            "status": "applied",
            "at": requested_at,
            "at_epoch_ms": epoch_ms,
            "event_id": command.event_id,
            "app": "system",
            "app_operation": command.operation,
            "transport": {"time": time_evidence, "system": app_evidence},
            "readback": app_evidence.get("after", {}),
            "postconditions": {
                "passed": bool(
                    app_evidence.get("postconditions", {}).get("passed", True)
                ),
                "checks": [
                    {"name": "android_time_written_first", "passed": True},
                    {"name": "system_canonical_readback", "passed": True},
                ],
                "evidence": app_evidence,
            },
        }

    def readback_app(self, command: ReadbackCommand) -> Mapping[str, Any]:
        if command.projection != "canonical":
            raise WorldControlError(
                f"App READBACK projection is unsupported: {command.projection}"
            )
        backend = self._require_app_backend("READBACK")
        try:
            state = dict(backend.readback(command.app))
        except AppBackendError as exc:
            receipt = self._environment_invalid_receipt(
                operation="readback",
                at=None,
                stage=f"readback_app:{command.app}",
                error=exc,
            )
            raise EnvironmentInvalid(str(exc), receipt) from exc
        return {
            "protocol": "osnativeworld.world.readback.v1",
            "target": command.app,
            "projection": "canonical",
            "state": state,
            "evidence": {
                "source": "evaluator_only_app_backend",
                "agent_visible": False,
            },
        }

    @staticmethod
    def _location_parameters(parameters: Mapping[str, Any]) -> tuple[str, float, float, float]:
        if not isinstance(parameters, Mapping):
            raise WorldControlError("inject parameters must be an object")
        supported = {"place_ref", "offset_m", "offset", "accuracy_m", "accuracy"}
        unsupported = set(parameters) - supported
        if unsupported:
            raise WorldControlError(
                "unsupported system.location_changed parameters: "
                + ", ".join(sorted(str(item) for item in unsupported))
            )
        place_ref = parameters.get("place_ref")
        if not isinstance(place_ref, str) or not place_ref.strip():
            raise WorldControlError("system.location_changed requires place_ref")
        offset = parameters.get("offset_m", parameters.get("offset", {}))
        if not isinstance(offset, Mapping):
            raise WorldControlError("offset_m must be an object")
        offset_unsupported = set(offset) - {"north", "east"}
        if offset_unsupported:
            raise WorldControlError(
                "unsupported offset_m fields: "
                + ", ".join(sorted(str(item) for item in offset_unsupported))
            )
        north = _number(offset.get("north", 0.0), "offset_m.north")
        east = _number(offset.get("east", 0.0), "offset_m.east")
        accuracy = _number(parameters.get("accuracy_m", parameters.get("accuracy", 25.0)), "accuracy_m")
        if accuracy <= 0 or accuracy > 10_000:
            raise WorldControlError("accuracy_m must be greater than 0 and at most 10000")
        return place_ref.strip(), north, east, accuracy

    def inject(self, *, template_id: str, parameters: Mapping[str, Any], at: str) -> Mapping[str, Any]:
        if template_id != "system.location_changed":
            raise WorldControlError(f"unsupported template_id: {template_id}")
        requested_at, epoch_ms = parse_at(at)
        place_ref, north, east, accuracy = self._location_parameters(parameters)
        try:
            place, latitude, longitude = self.catalog.resolve_coordinates(
                place_ref, north_m=north, east_m=east
            )
        except CatalogError as exc:
            raise WorldControlError(str(exc)) from exc

        resolved = {
            "place_ref": place.place_id,
            "place_name": place.name,
            "base_coordinates": {
                "latitude": place.latitude,
                "longitude": place.longitude,
            },
            "offset_m": {"north": north, "east": east},
            "latitude": latitude,
            "longitude": longitude,
            "accuracy_m": accuracy,
        }
        try:
            # Ordering is part of the public contract: every event time is made
            # real on Android before its world mutation is delivered.
            time_evidence = dict(self.transport.set_time(epoch_ms))
        except WorldTransportError as exc:
            receipt = self._environment_invalid_receipt(
                operation="inject",
                at=requested_at,
                stage="set_android_time",
                error=exc,
                template_id=template_id,
            )
            receipt["resolved"] = resolved
            raise EnvironmentInvalid(str(exc), receipt) from exc
        try:
            mutation_evidence = dict(
                self.transport.set_location(
                    latitude=latitude,
                    longitude=longitude,
                    accuracy_m=accuracy,
                    at_epoch_ms=int(time_evidence.get("observed_epoch_ms", epoch_ms)),
                )
            )
        except WorldTransportError as exc:
            receipt = self._environment_invalid_receipt(
                operation="inject",
                at=requested_at,
                stage="set_android_location",
                error=exc,
                template_id=template_id,
            )
            receipt.update({"resolved": resolved, "time": time_evidence})
            raise EnvironmentInvalid(str(exc), receipt) from exc

        deadline = self._monotonic() + self.readback_timeout_s
        last_readback: Mapping[str, Any] = {}
        last_checks: list[dict[str, Any]] = []
        while True:
            try:
                last_readback = dict(self.transport.read_system())
            except WorldTransportError as exc:
                receipt = self._environment_invalid_receipt(
                    operation="inject",
                    at=requested_at,
                    stage="readback_system",
                    error=exc,
                    template_id=template_id,
                )
                receipt.update(
                    {"resolved": resolved, "time": time_evidence, "mutation": mutation_evidence}
                )
                raise EnvironmentInvalid(str(exc), receipt) from exc
            last_checks = self._postcondition_checks(
                readback=last_readback,
                expected_latitude=latitude,
                expected_longitude=longitude,
                expected_accuracy_m=accuracy,
                expected_epoch_ms=int(time_evidence.get("observed_epoch_ms", epoch_ms)),
            )
            if all(check["passed"] for check in last_checks):
                return {
                    "protocol": RECEIPT_PROTOCOL,
                    "operation": "inject",
                    "template_id": template_id,
                    "status": "applied",
                    "at": requested_at,
                    "at_epoch_ms": epoch_ms,
                    "resolved": resolved,
                    "transport": {
                        "time": time_evidence,
                        "mutation": mutation_evidence,
                    },
                    "readback": last_readback,
                    "postconditions": {
                        "passed": True,
                        "checks": last_checks,
                        "evidence": {
                            "source": last_readback.get("evidence", {}).get("source"),
                            "time_readback": last_readback.get("time"),
                            "location_readback": last_readback.get("location"),
                        },
                    },
                }
            if self._monotonic() >= deadline:
                receipt = {
                    "protocol": RECEIPT_PROTOCOL,
                    "operation": "inject",
                    "template_id": template_id,
                    "status": "postcondition_failed",
                    "at": requested_at,
                    "at_epoch_ms": epoch_ms,
                    "resolved": resolved,
                    "transport": {
                        "time": time_evidence,
                        "mutation": mutation_evidence,
                    },
                    "readback": last_readback,
                    "postconditions": {
                        "passed": False,
                        "checks": last_checks,
                        "evidence": last_readback.get("evidence", {}),
                    },
                }
                raise PostconditionFailed("system location readback did not converge", receipt)
            self._sleep(self.poll_interval_s)

    def _postcondition_checks(
        self,
        *,
        readback: Mapping[str, Any],
        expected_latitude: float,
        expected_longitude: float,
        expected_accuracy_m: float,
        expected_epoch_ms: int,
    ) -> list[dict[str, Any]]:
        location = readback.get("location")
        time_state = readback.get("time")
        observed_epoch_ms = time_state.get("epoch_ms") if isinstance(time_state, Mapping) else None
        time_skew_ms = (
            int(observed_epoch_ms) - expected_epoch_ms
            if isinstance(observed_epoch_ms, int) and not isinstance(observed_epoch_ms, bool)
            else None
        )
        maximum_time_skew_ms = int(self.readback_timeout_s * 1000) + 5_000
        time_passed = (
            time_skew_ms is not None
            and time_skew_ms >= -5_000
            and time_skew_ms <= maximum_time_skew_ms
        )
        coordinates_passed = False
        accuracy_passed = False
        separation: float | None = None
        actual_accuracy: float | None = None
        if isinstance(location, Mapping):
            actual_latitude = location.get("latitude")
            actual_longitude = location.get("longitude")
            raw_accuracy = location.get("accuracy_m")
            if (
                isinstance(actual_latitude, (int, float))
                and not isinstance(actual_latitude, bool)
                and isinstance(actual_longitude, (int, float))
                and not isinstance(actual_longitude, bool)
            ):
                separation = distance_m(
                    expected_latitude,
                    expected_longitude,
                    float(actual_latitude),
                    float(actual_longitude),
                )
                coordinates_passed = separation <= expected_accuracy_m
            if isinstance(raw_accuracy, (int, float)) and not isinstance(raw_accuracy, bool):
                actual_accuracy = float(raw_accuracy)
                accuracy_passed = actual_accuracy <= expected_accuracy_m
        return [
            {
                "name": "android_time_readback",
                "passed": time_passed,
                "expected_epoch_ms": expected_epoch_ms,
                "actual_epoch_ms": observed_epoch_ms,
                "skew_ms": time_skew_ms,
                "maximum_skew_ms": maximum_time_skew_ms,
            },
            {
                "name": "location_enabled",
                "passed": readback.get("location_enabled") is True,
                "actual": readback.get("location_enabled"),
            },
            {
                "name": "coordinates_within_accuracy",
                "passed": coordinates_passed,
                "distance_m": separation,
                "maximum_distance_m": expected_accuracy_m,
            },
            {
                "name": "framework_accuracy_within_request",
                "passed": accuracy_passed,
                "actual_accuracy_m": actual_accuracy,
                "maximum_accuracy_m": expected_accuracy_m,
            },
        ]

    def readback(self, target: str) -> Mapping[str, Any]:
        if target != "system":
            raise WorldControlError(f"unsupported readback target: {target}")
        try:
            system = dict(self.transport.read_system())
        except WorldTransportError as exc:
            receipt = self._environment_invalid_receipt(
                operation="readback", at=None, stage="readback_system", error=exc
            )
            raise EnvironmentInvalid(str(exc), receipt) from exc
        extended: Mapping[str, Any] = {}
        if self.system_backend is not None:
            try:
                extended = dict(self.system_backend.readback())
            except SystemBackendError as exc:
                receipt = self._environment_invalid_receipt(
                    operation="readback",
                    at=None,
                    stage="readback_extended_system",
                    error=exc,
                )
                raise EnvironmentInvalid(str(exc), receipt) from exc
        merged = dict(system)
        merged.update(extended)
        return {
            "protocol": "osnativeworld.world.readback.v1",
            "target": "system",
            "system": merged,
            "evidence": system.get("evidence", {}),
        }


__all__ = [
    "EnvironmentInvalid",
    "PostconditionFailed",
    "WorldControlError",
    "WorldController",
    "distance_m",
    "parse_at",
]
