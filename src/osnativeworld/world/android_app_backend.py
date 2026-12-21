"""Evaluator-only Android backend for the semantic App control catalog.

This is intentionally a thin compatibility layer over the existing benchmark
adapters.  It owns no daemon, journal, Agent tool, or benchmark policy: callers
reset one App, apply one already-compiled semantic event, and read back only
that App's canonical catalog projection.
"""

from __future__ import annotations

import base64
import copy
import json
import subprocess
import time
from collections.abc import Callable, Mapping, Sequence
from datetime import datetime
from typing import Any, Protocol

from osnativeworld.benchmark.dynamic_world import MutationContext, MutationRequest

from .app_catalog import AppCatalogError, AppControlCatalog
from .app_compiler import CompiledAppOperation, compile_app_operation
from .protocol import ApplyCommand


class AppBackendError(RuntimeError):
    """An App control request or Android adapter operation failed."""


class AppPostconditionError(AppBackendError):
    """Android accepted a control request but canonical readback did not settle."""


class AppBackend(Protocol):
    """Small evaluator-owned RESET/APPLY/READBACK interface."""

    def begin_scene(self, scene_id: str, at_epoch_ms: int) -> None: ...

    def reset_app(
        self,
        app_id: str,
        state: Mapping[str, Any],
        *,
        scene_id: str,
        at_epoch_ms: int,
    ) -> Mapping[str, Any]: ...

    def apply(
        self,
        command: ApplyCommand,
        compiled: CompiledAppOperation,
    ) -> Mapping[str, Any]: ...

    def readback(self, app_id: str) -> Mapping[str, Any]: ...


class _AndroidAdapter(Protocol):
    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]: ...

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]: ...

    def snapshot(self) -> Mapping[str, Any]: ...


AdapterFactory = Callable[..., _AndroidAdapter]
_PRODUCT_BASELINE_TASK_ID = "dynamicworld_product_baseline_v1"
_PRODUCT_BASELINE_EPISODE_ID = "dynamicworld_everyday_phone_v1"


def _epoch_ms(value: str) -> int:
    normalized = value[:-1] + "+00:00" if value.endswith(("Z", "z")) else value
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError as exc:  # ApplyCommand normally rejects this first.
        raise AppBackendError(f"invalid APPLY.at: {value!r}") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise AppBackendError("APPLY.at must include a UTC offset")
    result = int(round(parsed.timestamp() * 1000))
    if result <= 0:
        raise AppBackendError("APPLY.at must resolve to a positive epoch millisecond")
    return result


def _default_adapter_factory(
    app_id: str,
    *,
    serial: str,
    adb_path: str | None,
    scene_id: str,
    at_epoch_ms: int,
) -> _AndroidAdapter:
    """Lazily import and construct the already-tested benchmark adapter."""

    # Imports deliberately stay inside the factory: listing/catalog/unit-test
    # paths do not need to import every Android adapter and its dependencies.
    from osnativeworld.benchmark.android_app_world_base import FixedAndroidWorldConfig

    common = dict(
        serial=serial,
        adb_path=adb_path,
        # The provisioner writes this frozen transport identity into each App.
        # Case scene_id remains in MutationContext and must not be confused
        # with the on-device baseline readback fence.
        task_id=_PRODUCT_BASELINE_TASK_ID,
        episode_id=_PRODUCT_BASELINE_EPISODE_ID,
        scenario_time_ms=at_epoch_ms,
        readback_timeout_s=25.0,
        snapshot_cache_ttl_s=0.0,
    )
    fixed = FixedAndroidWorldConfig(**common, consolidated_snapshot=True)

    if app_id == "fooddelivery":
        from osnativeworld.benchmark.android_food_world import (
            FoodAndroidWorldAdapter,
            FoodAndroidWorldConfig,
        )

        return FoodAndroidWorldAdapter(FoodAndroidWorldConfig(**common))
    if app_id == "healthmanager":
        from osnativeworld.benchmark.android_health_world import HealthAndroidWorldAdapter

        return HealthAndroidWorldAdapter(
            fixed,
            process_runner=subprocess.run,
            reset_messages_support=False,
        )
    if app_id == "hotelbooking":
        from osnativeworld.benchmark.android_hotel_world import (
            HotelAndroidWorldAdapter,
            HotelAndroidWorldConfig,
        )

        return HotelAndroidWorldAdapter(
            HotelAndroidWorldConfig(**common, consolidated_snapshot=True)
        )
    if app_id == "shopping":
        from osnativeworld.benchmark.android_shopping_world import ShoppingAndroidWorldAdapter

        return ShoppingAndroidWorldAdapter(fixed, reset_payment_support=False)
    if app_id == "smarthome":
        from osnativeworld.benchmark.android_smarthome_world import SmartHomeAndroidWorldAdapter

        return SmartHomeAndroidWorldAdapter(fixed)
    if app_id == "ticketbooking":
        from osnativeworld.benchmark.android_ticket_world import (
            TicketAndroidWorldAdapter,
            TicketAndroidWorldConfig,
        )

        ticket = dict(common)
        ticket["scenario_start_time_ms"] = ticket.pop("scenario_time_ms")
        return TicketAndroidWorldAdapter(
            TicketAndroidWorldConfig(**ticket, consolidated_snapshot=True)
        )
    if app_id == "calendar":
        from osnativeworld.benchmark.android_composite_world import (
            CalendarReadbackAndroidWorldAdapter,
        )

        return CalendarReadbackAndroidWorldAdapter(
            fixed,
            scenario_start_time_ms=at_epoch_ms,
        )
    if app_id == "sms":
        from osnativeworld.benchmark.android_messages_world import MessagesAndroidWorldAdapter

        return MessagesAndroidWorldAdapter(fixed, scenario_start_time_ms=at_epoch_ms)
    if app_id == "payment":
        from osnativeworld.benchmark.android_payment_world import PaymentAndroidWorldAdapter

        return PaymentAndroidWorldAdapter(fixed)
    if app_id in {"mqq", "mdidi", "mweibo", "mgaode"}:
        from osnativeworld.benchmark.phoneworld_world import (
            PHONEWORLD_APP_SPECS,
            PhoneworldWorldAdapter,
        )

        return PhoneworldWorldAdapter(PHONEWORLD_APP_SPECS[app_id], fixed)
    raise AppBackendError(f"no Android adapter factory for App {app_id!r}")


def _rows(state: Mapping[str, Any], *collections: str) -> list[Mapping[str, Any]]:
    result: list[Mapping[str, Any]] = []
    for name in collections:
        value = state.get(name, [])
        if isinstance(value, Mapping):
            result.extend(item for item in value.values() if isinstance(item, Mapping))
        elif isinstance(value, Sequence) and not isinstance(value, (str, bytes)):
            result.extend(item for item in value if isinstance(item, Mapping))
    return result


def _contains(rows: Sequence[Mapping[str, Any]], expected: Mapping[str, Any]) -> bool:
    return any(all(row.get(key) == value for key, value in expected.items()) for row in rows)


def _canonical_mdidi_status(value: Any) -> Any:
    """Match the controller aliases to MDidi's canonical Chinese lifecycle value."""

    if not isinstance(value, str):
        return value
    normalized = value.strip().lower()
    return {
        "已叫车": "已叫车",
        "called": "已叫车",
        "waiting": "已叫车",
        "已接单": "已接单",
        "accepted": "已接单",
        "assigned": "已接单",
        "司机已到达": "司机已到达",
        "arrived": "司机已到达",
        "行程中": "行程中",
        "进行中": "行程中",
        "in_trip": "行程中",
        "in-trip": "行程中",
        "已完成": "已完成",
        "completed": "已完成",
        "已取消": "已取消",
        "cancelled": "已取消",
        "canceled": "已取消",
    }.get(normalized, value)


class AndroidAppBackend:
    """One-process, lazy Android adapter router for the frozen App catalog."""

    CALENDAR_ACTION = "com.dynamicworld.calendar.WORLD_EVENT"
    CALENDAR_COMPONENT = (
        "com.dynamicworld.calendar/"
        "com.dynamicworld.calendar.receiver.CalendarWorldEventReceiver"
    )

    def __init__(
        self,
        *,
        serial: str = "emulator-5554",
        adb_path: str | None = None,
        catalog: AppControlCatalog | None = None,
        adapter_factory: AdapterFactory | None = None,
        postcondition_timeout_s: float = 10.0,
        poll_interval_s: float = 0.2,
        monotonic: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self.serial = serial
        self.adb_path = adb_path
        self.catalog = catalog or AppControlCatalog.load()
        self._factory = adapter_factory or _default_adapter_factory
        self.postcondition_timeout_s = max(0.0, float(postcondition_timeout_s))
        self.poll_interval_s = max(0.0, float(poll_interval_s))
        self._monotonic = monotonic
        self._sleep = sleep
        self._adapters: dict[str, _AndroidAdapter] = {}
        self._scene_context: tuple[str, int] | None = None

    def begin_scene(self, scene_id: str, at_epoch_ms: int) -> None:
        """Attach to a baseline-reset scene without mutating any App.

        A scene can have no App overrides at all.  In that common case APPLY
        still needs deterministic scenario/episode metadata, and the relevant
        adapter is constructed lazily on first use against the already-reset
        product baseline.
        """

        if not isinstance(scene_id, str) or not scene_id.strip():
            raise AppBackendError("scene_id must be non-empty")
        if isinstance(at_epoch_ms, bool) or not isinstance(at_epoch_ms, int) or at_epoch_ms <= 0:
            raise AppBackendError("at_epoch_ms must be a positive integer")
        self._scene_context = (scene_id, at_epoch_ms)
        # Adapter configs contain the scene identity and start clock.  Reusing
        # one across scenes would create misleading transition receipts.
        self._adapters.clear()

    def _new_adapter(self, app_id: str, scene_id: str, at_epoch_ms: int) -> _AndroidAdapter:
        try:
            return self._factory(
                app_id,
                serial=self.serial,
                adb_path=self.adb_path,
                scene_id=scene_id,
                at_epoch_ms=at_epoch_ms,
            )
        except AppBackendError:
            raise
        except Exception as exc:
            raise AppBackendError(f"failed to construct Android adapter for {app_id}: {exc}") from exc

    def reset_app(
        self,
        app_id: str,
        state: Mapping[str, Any],
        *,
        scene_id: str,
        at_epoch_ms: int,
    ) -> Mapping[str, Any]:
        try:
            capability = self.catalog.app(app_id)
        except AppCatalogError as exc:
            raise AppBackendError(str(exc)) from exc
        if not isinstance(state, Mapping):
            raise AppBackendError(f"RESET state for {app_id} must be an object")
        unknown = set(state) - set(capability.accepted_reset_keys)
        if unknown:
            raise AppBackendError(
                f"RESET state for {app_id} contains unsupported keys: {sorted(unknown)}"
            )
        if not isinstance(scene_id, str) or not scene_id.strip():
            raise AppBackendError("RESET scene_id must be non-empty")
        if isinstance(at_epoch_ms, bool) or not isinstance(at_epoch_ms, int) or at_epoch_ms <= 0:
            raise AppBackendError("RESET at_epoch_ms must be a positive integer")
        if self._scene_context is None:
            self._scene_context = (scene_id, at_epoch_ms)
        elif self._scene_context != (scene_id, at_epoch_ms):
            raise AppBackendError(
                "RESET App context differs from the active scene; call begin_scene first"
            )

        prepared = copy.deepcopy(dict(state))
        if capability.readback_transport == "run_as_sqlite":
            prepared = self._prepare_phoneworld_reset(
                app_id, prepared, scene_id=scene_id, at_epoch_ms=at_epoch_ms
            )

        adapter = self._new_adapter(app_id, scene_id, at_epoch_ms)
        if (
            capability.reset_mode == "arbitrary_state"
            and set(prepared) != set(capability.accepted_reset_keys)
        ):
            # RESET follows a complete product-baseline reset.  A case overlay
            # may therefore name only the entities it changes; preserve the
            # other seedable entities from canonical readback, never derived
            # counters or evaluator-private state.
            try:
                baseline = adapter.snapshot()
                baseline_apps = baseline.get("apps")
                baseline_state = (
                    baseline_apps.get(capability.state_key)
                    if isinstance(baseline_apps, Mapping)
                    else None
                )
            except Exception as exc:
                raise AppBackendError(
                    f"could not read baseline before sparse RESET for {app_id}: {exc}"
                ) from exc
            if not isinstance(baseline_state, Mapping):
                raise AppPostconditionError(
                    f"baseline snapshot is missing apps.{capability.state_key}"
                )
            merged = {
                key: copy.deepcopy(baseline_state[key])
                for key in capability.accepted_reset_keys
                if key in baseline_state
            }
            merged.update(prepared)
            prepared = merged
        initial_state = {"apps": {capability.state_key: prepared}}
        try:
            transport = dict(adapter.reset(initial_state))
        except Exception as exc:
            raise AppBackendError(f"RESET failed for {app_id}: {exc}") from exc
        self._adapters[app_id] = adapter
        return {
            "app": app_id,
            "scene_id": scene_id,
            "at_epoch_ms": at_epoch_ms,
            "transport": transport,
            "readback": self.readback(app_id),
        }

    @staticmethod
    def _prepare_phoneworld_reset(
        app_id: str,
        state: dict[str, Any],
        *,
        scene_id: str,
        at_epoch_ms: int,
    ) -> dict[str, Any]:
        for key, raw in list(state.items()):
            if app_id == "mgaode" and key == "catalog_variant":
                if raw not in ("volunteer_ambiguous_parks_v1", "management_locations_v3"):
                    raise AppBackendError("Unsupported map catalog_variant")
                continue
            if app_id == "mgaode" and key == "initial_favorites":
                if not isinstance(raw, list) or len(raw) > 20 or any(type(x) is not int or x <= 0 for x in raw) or len(raw) != len(set(raw)):
                    raise AppBackendError("initial_favorites requires unique positive POI ids")
                continue
            many = isinstance(raw, list)
            items = raw if many else [raw]
            prepared: list[dict[str, Any]] = []
            for index, item in enumerate(items):
                if not isinstance(item, Mapping):
                    raise AppBackendError(
                        f"RESET overlay {app_id}.{key}[{index}] must be an object"
                    )
                value = copy.deepcopy(dict(item))
                value.setdefault("event_id", f"reset:{scene_id}:{app_id}:{key}:{index}")
                value.setdefault("logical_ts", at_epoch_ms)
                prepared.append(value)
            state[key] = prepared if many else prepared[0]
        return state

    def apply(
        self,
        command: ApplyCommand,
        compiled: CompiledAppOperation,
    ) -> Mapping[str, Any]:
        if not isinstance(command, ApplyCommand):
            raise AppBackendError("apply command must be an ApplyCommand")
        if not isinstance(compiled, CompiledAppOperation):
            raise AppBackendError("compiled operation must be a CompiledAppOperation")
        try:
            capability = self.catalog.app(command.app)
            operation = capability.operation(command.operation, executable=True)
            at_epoch_ms = _epoch_ms(command.at)
            expected = compile_app_operation(
                operation,
                command.payload,
                event_id=command.event_id,
                at_epoch_ms=at_epoch_ms,
            )
        except (AppCatalogError, ValueError) as exc:
            raise AppBackendError(str(exc)) from exc
        if compiled != expected:
            raise AppBackendError("compiled operation does not match the APPLY envelope")
        if self._scene_context is None:
            raise AppBackendError("scene context missing; call begin_scene before APPLY")
        scene_id, scene_start_ms = self._scene_context
        adapter = self._adapters.get(command.app)
        if adapter is None:
            adapter = self._new_adapter(command.app, scene_id, scene_start_ms)
            self._adapters[command.app] = adapter

        context = MutationContext(
            scenario_id=scene_id,
            episode_id=scene_id,
            transition_id=command.event_id,
            scenario_time_ms=at_epoch_ms,
            signal_id=command.event_id,
        )
        if compiled.binding_kind == "calendar_world_event":
            transport = self._apply_calendar(adapter, compiled)
            postcondition_kind = "calendar_canonical_readback"
        else:
            if (
                compiled.target is None
                or compiled.mutation_operation is None
                or compiled.direct_payload is not None
            ):
                raise AppBackendError("compiled adapter mutation is incomplete")
            mutation = MutationRequest(
                compiled.target,
                compiled.mutation_operation,
                copy.deepcopy(dict(compiled.arguments)),
            )
            try:
                transport = dict(adapter.apply_batch((mutation,), context))
            except Exception as exc:
                raise AppBackendError(
                    f"APPLY failed for {command.app}.{command.operation}: {exc}"
                ) from exc
            if capability.readback_transport == "run_as_sqlite":
                self._wait_for_phoneworld(command.app, compiled)
                postcondition_kind = "phoneworld_semantic_sqlite_readback"
            else:
                postcondition_kind = "adapter_domain_readback"

        return {
            "app": command.app,
            "operation": command.operation,
            "event_id": command.event_id,
            "at_epoch_ms": at_epoch_ms,
            "transport": transport,
            "postcondition": {"passed": True, "kind": postcondition_kind},
            "replay_semantics": (
                "semantic_readback_verified"
                if capability.readback_transport == "run_as_sqlite"
                or compiled.binding_kind == "calendar_world_event"
                else "adapter_owned_legacy_replay_not_independently_reconciled"
            ),
            "readback": self.readback(command.app),
        }

    def _apply_calendar(
        self,
        adapter: _AndroidAdapter,
        compiled: CompiledAppOperation,
    ) -> Mapping[str, Any]:
        payload = compiled.direct_payload
        if payload is None:
            raise AppBackendError("Calendar APPLY is missing its direct payload")
        sender = getattr(adapter, "broadcast_calendar_world_event", None)
        try:
            if callable(sender):
                sender(copy.deepcopy(dict(payload)))
            else:
                invoke = getattr(adapter, "_invoke", None)
                if not callable(invoke):
                    raise AppBackendError(
                        "Calendar adapter has no evaluator WORLD_EVENT transport"
                    )
                encoded = base64.b64encode(
                    json.dumps(
                        payload,
                        ensure_ascii=False,
                        separators=(",", ":"),
                        sort_keys=True,
                    ).encode("utf-8")
                ).decode("ascii")
                invoke(
                    (
                        "shell",
                        "am",
                        "broadcast",
                        "-n",
                        self.CALENDAR_COMPONENT,
                        "-a",
                        self.CALENDAR_ACTION,
                        "--es",
                        "event_b64",
                        encoded,
                    )
                )
        except AppBackendError:
            raise
        except Exception as exc:
            raise AppBackendError(f"Calendar WORLD_EVENT broadcast failed: {exc}") from exc

        expected = {
            ("status_reason" if key == "reason" else key): value
            for key, value in payload.items()
            if key not in {"event_id", "occurred_at", "calendar_event_id"}
            and value is not None
        }
        calendar_event_id = payload.get("calendar_event_id")

        def settled() -> bool:
            state = self.readback("calendar")["apps"]["calendar"]
            return _contains(
                _rows(state, "event_list", "events"),
                {"event_id": calendar_event_id, **expected},
            )

        self._wait_for(settled, "Calendar canonical WORLD_EVENT readback")
        return {
            "transport": "calendar_world_event_broadcast",
            "component": self.CALENDAR_COMPONENT,
        }

    def _wait_for_phoneworld(
        self,
        app_id: str,
        compiled: CompiledAppOperation,
    ) -> None:
        arguments = dict(compiled.arguments)

        def settled() -> bool:
            state = self.readback(app_id)["apps"][app_id]
            if app_id == "mqq":
                wanted = {
                    key: arguments[key]
                    for key in ("conversation_id", "sender_id", "content", "sender_name")
                    if key in arguments
                }
                return _contains(_rows(state, "seed_messages", "user_messages"), wanted)
            if app_id == "mdidi":
                wanted = {"id": arguments.get("order_id")}
                if compiled.target == "apps.mdidi.orders":
                    if "status" in arguments:
                        wanted["status"] = _canonical_mdidi_status(arguments["status"])
                    wanted.update(
                        {
                            key: arguments[key]
                            for key in ("driver_name", "car_number")
                            if key in arguments
                        }
                    )
                else:
                    renames = {
                        "latitude": "driver_lat",
                        "longitude": "driver_lng",
                        "route_progress": "route_progress",
                        "eta_minutes": "eta_minutes",
                    }
                    wanted.update(
                        {target: arguments[source] for source, target in renames.items()}
                    )
                return _contains(_rows(state, "seed_orders", "user_orders"), wanted)
            if app_id == "mweibo":
                if compiled.target == "apps.mweibo.posts":
                    wanted = {
                        "id": arguments.get("post_id"),
                        "user_id": arguments.get("user_id"),
                        "content": arguments.get("content"),
                    }
                    if "topic" in arguments:
                        wanted["topic"] = arguments["topic"]
                    return _contains(_rows(state, "posts", "feed"), wanted)
                wanted = {
                    "entry_id": arguments.get("hot_search_id"),
                    "title": arguments.get("title"),
                    "view_count": arguments.get("view_count"),
                }
                if "tag" in arguments:
                    wanted["tag"] = arguments["tag"]
                return _contains(_rows(state, "hot_searches"), wanted)
            if app_id == "mgaode":
                wanted = {
                    key: arguments[key]
                    for key in (
                        "route_id",
                        "mode",
                        "eta_minutes",
                        "traffic_level",
                        "incident",
                    )
                    if key in arguments
                }
                return _contains(_rows(state, "controlled_routes"), wanted)
            return False

        self._wait_for(settled, f"{app_id} semantic sqlite readback")

    def _wait_for(self, predicate: Callable[[], bool], description: str) -> None:
        deadline = self._monotonic() + self.postcondition_timeout_s
        last_error: Exception | None = None
        while True:
            try:
                if predicate():
                    return
            except AppBackendError as exc:
                last_error = exc
            if self._monotonic() >= deadline:
                detail = f"; last error: {last_error}" if last_error else ""
                raise AppPostconditionError(f"timed out waiting for {description}{detail}")
            if self.poll_interval_s:
                self._sleep(self.poll_interval_s)

    def readback(self, app_id: str) -> Mapping[str, Any]:
        try:
            capability = self.catalog.app(app_id)
        except AppCatalogError as exc:
            raise AppBackendError(str(exc)) from exc
        if self._scene_context is None:
            raise AppBackendError("scene context missing; call begin_scene before READBACK")
        adapter = self._adapters.get(app_id)
        if adapter is None:
            scene_id, scene_start_ms = self._scene_context
            adapter = self._new_adapter(app_id, scene_id, scene_start_ms)
            self._adapters[app_id] = adapter
        try:
            snapshot = adapter.snapshot()
        except Exception as exc:
            raise AppBackendError(f"READBACK failed for {app_id}: {exc}") from exc
        if not isinstance(snapshot, Mapping):
            raise AppPostconditionError(f"{app_id} snapshot must be an object")
        apps = snapshot.get("apps")
        if not isinstance(apps, Mapping) or capability.state_key not in apps:
            raise AppPostconditionError(
                f"{app_id} snapshot is missing apps.{capability.state_key}"
            )
        state = apps[capability.state_key]
        if not isinstance(state, Mapping):
            raise AppPostconditionError(
                f"{app_id} canonical state apps.{capability.state_key} must be an object"
            )
        return {"apps": {capability.state_key: copy.deepcopy(dict(state))}}


__all__ = [
    "AndroidAppBackend",
    "AppBackend",
    "AppBackendError",
    "AppPostconditionError",
]
