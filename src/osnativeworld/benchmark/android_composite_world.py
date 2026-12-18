from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.android_bridge import AndroidCalendarBridge

from .android_app_world_base import FixedAndroidWorldConfig
from .android_framework_time import synchronize_android_framework_time
from .android_health_world import HealthAndroidWorldAdapter
from .android_message_calendar_world import _canonical_calendar_snapshot
from .android_messages_world import MessagesAndroidWorldAdapter
from .android_payment_world import PaymentAndroidWorldAdapter
from .android_shopping_payment_world import (
    ShoppingOrderLineAndroidWorldAdapter,
    ShoppingPaymentAndroidWorldAdapter,
)
from .android_shopping_world import ShoppingAndroidWorldAdapter
from .android_smarthome_world import SmartHomeAndroidWorldAdapter
from .android_system_context_world import AndroidSystemContextWorldAdapter
from .android_ticket_world import (
    TicketAndroidWorldAdapter,
    TicketAndroidWorldConfig,
    _b64_json,
    _parse_content_rows,
    _convert_columns,
)
from .dynamic_world import (
    AndroidWorldMutationAdapter,
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    PublicWorldEvent,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]
_MISSING = object()


def _canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _state_hash(value: Mapping[str, Any]) -> str:
    return hashlib.sha256(_canonical_json(value).encode("utf-8")).hexdigest()


def _path_parts(path: str) -> tuple[str, ...]:
    parts = tuple(part for part in path.split(".") if part)
    if not parts or ".".join(parts) != path:
        raise ValueError(f"invalid composite state path: {path!r}")
    return parts


def _read_path(root: Mapping[str, Any], path: str) -> Any:
    current: Any = root
    for part in _path_parts(path):
        if not isinstance(current, Mapping) or part not in current:
            return _MISSING
        current = current[part]
    return current


def _write_path(root: dict[str, Any], path: str, value: Any) -> None:
    parts = _path_parts(path)
    current = root
    for part in parts[:-1]:
        child = current.setdefault(part, {})
        if not isinstance(child, dict):
            raise WorldExecutionError(f"composite snapshot path collides at {path}")
        current = child
    key = parts[-1]
    if key in current and current[key] != value:
        raise WorldExecutionError(f"composite snapshot owners disagree at {path}")
    current[key] = copy.deepcopy(value)


def _root_covered(path: str, claims: Sequence[str]) -> bool:
    return any(path == claim or path.startswith(claim + ".") for claim in claims)


def _top_level_state_paths(snapshot: Mapping[str, Any]) -> tuple[str, ...]:
    paths: list[str] = []
    for root, value in snapshot.items():
        if root == "evaluator_private":
            continue
        if root == "apps" and isinstance(value, Mapping):
            paths.extend(f"apps.{app_id}" for app_id in value)
        else:
            paths.append(str(root))
    return tuple(paths)


@dataclass(frozen=True)
class CompositeRoute:
    """Declare one task-neutral state/event owner in a composite Android world."""

    name: str
    adapter: AndroidWorldMutationAdapter
    seed_paths: tuple[str, ...]
    snapshot_paths: tuple[str, ...]
    mutation_roots: tuple[str, ...] = ()
    event_sources: tuple[str, ...] = ()
    event_surfaces: tuple[str, ...] = ()

    def owns_mutation(self, target: str) -> bool:
        return any(target == root or target.startswith(root + ".") for root in self.mutation_roots)

    def owns_event(self, event: PublicWorldEvent) -> bool:
        source_matches = not self.event_sources or event.source in self.event_sources
        surface_matches = not self.event_surfaces or event.surface in self.event_surfaces
        return source_matches and surface_matches and bool(
            self.event_sources or self.event_surfaces
        )


class CompositeAndroidWorldMutationAdapter(AndroidWorldMutationAdapter):
    """Compose fixed Android App/system contracts without exposing evaluator APIs.

    Each child continues to own its normal RESET, world-event injection,
    canonical readback, and public Android delivery verification.  This class
    only splits the initial state, routes one-owner mutation batches, and
    merges canonical readback.  It never synthesizes an Agent observation.

    A transition may mutate one child only.  Existing Android receivers do not
    provide a rollback protocol, so pretending a multi-App mutation batch were
    atomic would make failed transitions irreproducible.  Cross-App behavior is
    represented as ordered DAG transitions instead.
    """

    exposure = "evaluator_only"

    def __init__(
        self,
        routes: Sequence[CompositeRoute],
        *,
        framework_initializer: Callable[[], Mapping[str, Any]] | None = None,
    ) -> None:
        if not routes:
            raise ValueError("composite world requires at least one route")
        self._routes = tuple(routes)
        self._private_state: dict[str, Any] = {}
        self._framework_initializer = framework_initializer
        self._validate_routes()

    @property
    def routes(self) -> tuple[CompositeRoute, ...]:
        return self._routes

    def _validate_routes(self) -> None:
        names = [route.name for route in self._routes]
        if any(not name.strip() for name in names) or len(names) != len(set(names)):
            raise ValueError("composite route names must be unique and non-empty")
        for route in self._routes:
            if getattr(route.adapter, "exposure", None) != "evaluator_only":
                raise TypeError(f"composite child {route.name} must be evaluator_only")
            if not route.seed_paths or not route.snapshot_paths:
                raise ValueError(
                    f"composite child {route.name} requires seed and snapshot paths"
                )
            for path in (
                *route.seed_paths,
                *route.snapshot_paths,
                *route.mutation_roots,
            ):
                _path_parts(path)

        for attribute in ("seed_paths", "snapshot_paths", "mutation_roots"):
            claims: list[tuple[str, str]] = []
            for route in self._routes:
                claims.extend((path, route.name) for path in getattr(route, attribute))
            for index, (left, left_owner) in enumerate(claims):
                for right, right_owner in claims[index + 1 :]:
                    if left_owner == right_owner:
                        continue
                    if (
                        left == right
                        or left.startswith(right + ".")
                        or right.startswith(left + ".")
                    ):
                        raise ValueError(
                            f"composite {attribute} overlap: {left_owner}:{left} and "
                            f"{right_owner}:{right}"
                        )

    def _validate_initial_state(self, initial_state: Mapping[str, Any]) -> None:
        if not isinstance(initial_state, Mapping):
            raise WorldExecutionError("composite initial_state must be an object")
        claims = tuple(path for route in self._routes for path in route.seed_paths)
        unsupported = [
            path
            for path in _top_level_state_paths(initial_state)
            if not _root_covered(path, claims)
        ]
        if unsupported:
            raise WorldExecutionError(
                "composite world has no seed owner for: " + ", ".join(sorted(unsupported))
            )
        for path in claims:
            if _read_path(initial_state, path) is _MISSING:
                raise WorldExecutionError(f"composite initial_state is missing {path}")

    def _seed_for(self, route: CompositeRoute, initial_state: Mapping[str, Any]) -> dict[str, Any]:
        seed: dict[str, Any] = {}
        for path in route.seed_paths:
            value = _read_path(initial_state, path)
            if value is _MISSING:
                raise WorldExecutionError(f"composite initial_state is missing {path}")
            _write_path(seed, path, value)
        if self._private_state:
            seed.update(copy.deepcopy(self._private_state))
        return seed

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._validate_initial_state(initial_state)
        raw_private = initial_state.get("evaluator_private")
        if "evaluator_private" in initial_state and not isinstance(raw_private, Mapping):
            raise WorldExecutionError("evaluator_private seed must be an object")
        self._private_state = (
            {"evaluator_private": copy.deepcopy(dict(raw_private))}
            if isinstance(raw_private, Mapping)
            else {}
        )
        # Framework time is a shared whole-phone surface, not an App-owned
        # table.  Initialize it once before any child RESET so Notifications,
        # Calendar and date-rendering all inhabit the same logical episode.
        framework_state = (
            dict(self._framework_initializer())
            if self._framework_initializer is not None
            else {}
        )
        children: dict[str, Any] = {}
        for route in self._routes:
            result = route.adapter.reset(self._seed_for(route, initial_state))
            children[route.name] = copy.deepcopy(dict(result))
        snapshot = self.snapshot()
        return {
            "transport": "composite_android_contract",
            "components": children,
            "framework_state": framework_state,
            "state_hash": _state_hash(snapshot),
        }

    def _route_for_mutations(
        self, mutations: Sequence[MutationRequest]
    ) -> CompositeRoute:
        if not mutations:
            raise WorldExecutionError("composite transition has no mutations")
        owners: list[CompositeRoute] = []
        for mutation in mutations:
            candidates = [route for route in self._routes if route.owns_mutation(mutation.target)]
            if len(candidates) != 1:
                raise WorldExecutionError(
                    f"composite mutation owner must be unique for {mutation.target}; "
                    f"matched={[route.name for route in candidates]}"
                )
            owners.append(candidates[0])
        if any(owner is not owners[0] for owner in owners[1:]):
            raise WorldExecutionError(
                "one composite transition may mutate only one component; use ordered DAG transitions"
            )
        return owners[0]

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        owner = self._route_for_mutations(mutations)
        result = owner.adapter.apply_batch(mutations, context)
        return {
            "component": owner.name,
            "component_result": copy.deepcopy(dict(result)),
        }

    def advance_scenario_time(self, scenario_time_ms: int) -> dict[str, Any]:
        """Advance every time-aware child without inventing a world event.

        This hook is evaluator-side lifecycle plumbing.  Calendar remains the
        owner of its ordinary start/end notifications, which both treatments
        receive through their normal Android surfaces.
        """

        time_updates: dict[str, Any] = {}
        for route in self._routes:
            advance = getattr(route.adapter, "advance_scenario_time", None)
            if callable(advance):
                time_updates[route.name] = copy.deepcopy(
                    dict(advance(scenario_time_ms))
                )
        return time_updates

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        candidates = [route for route in self._routes if route.owns_event(event)]
        if len(candidates) != 1:
            raise WorldExecutionError(
                "composite public event owner must be unique for "
                f"{event.surface}/{event.source}; matched={[route.name for route in candidates]}"
            )
        result = candidates[0].adapter.emit_public_event(event, context)
        return {
            "component": candidates[0].name,
            "component_result": copy.deepcopy(dict(result)),
        }

    def snapshot(self) -> Mapping[str, Any]:
        merged: dict[str, Any] = {}
        for route in self._routes:
            child = route.adapter.snapshot()
            undeclared = [
                path
                for path in _top_level_state_paths(child)
                if not _root_covered(path, route.snapshot_paths)
            ]
            if undeclared:
                raise WorldExecutionError(
                    f"composite child {route.name} returned undeclared state: "
                    + ", ".join(sorted(undeclared))
                )
            for path in route.snapshot_paths:
                value = _read_path(child, path)
                if value is _MISSING:
                    raise WorldExecutionError(
                        f"composite child {route.name} snapshot is missing {path}"
                    )
                _write_path(merged, path, value)
        merged.update(copy.deepcopy(self._private_state))
        apps = merged.get("apps", {})
        if isinstance(apps.get("health"), Mapping) and isinstance(apps.get("messages"), Mapping):
            from .health_share_evidence import health_share_evidence

            apps["health"]["share_evidence"] = health_share_evidence(apps["health"], apps["messages"])
        return merged


class CalendarReadbackAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Reset and canonically observe Calendar while Agent actions own edits."""

    exposure = "evaluator_only"
    PACKAGE = "com.dynamicworld.calendar"
    RESET_COMPONENT = (
        "com.dynamicworld.calendar/"
        "com.dynamicworld.calendar.receiver.CommandReceiver"
    )
    RESET_ACTION = "com.dynamicworld.calendar.RESET"
    TIME_ADVANCE_ACTION = "com.dynamicworld.calendar.TIME_ADVANCE"

    def __init__(
        self,
        config: FixedAndroidWorldConfig,
        *,
        scenario_start_time_ms: int,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config
        self._scenario_start_time_ms = scenario_start_time_ms
        self._process_runner = process_runner
        self._adb_path = config.adb_path or self._resolve_adb_path()
        self._calendar = AndroidCalendarBridge(
            serial=config.serial,
            adb=self._adb_path,
            expected_episode_id=config.episode_id,
        )

    @staticmethod
    def _resolve_adb_path() -> str:
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
        return str(candidate) if candidate is not None and candidate.exists() else "adb"

    def _invoke(self, arguments: Sequence[str]) -> str:
        try:
            completed = self._process_runner(
                [self._adb_path, "-s", self.config.serial, *arguments],
                capture_output=True,
                text=True,
                timeout=self.config.command_timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(f"Calendar Android operation failed: {exc}") from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout or "").strip()[:500]
            raise WorldExecutionError(
                f"Calendar Android operation returned {completed.returncode}: {detail}"
            )
        return completed.stdout or ""

    def _wait_for(self, description: str, read: Callable[[], Any], predicate: Callable[[Any], bool]) -> Any:
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: Any = None
        while True:
            last = read()
            if predicate(last):
                return last
            if time.monotonic() >= deadline:
                raise WorldExecutionError(f"timed out waiting for {description}; last={last!r}")
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    @staticmethod
    def _events(raw: Any) -> list[dict[str, Any]]:
        if isinstance(raw, Mapping):
            rows: list[dict[str, Any]] = []
            for event_id, value in raw.items():
                if not isinstance(value, Mapping):
                    raise WorldExecutionError("Calendar event values must be objects")
                row = copy.deepcopy(dict(value))
                row.setdefault("event_id", str(event_id))
                if str(row["event_id"]) != str(event_id):
                    raise WorldExecutionError("Calendar event key/value identity mismatch")
                rows.append(row)
            return rows
        if isinstance(raw, Sequence) and not isinstance(raw, (str, bytes)):
            if not all(isinstance(item, Mapping) for item in raw):
                raise WorldExecutionError("Calendar events must contain objects")
            return [copy.deepcopy(dict(item)) for item in raw]
        raise WorldExecutionError("Calendar events must be an object or array")

    def _list_events(self) -> dict[str, Any]:
        return (
            self._calendar.snapshot_events()
            if self.config.consolidated_snapshot
            else self._calendar.list_events()
        )

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        unsupported = set(initial_state) - {"apps", "evaluator_private"}
        apps = initial_state.get("apps")
        if unsupported or not isinstance(apps, Mapping) or set(apps) != {"calendar"}:
            raise WorldExecutionError("Calendar component requires exactly apps.calendar")
        calendar = apps["calendar"]
        if not isinstance(calendar, Mapping) or set(calendar) - {"events"}:
            raise WorldExecutionError("Calendar seed supports only events")
        events = self._events(calendar.get("events", {}))
        required = {"event_id", "title", "start_time", "end_time"}
        for index, event in enumerate(events):
            missing = required - set(event)
            if missing:
                raise WorldExecutionError(
                    f"Calendar seed event {index} is missing fields: {sorted(missing)}"
                )
        package_path = self._invoke(("shell", "pm", "path", self.PACKAGE)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(f"Calendar is not installed on {self.config.serial}")
        seed = {
            "taskId": self.config.task_id,
            "episodeId": self.config.episode_id,
            "scenarioTimeMs": self._scenario_start_time_ms,
            "initialState": {"events": events},
        }
        self._invoke(("shell", "am", "force-stop", self.PACKAGE))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.RESET_COMPONENT,
                "-a",
                self.RESET_ACTION,
                "--es",
                "task_seed_b64",
                _b64_json(seed),
            )
        )
        self._wait_for(
            "Calendar episode reset",
            self._calendar.reset_status,
            lambda value: value.get("episode_id") == self.config.episode_id,
        )
        expected_by_id = {str(event["event_id"]): event for event in events}

        def reset_visible(value: Mapping[str, Any]) -> bool:
            calendar_snapshot = value["apps"]["calendar"]
            actual_by_id = {
                str(event.get("event_id", "")): event
                for event in calendar_snapshot["event_list"]
            }
            if set(actual_by_id) != set(expected_by_id):
                return False
            defaults: Mapping[str, Any] = {
                "location": "",
                "description": "",
                "recurrence_rule": "",
                "time_zone": self.config.timezone,
                "source_app": "manual",
                "source_reference": "",
                "status": "confirmed",
                "status_reason": "",
            }
            for event_id, expected in expected_by_id.items():
                actual = actual_by_id[event_id]
                for field in ("title", "start_time", "end_time", *defaults):
                    wanted = expected.get(field, defaults.get(field))
                    if field == "time_zone" and wanted is None:
                        continue
                    if actual.get(field) != wanted:
                        return False
            return True

        snapshot = self._wait_for(
            "Calendar canonical reset readback",
            self.snapshot,
            reset_visible,
        )
        return {
            "transport": "adb_calendar_readback_contract",
            "verified_via": "calendar_capability_provider",
            "event_count": len(events),
            "state_hash": _state_hash(snapshot),
        }

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        raise WorldExecutionError(
            "Calendar world mutations are not supported; Calendar changes belong to the Agent"
        )

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        raise WorldExecutionError("Calendar component does not inject public events")

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.RESET_COMPONENT,
                "-a",
                self.TIME_ADVANCE_ACTION,
                "--el",
                "scenario_time_ms",
                str(scenario_time_ms),
            )
        )
        expected_states = {
            "cancelled": "cancelled",
        }

        def settled(value: Mapping[str, Any]) -> bool:
            events = value.get("events", [])
            if not isinstance(events, list):
                return False
            for event in events:
                if not isinstance(event, Mapping):
                    return False
                status = str(event.get("status", "confirmed"))
                if status in expected_states:
                    expected = expected_states[status]
                else:
                    start_time = int(event.get("start_time", 0))
                    end_time = int(event.get("end_time", 0))
                    expected = (
                        "upcoming"
                        if scenario_time_ms < start_time
                        else "in_progress"
                        if scenario_time_ms < end_time
                        else "completed"
                    )
                if event.get("temporal_state") != expected:
                    return False
            return True

        self._wait_for(
            f"Calendar scenario time {scenario_time_ms}",
            self._list_events,
            settled,
        )
        return {
            "sent": True,
            "scenario_time_ms": scenario_time_ms,
            "verified_via": "calendar_temporal_state_readback",
        }

    def snapshot(self) -> Mapping[str, Any]:
        state = _canonical_calendar_snapshot(self._list_events())
        raw = self._invoke((
            'shell', 'content', 'query', '--uri',
            'content://com.dynamicworld.calendar.provider/operations?limit=500',
        ))
        if not raw.strip() or ('Row:' not in raw and 'No result found.' not in raw):
            raise WorldExecutionError('Calendar operation history readback is not a valid provider cursor')
        operations = [
            _convert_columns(row, integer_fields={'before_version', 'after_version', 'timestamp', 'observed_at_ms'}, float_fields=set())
            for row in _parse_content_rows(raw)
        ]
        if not operations and raw.strip() != 'No result found.':
            raise WorldExecutionError('Calendar operation history cursor cannot be parsed')
        for row in operations:
            before, after = row.get('before_version'), row.get('after_version')
            row['changed'] = after != before if isinstance(before, int) and isinstance(after, int) else None
        state['operations'] = operations
        state['operations_complete'] = len(operations) < 500 and all(
            row.get('operation_id') and isinstance(row.get('event_id'), str) and row.get('operation_type') and row.get('status')
            and row.get('changed') is not None for row in operations
        )
        return {"apps": {"calendar": state}}


def _fixed_config(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None,
) -> FixedAndroidWorldConfig:
    declared_framework = set(manifest.initialization.framework_surfaces)
    return FixedAndroidWorldConfig(
        serial=serial,
        adb_path=adb_path,
        task_id=manifest.scenario_id,
        episode_id=manifest.episode_id,
        scenario_time_ms=manifest.start_time_ms,
        snapshot_cache_ttl_s=0.0,
        timezone=(
            manifest.initialization.timezone
            if "android.system.timezone" in declared_framework
            else None
        ),
        synchronize_framework_clock="android.system.wall_clock" in declared_framework,
        consolidated_snapshot=True,
    )


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> CompositeAndroidWorldMutationAdapter:
    """Create a composite from the App/system namespaces present in a manifest."""

    apps = manifest.initial_state.get("apps", {})
    if not isinstance(apps, Mapping):
        raise WorldExecutionError("composite manifest initial_state.apps must be an object")
    requested = set(str(app_id) for app_id in apps)
    supported = {
        "ticket",
        "shopping",
        "payment",
        "messages",
        "calendar",
        "smarthome",
        "health",
    }
    unsupported = requested - supported
    if unsupported:
        raise WorldExecutionError(
            "composite factory has no fixed Android contract for: "
            + ", ".join(sorted(unsupported))
        )
    if "payment" in requested and not ({"shopping", "ticket"} & requested):
        raise WorldExecutionError(
            "composite payment state requires a paired Shopping or Ticket contract"
        )
    if "ticket" in requested and "shopping" in requested:
        raise WorldExecutionError(
            "composite Ticket and Shopping routes both own Payment support; "
            "split them into ordered scenarios instead"
        )
    config = _fixed_config(manifest, serial=serial, adb_path=adb_path)
    routes: list[CompositeRoute] = []

    if {"shopping", "payment"} <= requested:
        # Reuse the task-neutral Shopping/Payment composite rather than reset
        # the two Apps independently. It clears Payment first and then resets
        # Shopping with its internal Payment support disabled.
        shopping_payment = ShoppingPaymentAndroidWorldAdapter(config)
        routes.append(
            CompositeRoute(
                "shopping_payment",
                shopping_payment,
                seed_paths=("apps.shopping", "apps.payment"),
                snapshot_paths=("apps.shopping", "apps.payment"),
                mutation_roots=("apps.shopping", "apps.payment"),
                event_sources=(
                    ShoppingAndroidWorldAdapter.PACKAGE,
                    PaymentAndroidWorldAdapter.PACKAGE,
                ),
                event_surfaces=("android.notification",),
            )
        )
    elif "shopping" in requested:
        # A Shopping-only route keeps its existing public checkout support and
        # exposes the canonical order-line readback used by shared verifiers.
        shopping = ShoppingOrderLineAndroidWorldAdapter(config)
        routes.append(
            CompositeRoute(
                "shopping",
                shopping,
                seed_paths=("apps.shopping",),
                snapshot_paths=("apps.shopping",),
                mutation_roots=("apps.shopping",),
                event_sources=(ShoppingAndroidWorldAdapter.PACKAGE,),
                event_surfaces=("android.notification",),
            )
        )

    if "ticket" in requested:
        ticket = TicketAndroidWorldAdapter(
            TicketAndroidWorldConfig(
                serial=serial,
                adb_path=adb_path,
                task_id=manifest.scenario_id,
                episode_id=manifest.episode_id,
                scenario_start_time_ms=manifest.start_time_ms,
                snapshot_cache_ttl_s=0.0,
                timezone=config.timezone,
                synchronize_framework_clock=config.synchronize_framework_clock,
            )
        )
        routes.append(
            CompositeRoute(
                "ticket",
                ticket,
                seed_paths=(
                    ("apps.ticket", "apps.payment")
                    if "payment" in requested
                    else ("apps.ticket",)
                ),
                snapshot_paths=("apps.ticket", "apps.payment"),
                mutation_roots=("apps.ticket",),
                event_sources=(TicketAndroidWorldAdapter.PACKAGE,),
                event_surfaces=("android.notification",),
            )
        )
    if "smarthome" in requested:
        smarthome = SmartHomeAndroidWorldAdapter(config)
        routes.append(
            CompositeRoute(
                "smarthome",
                smarthome,
                seed_paths=("apps.smarthome",),
                snapshot_paths=("apps.smarthome",),
                mutation_roots=("apps.smarthome",),
                event_sources=(SmartHomeAndroidWorldAdapter.PACKAGE,),
                event_surfaces=("android.notification",),
            )
        )
    if "health" in requested:
        health = HealthAndroidWorldAdapter(
            config,
            process_runner=subprocess.run,
            reset_messages_support="messages" not in requested,
        )
        routes.append(
            CompositeRoute(
                "health",
                health,
                seed_paths=("apps.health",),
                snapshot_paths=("apps.health",),
                mutation_roots=("apps.health",),
                event_sources=(HealthAndroidWorldAdapter.PACKAGE,),
                event_surfaces=("android.notification",),
            )
        )
    if "messages" in requested:
        messages = MessagesAndroidWorldAdapter(
            config,
            scenario_start_time_ms=manifest.start_time_ms,
        )
        routes.append(
            CompositeRoute(
                "messages",
                messages,
                seed_paths=("apps.messages",),
                snapshot_paths=("apps.messages",),
                mutation_roots=("apps.messages",),
                event_sources=(MessagesAndroidWorldAdapter.PACKAGE,),
                event_surfaces=("android.notification",),
            )
        )
    if "calendar" in requested:
        calendar = CalendarReadbackAndroidWorldAdapter(
            config,
            scenario_start_time_ms=manifest.start_time_ms,
        )
        routes.append(
            CompositeRoute(
                "calendar",
                calendar,
                seed_paths=("apps.calendar",),
                snapshot_paths=("apps.calendar",),
            )
        )
    if "android" in manifest.initial_state:
        system = AndroidSystemContextWorldAdapter(config)
        routes.append(
            CompositeRoute(
                "android",
                system,
                seed_paths=("android",),
                snapshot_paths=("android",),
                mutation_roots=("android",),
                event_surfaces=("android.system_event",),
            )
        )
    if not routes:
        raise WorldExecutionError("composite manifest has no supported state namespace")
    framework_initializer: Callable[[], Mapping[str, Any]] | None = None
    declared_framework = set(manifest.initialization.framework_surfaces)
    if declared_framework.intersection(
        {"android.system.timezone", "android.system.wall_clock"}
    ):
        first_invoke = getattr(routes[0].adapter, "_invoke", None)
        if not callable(first_invoke):
            raise WorldExecutionError(
                "composite framework initialization has no fixed Android transport"
            )

        def initialize_framework() -> Mapping[str, Any]:
            return synchronize_android_framework_time(
                first_invoke,
                timezone=(
                    manifest.initialization.timezone
                    if "android.system.timezone" in declared_framework
                    else None
                ),
                synchronize_clock="android.system.wall_clock" in declared_framework,
                scenario_time_ms=manifest.start_time_ms,
            )

        framework_initializer = initialize_framework
    return CompositeAndroidWorldMutationAdapter(
        routes,
        framework_initializer=framework_initializer,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run a composite real Android dynamic world")
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb-path")
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    args = parser.parse_args(argv)

    manifest = ScenarioManifest.load(args.scenario)
    runner = DynamicMobileWorldRunner(
        manifest,
        create_adapter(manifest, serial=args.serial, adb_path=args.adb_path),
        artifact_dir=args.artifact_dir,
    )
    runner.start()
    for target in args.advance_to:
        runner.advance_to(target)
    print(json.dumps(runner.evaluator_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())


__all__ = [
    "CalendarReadbackAndroidWorldAdapter",
    "CompositeAndroidWorldMutationAdapter",
    "CompositeRoute",
    "create_adapter",
    "main",
]
