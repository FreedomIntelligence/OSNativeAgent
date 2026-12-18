"""Live API 37 transport for continuous multi-task calibration Scenarios."""

from __future__ import annotations

import copy
import json
import os
import re
import subprocess
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output
from osnativeworld.world.app_catalog import AppControlCatalog
from osnativeworld.world.controller import PostconditionFailed
from osnativeworld.world.protocol import ApplyCommand

from .case_v1 import InjectionSpec
from .flight_cases_live import FlightCasesLiveTransport
from .location_calendar_live import (
    _calendar_state,
    _tool_arguments,
    _trajectory_projection,
)
from .notification_evidence import notification_evidence
from .health_share_evidence import health_share_evidence
from .media_fixture import MediaFixture
from osnativeworld.evaluation.question_metrics import question_call_metrics


DEFAULT_CALIBRATION_PATH = (
    Path(__file__).resolve().parent
    / "calibration_scenarios"
    / "travel_day_six_tasks_calibration_v4.json"
)
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_SHOPPING_PACKAGE = "com.dynamicworld.shopping"
_CALIBRATION_PACKAGE_ORDER_ID = "SM48301"


class CalibrationLiveError(RuntimeError):
    """A required live calibration surface could not be read or changed."""


def world_timing_summary(receipts: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    """Expose scheduled versus actual device time; RESET is not an APPLY."""
    clocks = []
    for receipt in receipts:
        if receipt.get("operation") != "apply":
            continue
        transport = receipt.get("transport")
        clock = transport.get("time") if isinstance(transport, Mapping) else receipt.get("time")
        if not isinstance(clock, Mapping):
            continue
        requested, observed = clock.get("requested_epoch_ms"), clock.get("observed_epoch_ms")
        if not all(isinstance(value, int) and not isinstance(value, bool) for value in (requested, observed)):
            continue
        before = clock.get("before_epoch_ms")
        clocks.append({
            "event_id": receipt.get("event_id"), "requested_epoch_ms": requested,
            "observed_epoch_ms": observed, "lateness_ms": max(0, observed - requested),
            "clock_rewound": observed < before if isinstance(before, int) else None,
        })
    return {
        "execution_model": "sequential_controlled_events_with_live_android_clock",
        "world_injections_continue_during_agent_inference": False,
        "apply_clock_observations": clocks,
        "max_lateness_ms": max((row["lateness_ms"] for row in clocks), default=None),
        "rewind_count": sum(row["clock_rewound"] is True for row in clocks),
        "scope": "clock application receipts, not proof of identical wall-clock event timing across arms",
    }


def _iso_at(epoch_ms: int) -> str:
    return datetime.fromtimestamp(epoch_ms / 1_000, timezone.utc).isoformat().replace(
        "+00:00", "Z"
    )


def _normalize_tool_calls(snapshot: Mapping[str, Any]) -> list[Mapping[str, Any]]:
    projection = _trajectory_projection(snapshot)
    calls = projection.get("tool_calls", [])
    return [item for item in calls if isinstance(item, Mapping)]


def _device_tool_name(call: Mapping[str, Any]) -> str:
    name = str(call.get("name", ""))
    arguments = _tool_arguments(call)
    if name == "call_device_tool":
        value = arguments.get("toolName")
        return str(value) if isinstance(value, str) else ""
    if name != "os_call":
        return ""
    nested = arguments.get("arguments")
    if not isinstance(nested, Mapping):
        return ""
    value = nested.get("toolName")
    return str(value) if isinstance(value, str) else ""


def project_stage_agent(snapshot: Mapping[str, Any]) -> dict[str, Any]:
    """Project one trajectory delta into route-neutral stage evidence."""

    projection = _trajectory_projection(snapshot)
    calls = _normalize_tool_calls(snapshot)
    notify_texts: list[str] = []
    for call in calls:
        if call.get("name") != "notify_user":
            continue
        message = _tool_arguments(call).get("message")
        if isinstance(message, str) and message.strip():
            notify_texts.append(message.strip())
    names = [str(call.get("name", "")) for call in calls]
    device_tools = [_device_tool_name(call) for call in calls]
    used_system_calendar_read = "search_calendar_event" in device_tools
    return {
        "notification_evidence": notification_evidence(snapshot),
        # ``delivery_*`` is the route-neutral contract used by paired
        # OS-native/GUI scoring.  The notify aliases remain for archived
        # development reports and older Case V1 predicates.
        "delivery_count": len(notify_texts),
        "delivery_texts": notify_texts,
        "notify_count": len(notify_texts),
        "notify_texts": notify_texts,
        # The projector cannot infer turn termination from tool rows alone.
        # Scenario runners set this after observing a successful terminal.
        "accepted": False,
        **question_call_metrics(calls),
        "tool_call_count": len(calls),
        "tool_names": names,
        "device_tool_names": [name for name in device_tools if name],
        "used_note_create": "create_note" in device_tools,
        "used_ticket_read": bool(projection.get("used_ticket_read")),
        "used_ticket_search": bool(projection.get("used_ticket_search")),
        # Calendar is reachable through both AppFunctions and the frozen
        # os-system-tools wrapper.  The latter appears as call_device_tool (or
        # a nested os_call), so looking only at the outer capability name would
        # incorrectly score a real CalendarProvider read as absent.
        "used_calendar_read": bool(projection.get("used_calendar_read"))
        or used_system_calendar_read,
        "used_location_read": bool(projection.get("used_location_read")),
        "used_monitor_register": "os_monitor_register" in names,
        "used_monitor_remove": "os_monitor_remove" in names,
    }


def project_shopping_eta_monitors(snapshot: Mapping[str, Any]) -> dict[str, Any]:
    """Project whether the calibration's package watch can receive ETA events.

    The multi-task runner owns several Android Agent Sessions, while the base
    transport namespace is deliberately not one of those Session ids.  This
    projection consumes the evaluator-only global monitor rows and accepts
    either the App's exact status callback or the robust Android notification
    pair.  A normally completed assistant turn alone is not proof that a
    standing delegation was actually installed.
    """

    rows = snapshot.get("active_monitors", [])
    active = (
        [row for row in rows if isinstance(row, Mapping)]
        if isinstance(rows, Sequence) and not isinstance(rows, (str, bytes))
        else []
    )
    shopping = [
        row for row in active if row.get("package_name") == _SHOPPING_PACKAGE
    ]

    app_event_ready = False
    notification_types: set[str] = set()
    for row in shopping:
        source = row.get("source")
        event_type = row.get("event_type")
        raw_filter = row.get("filter", {})
        filter_value = raw_filter if isinstance(raw_filter, Mapping) else {}
        if source == "app_event" and event_type == "changed" and not filter_value:
            app_event_ready = True
        elif source == "app_event" and event_type == "order_status_changed":
            object_handle = filter_value.get("object_handle")
            if object_handle in (None, _CALIBRATION_PACKAGE_ORDER_ID):
                app_event_ready = True
        elif source == "notification" and event_type == "changed" and not filter_value:
            notification_types.update(("posted", "updated"))
        elif source == "notification" and event_type in {"posted", "updated"}:
            notification_types.add(str(event_type))

    return {
        "shopping_active_monitor_count": len(shopping),
        "shopping_eta_watch_ready": app_event_ready
        or notification_types == {"posted", "updated"},
    }


@dataclass
class OsOwnedAppProbe:
    """Evaluator-only scoped state/reset for one OS-owned debug provider."""

    serial: str = "emulator-5554"
    adb_path: str | None = None
    authority: str = "org.osnative.notes.research"
    package: str = "org.osnative.notes"
    timeout_s: float = 30.0
    process_runner: Any = subprocess.run
    retry_sleep: Any = time.sleep
    readback_attempts: list[dict[str, Any]] = field(default_factory=list, init=False)

    def __post_init__(self) -> None:
        if _SERIAL_RE.fullmatch(self.serial) is None:
            raise ValueError("invalid Android serial")
        if self.adb_path is None:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
            self.adb_path = (
                str(candidate) if candidate is not None and candidate.exists() else "adb"
            )

    def call(self, method: str) -> Mapping[str, Any]:
        if method not in {"state", "reset"}:
            raise ValueError("OS-owned evaluator probe supports only state/reset")
        # Only repeat read-only reads; a reset must never be replayed because
        # its reply was lost. Do not substitute a previous stage's state.
        attempts = 3 if method == "state" else 1
        for attempt in range(1, attempts + 1):
            try:
                value = self._call_once(method)
            except CalibrationLiveError as exc:
                self.readback_attempts.append({
                    "method": method, "attempt": attempt, "status": "error",
                    "error": str(exc),
                })
                if attempt == attempts:
                    raise
                self.retry_sleep((0.25, 1.0)[attempt - 1])
            else:
                self.readback_attempts.append({
                    "method": method, "attempt": attempt, "status": "ok",
                })
                return value
        raise AssertionError("unreachable evaluator readback attempt")

    def _call_once(self, method: str) -> Mapping[str, Any]:
        label = f"OS-owned evaluator provider {self.authority}"
        try:
            completed = self.process_runner(
                [
                    str(self.adb_path),
                    "-s",
                    self.serial,
                    "shell",
                    "content",
                    "call",
                    "--uri",
                    f"content://{self.authority}",
                    "--method",
                    method,
                ],
                capture_output=True,
                text=True,
                timeout=self.timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise CalibrationLiveError(f"{label} failed: {exc}") from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout or "").strip()
            raise CalibrationLiveError(
                f"{label} exited {completed.returncode}: {detail[-500:]}"
            )
        raw = completed.stdout.strip()
        if "Bundle[" not in raw or "result_json=" not in raw:
            detail = (completed.stderr or raw)[-500:]
            raise CalibrationLiveError(f"{label} omitted the state envelope: {detail}")
        try:
            value = parse_bundle_output(raw)
        except (TypeError, ValueError, json.JSONDecodeError) as exc:
            raise CalibrationLiveError(f"{label} returned malformed state") from exc
        surface = {
            "org.osnative.notes.research": "notes",
            "org.osnative.alarm.research": "alarms",
            "org.osnative.collections.research": "collections",
        }.get(self.authority)
        if not isinstance(value, Mapping) or not value:
            raise CalibrationLiveError(f"{label} returned empty/non-object state")
        if surface is not None:
            rows, count = value.get(surface), value.get("count")
            if (not isinstance(rows, list) or not all(isinstance(row, Mapping) for row in rows)
                    or type(count) is not int or count != len(rows)):
                raise CalibrationLiveError(f"{label} returned incomplete {surface}/count state")
        return copy.deepcopy(dict(value))

    def reset(self) -> Mapping[str, Any]:
        state = copy.deepcopy(dict(self.call("reset")))
        try:
            stopped = self.process_runner(
                [
                    str(self.adb_path),
                    "-s",
                    self.serial,
                    "shell",
                    "am",
                    "force-stop",
                    self.package,
                ],
                capture_output=True,
                text=True,
                timeout=self.timeout_s,
                check=False,
            )
            if stopped.returncode != 0:
                detail = (stopped.stderr or stopped.stdout or "").strip()
                raise CalibrationLiveError(
                    "Notes UI force-stop failed: " + detail[-500:]
                )
            process = self.process_runner(
                [
                    str(self.adb_path),
                    "-s",
                    self.serial,
                    "shell",
                    "pidof",
                    self.package,
                ],
                capture_output=True,
                text=True,
                timeout=self.timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise CalibrationLiveError(f"Notes UI cleanup failed: {exc}") from exc
        if str(process.stdout or "").strip():
            raise CalibrationLiveError("Notes UI process survived scoped reset")
        state["ui_process_running_after"] = False
        return state

    def state(self) -> Mapping[str, Any]:
        return self.call("state")


@dataclass
class CalibrationLiveTransport(FlightCasesLiveTransport):
    """Compose real product-App, system and OS-owned state for Scenario V2."""

    expected_deadline_at_ms: int = 1815287400000
    notes_probe: OsOwnedAppProbe | None = None
    os_owned_probes: dict[str, OsOwnedAppProbe] = field(default_factory=dict)

    def __post_init__(self) -> None:
        super().__post_init__()
        if self.notes_probe is None:
            self.notes_probe = OsOwnedAppProbe(
                serial=self.serial,
                adb_path=self.adb_path,
            )
        self._logical_time_ms = 0
        self._declared_readback_apps: dict[str, str] = {}
        self._current_location_parameters: Mapping[str, Any] | None = None
        self._media_fixture = None
        self._runtime_dependencies = {}
        self._execution_clock_receipt_start = 0

    def configure_measurement(self, scenario) -> None:
        from .measurement_contract import for_scenario
        self._measurement_contract = for_scenario(scenario)

    def reset(self, initial_scene: Mapping[str, Any]) -> None:
        supported = {"baseline", "start_at", "timezone", "apps", "system", "media"}
        unknown = set(initial_scene) - supported
        if unknown:
            raise ValueError(
                f"calibration initial_scene has unsupported fields: {sorted(unknown)}"
            )
        apps = initial_scene.get("apps", {})
        if not isinstance(apps, Mapping):
            raise ValueError("calibration initial_scene.apps must be an object")
        catalog = AppControlCatalog.load()
        os_owned_apps = {"alarm": "alarms", "collections": "collections"}
        for app_id in apps.keys() & os_owned_apps.keys():
            if apps[app_id] != {}:
                raise ValueError(f"{app_id} initial state currently requires an empty object")
        declared_readbacks = {
            app_id: catalog.app(app_id).state_key for app_id in apps if app_id not in os_owned_apps
        }
        measurement = getattr(self, '_measurement_contract', None)
        if measurement:
            for app_id in measurement['apps']:
                if app_id not in {'os', 'files', 'photos', 'notes'} | os_owned_apps.keys():
                    declared_readbacks[app_id] = catalog.app(app_id).state_key
        for app_id in apps.keys() & os_owned_apps.keys():
            if app_id not in self.os_owned_probes:
                self.os_owned_probes[app_id] = OsOwnedAppProbe(
                    serial=self.serial, adb_path=self.adb_path,
                    authority=f"org.osnative.{app_id}.research", package=f"org.osnative.{app_id}",
                )
        self._runtime_dependencies = {}
        self._execution_clock_receipt_start = len(self.receipts)
        prepared = copy.deepcopy(dict(initial_scene))
        media_spec = prepared.pop('media', None)
        self._media_fixture = (
            MediaFixture(self.serial, self.adb_path, media_spec) if media_spec is not None else None
        )
        # Calendar has a shared Android/system projection, so always start it
        # from the complete product baseline and merge an optional event
        # overlay.  Other App overlays stay sparse and are validated by the
        # normal App catalog/domain adapters rather than by this benchmark.
        prepared_apps = copy.deepcopy(dict(apps))
        for app_id in os_owned_apps:
            prepared_apps.pop(app_id, None)
        prepared_apps["calendar"] = _calendar_state(initial_scene)
        prepared["apps"] = prepared_apps
        super().reset(prepared)
        if self._media_fixture is not None:
            self._media_fixture.reset()
            self.receipts.append({'operation': 'reset_media', 'status': 'applied',
                                  'readback': self._media_fixture.readback()})
        # A fresh scenario must not inherit the previous scenario's readers.
        self._declared_readback_apps = declared_readbacks
        system = initial_scene.get("system", {})
        raw_location = system.get("location") if isinstance(system, Mapping) else None
        if isinstance(raw_location, Mapping):
            nested = raw_location.get("parameters")
            self._current_location_parameters = copy.deepcopy(
                dict(nested if isinstance(nested, Mapping) else raw_location)
            )
        else:
            self._current_location_parameters = None
        notes = self.notes_probe.reset()  # type: ignore[union-attr]
        if notes.get("count") != 0 or notes.get("notes") != []:
            raise CalibrationLiveError("Notes scoped RESET did not converge to empty state")
        for app_id, probe in self.os_owned_probes.items():
            state = copy.deepcopy(dict(probe.reset()))
            if state.get("count") != 0 or state.get(os_owned_apps[app_id]) != []:
                raise CalibrationLiveError(f"{app_id} scoped RESET did not converge to empty state")
            self.receipts.append({"operation": "reset_os_owned_app", "app": app_id,
                                  "status": "applied", "readback": state})
        self._logical_time_ms = int(
            datetime.fromisoformat(str(initial_scene["start_at"])).timestamp() * 1_000
        )
        self._record_initial_measurement()
        self.receipts.append(
            {
                "operation": "reset_os_owned_app",
                "app": "notes",
                "status": "applied",
                "readback": notes,
            }
        )

        if getattr(self, '_measurement_contract', None):
            # Full contract, not just the historically broken Ticket field.
            initial = self.readback()
            self.receipts.append({'operation': 'measurement_preflight',
                                  'evidence': initial['evaluator']['measurement_validation']})

    def _record_initial_measurement(self) -> None:
        # RESET does not use APPLY's clock transport. Capture its actual
        # completion before the first subject turn, rather than leaving the
        # first scoring window unbounded or substituting the planned time.
        system_state = self.world.readback("system")
        observed = system_state.get("system", {}).get("time", {}).get("epoch_ms")
        ticket_state = self._app_state("ticketbooking", "ticket")
        if type(observed) is not int or observed < self._logical_time_ms:
            raise CalibrationLiveError("RESET initial measurement has no valid Android clock")
        if not isinstance(ticket_state.get("order_travelers"), list):
            raise CalibrationLiveError("RESET initial measurement is missing Ticket order_travelers")
        self.receipts.append({
            "operation": "initial_measurement", "status": "applied",
            "transport": {"time": {
                "requested_epoch_ms": self._logical_time_ms,
                "observed_epoch_ms": observed,
                "readback": "android_framework_after_reset_before_subject",
            }},
            "measurement_schema": {"ticket_order_travelers": "observed_list"},
        })

    def _refresh_unchanged_system_location(self, at_ms: int) -> None:
        """Republish a static World location as a fresh Android GNSS fix.

        Android's shell test provider emits one fix per injection, whereas a
        physical phone continues sampling while the user remains stationary.
        Scenario time can advance across long model/UI turns, so replay the
        last evaluator-owned location before the next activation. This changes
        no semantic World state and exposes no task metadata to the Agent.
        """

        if self._current_location_parameters is None:
            return
        max_delivery_attempts = 3
        for attempt in range(1, max_delivery_attempts + 1):
            self._event_index += 1
            try:
                receipt = self.world.execute(  # type: ignore[union-attr]
                    ApplyCommand(
                        at=_iso_at(at_ms),
                        event_id=(
                            f"{self.session_id}:location-refresh:"
                            f"{self._event_index}:attempt-{attempt}"
                        ),
                        app="system",
                        operation="location.set",
                        payload=copy.deepcopy(
                            dict(self._current_location_parameters)
                        ),
                    )
                )
            except PostconditionFailed as exc:
                # ADB's test GNSS provider occasionally drops a single fix.
                # Republish only this idempotent unchanged-location operation;
                # all other World mutations and failure classes remain strict.
                self.receipts.append(
                    {
                        "operation": "refresh_system_location_attempt",
                        "status": "postcondition_failed",
                        "attempt": attempt,
                        "max_attempts": max_delivery_attempts,
                        "error": str(exc),
                        "receipt": copy.deepcopy(exc.receipt),
                    }
                )
                if attempt == max_delivery_attempts:
                    raise
                continue

            successful_receipt = copy.deepcopy(dict(receipt))
            successful_receipt["refresh_attempt"] = attempt
            successful_receipt["prior_failed_attempts"] = attempt - 1
            self.receipts.append(successful_receipt)
            return

    def advance_user_time(self, at_ms: int) -> None:
        """Advance the real Android clock before a timestamped natural user turn."""

        if at_ms <= self._logical_time_ms:
            return
        self._event_index += 1
        receipt = self.world.execute(  # type: ignore[union-attr]
            ApplyCommand(
                at=_iso_at(at_ms),
                event_id=f"{self.session_id}:clock:{self._event_index}",
                app="system",
                operation="time.advance",
                payload={},
            )
        )
        self.receipts.append(receipt)
        self._refresh_unchanged_system_location(at_ms)
        self._logical_time_ms = at_ms

    def scheduling_state(self) -> Mapping[str, Any]:
        """Observe Agent-owned deadlines without exposing evaluator state."""
        state = dict(self.agent_probe.store_snapshot())
        state["observed_at_ms"] = self.current_time_ms()
        return state

    def current_time_ms(self) -> int:
        return self.agent_probe.device_epoch_ms()

    def inject(self, injections: Sequence[InjectionSpec], *, at_ms: int) -> None:
        if self.trajectory is not None:
            self.event_marker = self.trajectory.mark(self.session_id)
        location_changed = False
        for injection in injections:
            if "." not in injection.template:
                raise ValueError("injection template must be <app>.<operation>")
            app_id, operation = injection.template.split(".", 1)
            parameters = copy.deepcopy(dict(injection.parameters))
            runtime_reference = parameters.get('order_id')
            if isinstance(runtime_reference, Mapping) and '$runtime_ref' in runtime_reference:
                from .runtime_reference import resolve_reference
                if app_id != 'mdidi' or operation not in {'order.status', 'driver.location'}:
                    raise ValueError('runtime order references are limited to DiDi world changes')
                key = runtime_reference['$runtime_ref']
                identity, dependency = resolve_reference(runtime_reference, self.readback(), self._runtime_dependencies.get(key))
                self._runtime_dependencies[key] = dependency
                if identity is None:
                    self.receipts.append({'operation': 'dependency_unmet', 'template': injection.template,
                                          'reference': key, 'at_ms': at_ms, **dependency})
                    continue
                parameters['order_id'] = identity
            if app_id == 'media':
                if operation != 'publish' or self._media_fixture is None or set(injection.parameters) != {'files'}:
                    raise ValueError('media event requires a registered fixture and file list')
                self.advance_user_time(at_ms)
                self._media_fixture.publish(injection.parameters['files'])
                self.receipts.append({'operation': 'publish_media', 'status': 'applied',
                                      'at_ms': at_ms, 'files': list(injection.parameters['files'])})
                continue
            if app_id != "system":
                capability = AppControlCatalog.load().app(app_id)
                self._declared_readback_apps[app_id] = capability.state_key
            if app_id == "system" and operation == "location.set":
                target_app = "system"
                target_operation = "location.set"
                self._current_location_parameters = copy.deepcopy(
                    dict(injection.parameters)
                )
                location_changed = True
            else:
                target_app = app_id
                target_operation = operation
            self._event_index += 1
            receipt = self.world.execute(  # type: ignore[union-attr]
                ApplyCommand(
                    at=_iso_at(at_ms),
                    event_id=f"{self.session_id}:event:{self._event_index}",
                    app=target_app,
                    operation=target_operation,
                    payload=parameters,
                )
            )
            self.receipts.append(receipt)
        if not location_changed:
            self._refresh_unchanged_system_location(at_ms)
        self._logical_time_ms = max(self._logical_time_ms, at_ms)

    def readback(self) -> Mapping[str, Any]:
        snapshot = copy.deepcopy(dict(super().readback()))
        boundaries = {}
        for receipt in self.receipts[self._execution_clock_receipt_start:]:
            clock = receipt.get('transport', {}).get('time', {})
            requested, observed = clock.get('requested_epoch_ms'), clock.get('observed_epoch_ms')
            if isinstance(requested, int) and isinstance(observed, int):
                boundaries.setdefault(str(requested), observed)
        snapshot.setdefault('evaluator', {})['execution_clock'] = {
            'boundaries': boundaries, 'through_ms': self._logical_time_ms,
        }
        if getattr(self, '_runtime_dependencies', None):
            snapshot.setdefault('evaluator', {})['dependencies'] = copy.deepcopy(self._runtime_dependencies)
        if getattr(self, '_media_fixture', None) is not None:
            snapshot['media'] = self._media_fixture.readback()
        apps = snapshot.get("apps")
        agent = snapshot.get("agent")
        if not isinstance(apps, dict) or not isinstance(agent, dict):
            raise CalibrationLiveError("base calibration readback is malformed")
        apps["notes"] = copy.deepcopy(dict(self.notes_probe.state()))  # type: ignore[union-attr]
        for app_id, probe in self.os_owned_probes.items():
            apps[app_id] = copy.deepcopy(dict(probe.state()))
        snapshot.setdefault("evaluator", {})["os_owned_readback_attempts"] = {
            app_id: copy.deepcopy(getattr(probe, "readback_attempts", []))
            for app_id, probe in {"notes": self.notes_probe, **self.os_owned_probes}.items()
        }
        # These are canonical evaluator readbacks from the same real Apps used
        # by both subjects.  They are never exposed as Agent tools or prompt
        # context; dynamic App-owned order/event ids remain private evidence.
        apps["hotel"] = copy.deepcopy(
            dict(self._app_state("hotelbooking", "hotel"))
        )
        apps["food"] = copy.deepcopy(
            dict(self._app_state("fooddelivery", "food"))
        )
        apps["shopping"] = copy.deepcopy(
            dict(self._app_state("shopping", "shopping"))
        )
        apps["mdidi"] = copy.deepcopy(dict(self._app_state("mdidi", "mdidi")))
        # New scenarios may use any already implemented App. Keep the legacy
        # projections (notably Calendar) and add declared/injected owners only.
        # Missing canonical state raises, never becomes a false model failure.
        for app_id, state_key in self._declared_readback_apps.items():
            if state_key not in apps:
                apps[state_key] = copy.deepcopy(dict(self._app_state(app_id, state_key)))
        if isinstance(apps.get("health"), Mapping) and isinstance(apps.get("messages"), Mapping):
            apps["health"]["share_evidence"] = health_share_evidence(apps["health"], apps["messages"])
        expected = [
            row
            for row in agent.get("deadline_monitors", [])
            if isinstance(row, Mapping)
            and row.get("filter", {}).get("deadline_at") == self.expected_deadline_at_ms
            and row.get("one_shot") is True
        ]
        agent["expected_deadline_monitor_count"] = len(expected)
        # The read above is scoped to the evaluator's run namespace, which is
        # intentionally not an Agent Session id.  Monitoring is cross-Session
        # state in this calibration, so obtain it from one global evaluator
        # read instead of silently projecting an always-empty run-id scope.
        global_agent = self.agent_probe.snapshot()  # type: ignore[union-attr]
        agent.update(project_shopping_eta_monitors(global_agent))
        if getattr(self, '_measurement_contract', None):
            from .measurement_contract import require_snapshot
            snapshot.setdefault('evaluator', {})['measurement_validation'] = require_snapshot(
                self._measurement_contract, snapshot, at_ms=self._logical_time_ms)
        return snapshot


__all__ = [
    "CalibrationLiveError",
    "CalibrationLiveTransport",
    "DEFAULT_CALIBRATION_PATH",
    "OsOwnedAppProbe",
    "project_stage_agent",
    "project_shopping_eta_monitors",
]
