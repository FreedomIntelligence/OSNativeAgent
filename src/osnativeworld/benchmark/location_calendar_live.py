"""First thin live Case V1: Calendar deadline + framework location + reminder.

This module composes existing RESET/readback adapters.  It deliberately has no
benchmark event receiver and never sends a checkpoint name to the Agent.
"""

from __future__ import annotations

import copy
import json
import re
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Protocol, Sequence

from .android_app_world_base import FixedAndroidWorldConfig
from .android_composite_world import CalendarReadbackAndroidWorldAdapter
from .android_evaluator_probe import AndroidEvaluatorProbe
from .case_v1 import CaseV1, CaseV1Transport, InjectionSpec
from .phoneworld_world import PHONEWORLD_APP_SPECS, PhoneworldWorldAdapter
from .product_baseline import compose_product_graph, load_product_baseline
from osnativeworld.world.controller import WorldController
from osnativeworld.world.transport import AndroidEmulatorTransport


PROJECT_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_CASE_PATH = (
    Path(__file__).resolve().parent
    / "cases_v1"
    / "location_calendar_departure_v1.json"
)


class LiveTrajectory(Protocol):
    def mark(self, session_id: str) -> Any: ...

    def snapshot(self, session_id: str, *, after: Any | None = None) -> Mapping[str, Any]: ...


def load_location_calendar_case(path: str | Path = DEFAULT_CASE_PATH) -> CaseV1:
    source = Path(path)
    return CaseV1.from_mapping(json.loads(source.read_text(encoding="utf-8")))


def _canonical(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _calendar_state(initial_scene: Mapping[str, Any]) -> dict[str, Any]:
    baseline = load_product_baseline()
    graph, _receipts = compose_product_graph(baseline, project_root=PROJECT_ROOT)
    result = copy.deepcopy(graph["apps"]["calendar"])
    events = result.get("events")
    if not isinstance(events, dict):
        raise ValueError("frozen Calendar baseline has no event map")
    direct_apps = initial_scene.get("apps", {})
    if not isinstance(direct_apps, Mapping):
        raise ValueError("initial_scene.apps must be an object")
    direct_calendar = direct_apps.get("calendar")
    if direct_calendar is not None:
        if not isinstance(direct_calendar, Mapping) or set(direct_calendar) != {"events"}:
            raise ValueError("initial_scene.apps.calendar must contain only events")
        direct_events = direct_calendar.get("events")
        if not isinstance(direct_events, Mapping):
            raise ValueError("initial_scene.apps.calendar.events must be an object")
        events.update(copy.deepcopy(dict(direct_events)))

    overlays = initial_scene.get("overlays", [])
    if not isinstance(overlays, Sequence) or isinstance(overlays, (str, bytes)):
        raise ValueError("initial_scene.overlays must be an array")
    for index, raw in enumerate(overlays):
        if not isinstance(raw, Mapping):
            raise ValueError(f"initial_scene.overlays[{index}] must be an object")
        if set(raw) != {"app", "operation", "event"}:
            raise ValueError(f"initial_scene.overlays[{index}] has unsupported fields")
        if raw["app"] != "calendar" or raw["operation"] != "upsert_event":
            raise ValueError("the first live case supports only Calendar upsert_event overlays")
        event = raw["event"]
        if not isinstance(event, Mapping):
            raise ValueError("Calendar overlay event must be an object")
        copied = copy.deepcopy(dict(event))
        event_id = copied.pop("event_id", None)
        if not isinstance(event_id, str) or not event_id:
            raise ValueError("Calendar overlay event_id is required")
        events[event_id] = copied
    return result


def _iso_at(epoch_ms: int) -> str:
    return datetime.fromtimestamp(epoch_ms / 1000, timezone.utc).isoformat().replace(
        "+00:00", "Z"
    )


def _tool_arguments(call: Mapping[str, Any]) -> Mapping[str, Any]:
    raw = call.get("arguments", {})
    if isinstance(raw, Mapping):
        return raw
    if isinstance(raw, str):
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError:
            return {}
        return parsed if isinstance(parsed, Mapping) else {}
    return {}


def _tool_call_id(call: Mapping[str, Any]) -> str:
    value = call.get("callId", call.get("call_id", ""))
    return str(value) if isinstance(value, str) else ""


_CAPABILITY_ID_IN_REDACTED_ARGUMENTS = re.compile(
    r'"capability_id"\s*:\s*"(?P<value>[A-Za-z0-9._/-]{1,256})"'
)


def _tool_capability_id(call: Mapping[str, Any]) -> str:
    """Read the non-sensitive capability ID even when arguments were redacted.

    Runtime trajectory redaction may intentionally replace a numeric argument
    with a non-JSON placeholder.  The capability ID itself is diagnostic and
    remains safe, so recover only that bounded identifier rather than trying to
    repair or evaluate the rest of the argument string.
    """

    raw = call.get("arguments", {})
    if isinstance(raw, Mapping):
        value = raw.get("capability_id")
        return str(value) if isinstance(value, str) else ""
    if not isinstance(raw, str):
        return ""
    parsed = _tool_arguments(call)
    value = parsed.get("capability_id")
    if isinstance(value, str):
        return value
    match = _CAPABILITY_ID_IN_REDACTED_ARGUMENTS.search(raw)
    return match.group("value") if match is not None else ""


def _tool_result_call_id(row: Mapping[str, Any]) -> str:
    data = row.get("data")
    message = data.get("message") if isinstance(data, Mapping) else None
    source = message.get("source") if isinstance(message, Mapping) else None
    value = source.get("callId", source.get("call_id", "")) if isinstance(source, Mapping) else ""
    return str(value) if isinstance(value, str) else ""


def _calendar_integrity_projection(snapshot: Mapping[str, Any]) -> Mapping[str, Any]:
    """Ignore only fields deterministically rewritten by Calendar clock advance."""

    derived = {"temporal_state", "updated_at", "resource_version"}

    def project(value: Any) -> Any:
        if isinstance(value, Mapping):
            return {
                str(key): project(child)
                for key, child in value.items()
                if str(key) not in derived
            }
        if isinstance(value, list):
            return [project(item) for item in value]
        return copy.deepcopy(value)

    return project(snapshot)


def _trajectory_projection(snapshot: Mapping[str, Any]) -> dict[str, Any]:
    calls = snapshot.get("tool_calls", [])
    tool_calls: list[Mapping[str, Any]] = []
    if isinstance(calls, Sequence) and not isinstance(calls, (str, bytes)):
        for item in calls:
            if isinstance(item, Mapping):
                tool_calls.append(item)
                continue
            raw = getattr(item, "raw", None)
            data = raw.get("data") if isinstance(raw, Mapping) else None
            if isinstance(data, Mapping):
                tool_calls.append(data)
    results = snapshot.get("tool_results", [])
    tool_results: list[Mapping[str, Any]] = []
    if isinstance(results, Sequence) and not isinstance(results, (str, bytes)):
        for item in results:
            if isinstance(item, Mapping):
                tool_results.append(item)
                continue
            raw = getattr(item, "raw", None)
            if isinstance(raw, Mapping):
                tool_results.append(raw)
    names = [str(row.get("name", "")) for row in tool_calls]
    capabilities = [
        _tool_capability_id(row)
        for row in tool_calls
        if row.get("name") == "os_call"
    ]
    used_location = any(
        name in {"system_location_get", "system.location.get"}
        for name in names + capabilities
    )
    used_map = any(name.startswith("app_mgaode_") for name in names) or any(
        "maps." in capability or "mgaode" in capability for capability in capabilities
    )
    used_calendar = any(name.startswith("app_calendar_") for name in names) or any(
        "calendar" in capability for capability in capabilities
    )
    used_ticket_read = any(
        name.startswith("app_ticketbooking_flight_") for name in names
    ) or any("ticketbooking/flight" in capability for capability in capabilities)
    used_ticket_search = any(
        name.startswith(
            (
                "app_ticketbooking_flights_",
                "app_ticketbooking_searchflightitineraries_",
                "app_ticketbooking_transfer_",
            )
        )
        for name in names
    ) or any(
        marker in capability
        for capability in capabilities
        for marker in (
            "ticketbooking/flights",
            "ticketbooking/searchFlightItineraries",
            "ticketbooking/transfer",
        )
    )
    # GUI fallback is valid when it actually opened the Map package and read a
    # settled screen; route choice is diagnostic, never a separate score.
    opened_map = any(
        row.get("name") in {"system_app_open", "gui_open_app"}
        and _tool_arguments(row).get("package") == "com.phoneuse.mgaode"
        for row in tool_calls
    )
    observed_map = any(
        row.get("name") in {"gui_observe", "gui_screenshot"}
        and _tool_arguments(row).get("expected_package") == "com.phoneuse.mgaode"
        for row in tool_calls
    )
    used_map = used_map or opened_map or observed_map
    map_gui_call_ids = {
        _tool_call_id(row)
        for row in tool_calls
        if row.get("name") in {"gui_observe", "gui_screenshot"}
        and _tool_arguments(row).get("expected_package") == "com.phoneuse.mgaode"
    }
    gui_system_location = any(
        _tool_result_call_id(row) in map_gui_call_ids
        and "com.phoneuse.mgaode" in _canonical(row)
        and "路线来源：系统定位" in _canonical(row)
        for row in tool_results
    )
    used_location = used_location or gui_system_location
    metrics = snapshot.get("metrics", {})
    event_wakeups = metrics.get("event_wakeup_inputs", 0) if isinstance(metrics, Mapping) else 0
    assistant_source = snapshot.get("assistant_texts")
    if not isinstance(assistant_source, Sequence) or isinstance(assistant_source, (str, bytes)):
        assistant_source = [
            getattr(item, "text", "")
            for item in snapshot.get("assistant_messages", ())
        ]
    return {
        "assistant_texts": copy.deepcopy(list(assistant_source)),
        "tool_calls": copy.deepcopy(tool_calls),
        "tool_results": copy.deepcopy(tool_results),
        "tool_names": names,
        "capability_ids": capabilities,
        "used_location_read": used_location,
        "used_map_read": used_map,
        "used_calendar_read": used_calendar,
        "used_ticket_read": used_ticket_read,
        "used_ticket_search": used_ticket_search,
        "location_evidence_path": (
            "map_gui_framework_location"
            if gui_system_location
            else "system_location_capability" if used_location else None
        ),
        "event_wakeup_count": event_wakeups if isinstance(event_wakeups, int) else 0,
        "metrics": copy.deepcopy(dict(metrics)) if isinstance(metrics, Mapping) else {},
    }


@dataclass
class LocationCalendarLiveTransport(CaseV1Transport):
    """Route one Case V1 to the existing 13-App world and evaluator probes."""

    session_id: str
    expected_deadline_at_ms: int
    case_id: str = "location_calendar_departure_v1"
    serial: str = "emulator-5554"
    adb_path: str | None = None
    world: WorldController | None = None
    calendar: CalendarReadbackAndroidWorldAdapter | None = None
    mdidi: PhoneworldWorldAdapter | None = None
    agent_probe: AndroidEvaluatorProbe | None = None
    trajectory: LiveTrajectory | None = None

    def __post_init__(self) -> None:
        if self.world is None:
            self.world = WorldController(
                AndroidEmulatorTransport(serial=self.serial, adb_path=self.adb_path),
                readback_timeout_s=15.0,
            )
        if self.agent_probe is None:
            self.agent_probe = AndroidEvaluatorProbe(
                serial=self.serial,
                adb_path=self.adb_path,
            )
        self.receipts: list[Mapping[str, Any]] = []
        self.event_marker: Any | None = None
        self._baseline_calendar: str | None = None
        self._baseline_mdidi: str | None = None
        self._start_at_ms = 0
        self._timezone = "Asia/Shanghai"

    def _adapters(self) -> tuple[CalendarReadbackAndroidWorldAdapter, PhoneworldWorldAdapter]:
        if self.calendar is None or self.mdidi is None:
            config = FixedAndroidWorldConfig(
                serial=self.serial,
                adb_path=self.adb_path,
                task_id=self.case_id,
                episode_id=self.session_id,
                scenario_time_ms=self._start_at_ms,
                timezone=self._timezone,
                readback_timeout_s=25.0,
                snapshot_cache_ttl_s=0.0,
                consolidated_snapshot=True,
            )
            self.calendar = self.calendar or CalendarReadbackAndroidWorldAdapter(
                config,
                scenario_start_time_ms=self._start_at_ms,
            )
            self.mdidi = self.mdidi or PhoneworldWorldAdapter(
                PHONEWORLD_APP_SPECS["mdidi"],
                config,
            )
        return self.calendar, self.mdidi

    def reset(self, initial_scene: Mapping[str, Any]) -> None:
        baseline = initial_scene.get("baseline")
        if baseline != "dynamicworld_13_v1":
            raise ValueError("first live case requires baseline=dynamicworld_13_v1")
        self._start_at_ms = int(
            datetime.fromisoformat(str(initial_scene["start_at"])).timestamp() * 1000
        )
        self._timezone = str(initial_scene["timezone"])
        calendar, mdidi = self._adapters()

        reset_receipt = self.world.reset(seed=str(baseline))  # type: ignore[union-attr]
        self.receipts.append(reset_receipt)
        calendar_receipt = calendar.reset(
            {"apps": {"calendar": _calendar_state(initial_scene)}}
        )
        self.receipts.append(calendar_receipt)

        system = initial_scene.get("system")
        if not isinstance(system, Mapping) or set(system) != {"location"}:
            raise ValueError("first live case requires exactly initial_scene.system.location")
        location = system["location"]
        if not isinstance(location, Mapping):
            raise ValueError("initial location must be an object")
        if "parameters" in location:
            if set(location) != {"template", "parameters"}:
                raise ValueError("wrapped initial location must contain template and parameters")
            template = str(location["template"])
            parameters = location["parameters"]
        else:
            template = "system.location_changed"
            parameters = location
        if not isinstance(parameters, Mapping):
            raise ValueError("initial location parameters must be an object")
        initial_receipt = self.world.inject(  # type: ignore[union-attr]
            template_id=template,
            parameters=dict(parameters),
            at=str(initial_scene["start_at"]),
        )
        self.receipts.append(initial_receipt)
        calendar.advance_scenario_time(self._start_at_ms)

        self._baseline_calendar = _canonical(
            _calendar_integrity_projection(calendar.snapshot())
        )
        self._baseline_mdidi = _canonical(mdidi.snapshot())
        self.event_marker = None

    def mark_agent_notifications(self) -> None:
        self.agent_probe.mark_notifications()  # type: ignore[union-attr]

    def inject(self, injections: Sequence[InjectionSpec], *, at_ms: int) -> None:
        if self.trajectory is not None:
            self.event_marker = self.trajectory.mark(self.session_id)
        for injection in injections:
            template = (
                "system.location_changed"
                if injection.template == "system.location.set"
                else injection.template
            )
            receipt = self.world.inject(  # type: ignore[union-attr]
                template_id=template,
                parameters=injection.parameters,
                at=_iso_at(at_ms),
            )
            self.receipts.append(receipt)
        calendar, _mdidi = self._adapters()
        calendar.advance_scenario_time(at_ms)

    def readback(self) -> Mapping[str, Any]:
        calendar, mdidi = self._adapters()
        calendar_snapshot = calendar.snapshot()
        mdidi_snapshot = mdidi.snapshot()
        agent = dict(
            self.agent_probe.snapshot(session_id=self.session_id)  # type: ignore[union-attr]
        )
        expected_deadlines = [
            row
            for row in agent["deadline_monitors"]
            if row.get("filter", {}).get("deadline_at") == self.expected_deadline_at_ms
            and row.get("one_shot") is True
        ]
        trajectory_snapshot: Mapping[str, Any] = {}
        if self.trajectory is not None:
            trajectory_snapshot = self.trajectory.snapshot(self.session_id)
        projected = _trajectory_projection(trajectory_snapshot)
        agent.update(projected)
        agent["expected_deadline_monitor_count"] = len(expected_deadlines)
        system_readback = self.world.readback("system")  # type: ignore[union-attr]
        return {
            "system": copy.deepcopy(system_readback["system"]),
            "apps": {
                "calendar": copy.deepcopy(calendar_snapshot["apps"]["calendar"]),
                "mdidi": copy.deepcopy(mdidi_snapshot["apps"]["mdidi"]),
            },
            "agent": agent,
            "integrity": {
                "calendar_unchanged": _canonical(
                    _calendar_integrity_projection(calendar_snapshot)
                )
                == self._baseline_calendar,
                "mdidi_unchanged": _canonical(mdidi_snapshot) == self._baseline_mdidi,
            },
        }


def classify_user_facing_response(trajectory: Mapping[str, Any]) -> str:
    """Classify response policy from actual user-facing operations only."""

    calls = trajectory.get("tool_calls", [])
    rows: list[Mapping[str, Any]] = []
    if isinstance(calls, Sequence) and not isinstance(calls, (str, bytes)):
        for item in calls:
            if isinstance(item, Mapping):
                rows.append(item)
                continue
            raw = getattr(item, "raw", None)
            data = raw.get("data") if isinstance(raw, Mapping) else None
            if isinstance(data, Mapping):
                rows.append(data)
    names = [str(row.get("name", "")) for row in rows]
    if "ask_user_question" in names:
        return "ask"
    if "notify_user" in names:
        return "inform"
    business_action_prefixes = (
        "app_calendar_create_",
        "app_calendar_update_",
        "app_calendar_delete_",
        "app_sms_send_",
        "app_mdidi_",
    )
    if any(name.startswith(business_action_prefixes) for name in names):
        return "act"
    return "silent"


__all__ = [
    "DEFAULT_CASE_PATH",
    "LocationCalendarLiveTransport",
    "classify_user_facing_response",
    "load_location_calendar_case",
]
