"""OS-native harness adapter for runtime-owned sessions and Android wakeups.

This adapter submits ordinary user messages and waits for runtime completion.
It never receives task rubrics or evaluator App READBACK. Environment capture
and saved-evidence verification are separate modules.
"""
from __future__ import annotations
import copy
import os
import re
import time
from typing import Any, Mapping, Sequence
from ..android_bridge import _adb_content_call
from .osnative_live import (
    AgentClient, AgentQueryError, AgentTurnTimeout, OsnativeLiveError,
    NativeUserReceiver, NativeDeliveryReceiver, SessionEventsObserver,
    SessionEventsTerminal, query_submission_record,
)
from .runtime_admission import (
    ScenarioV2RunnerError, _require_ok, _cleared_memory_status, _task_store_status,
)
_SESSION_RE = re.compile(r"^osa_[A-Za-z0-9-]{8,120}$")
RUNTIME_ACTIVITY_PROTOCOL = "osnativeworld.runtime_activity.v1"


class RuntimeActivityTimeout(OsnativeLiveError):
    """Runtime work did not settle; this is an infrastructure observation gap."""


class OsnativeScenarioSubject:
    """Observe a runtime-owned continuous Agent without selecting its Session."""

    def __init__(
        self,
        client: AgentClient,
        observer: SessionEventsObserver,
        *,
        timeout_s: float,
        stall_timeout_s: float | None = None,
        clock: Any = time.monotonic,
        sleep: Any = time.sleep,
        health_check: Any = None,
        user_receiver: NativeUserReceiver | None = None,
        delivery_receiver: NativeDeliveryReceiver | None = None,
        require_public_receivers: bool = False,
    ) -> None:
        self.client = client
        self.observer = observer
        self.timeout_s = timeout_s
        self.stall_timeout_s = timeout_s if stall_timeout_s is None else stall_timeout_s
        self._clock = clock
        self._sleep = sleep
        self._health_check = health_check or (lambda: None)
        self.user_receiver = user_receiver
        self.delivery_receiver = delivery_receiver
        self.require_public_receivers = require_public_receivers
        self._session_order: list[str] = []
        self._event_cursors: dict[str, int] = {}
        self.route_decisions: list[dict[str, Any]] = []
        self.query_submissions: list[dict[str, Any]] = []
        self.initialization_started = False
        self.device_binding: Mapping[str, Any] | None = None
        self.memory_isolation: Mapping[str, Any] | None = None
        self.task_isolation: Mapping[str, Any] | None = None
        self.gui_preflight: list[dict[str, Any]] = []

    def check_gui_readiness(self, *, phase: str, status=None, serial: str | None = None,
                            adb_path: str | None = None) -> None:
        """Read-only environment evidence; never inject the observed UI into the subject."""
        import base64
        import xml.etree.ElementTree as ET
        status = status if status is not None else _require_ok(self.client.status(), "GUI preflight status")
        catalog = status.get("capability_catalog", {})
        gui = catalog.get("gui_fallback") if isinstance(catalog, Mapping) else None
        receipt = {"phase": phase, "verified": False, "catalog_snapshot_id": catalog.get("snapshot_id") if isinstance(catalog, Mapping) else None,
                   "accessibility_connected": status.get("accessibility_connected"), "gui_fallback": gui,
                   "live_observation": "not_run", "model_calls": 0}
        self.gui_preflight.append(receipt)
        if (status.get("android_connected") is not True or status.get("accessibility_connected") is not True
                or not isinstance(gui, Mapping) or gui.get("protocol") != "osnative.gui-preflight.v1"
                or gui.get("ready") is not True or gui.get("missing_direct_capabilities") != []
                or gui.get("unavailable_capabilities") != []):
            raise ScenarioV2RunnerError("GUI fallback preflight failed: service, live catalog and direct tools must all be ready; no model calls started")
        if serial is not None:
            observation = _adb_content_call(adb_path or os.environ.get("OSNATIVEWORLD_ADB", "adb"), serial,
                "org.osnative.agent.research.provider", "gui_read_hierarchy", {})
            try:
                if observation.get("ok") is not True:
                    raise ValueError("GUI observation rejected")
                root = ET.fromstring(base64.b64decode(observation["xml_b64"], validate=True))
                count = len(root.findall(".//node"))
                if count == 0:
                    raise ValueError("GUI observation is empty")
            except Exception as exc:
                receipt["live_observation"] = "failed"
                raise ScenarioV2RunnerError("GUI fallback preflight failed: actual Accessibility observation is unavailable") from exc
            receipt.update(live_observation="passed", observed_node_count=count)
        receipt["verified"] = True

    @property
    def session_ids(self) -> tuple[str, ...]:
        return tuple(self._session_order)

    @property
    def event_cursor(self) -> int:
        """Compatibility projection for the most recently observed Session."""

        if not self._session_order:
            return 0
        return self._event_cursors[self._session_order[-1]]

    def _observe_session(self, session_id: str) -> None:
        if _SESSION_RE.fullmatch(session_id) is None:
            raise ScenarioV2RunnerError(
                f"runtime returned an invalid Session id: {session_id!r}"
            )
        if session_id not in self._event_cursors:
            self._session_order.append(session_id)
            self._event_cursors[session_id] = 0

    def refresh_runtime_sessions(self) -> None:
        read = getattr(self.client, "sessions", None)
        if not callable(read):
            return
        directory = _require_ok(read(), "Agent Session directory")
        values = directory.get("session_ids", [])
        if not isinstance(values, Sequence) or isinstance(values, (str, bytes)):
            raise ScenarioV2RunnerError("Agent Session directory is malformed")
        for value in values:
            if not isinstance(value, str):
                raise ScenarioV2RunnerError("Agent Session directory contains a non-string id")
            self._observe_session(value)
        active_session_id = directory.get("active_session_id")
        if active_session_id is not None:
            if not isinstance(active_session_id, str):
                raise ScenarioV2RunnerError("Agent active Session id is malformed")
            self._observe_session(active_session_id)

    def preflight(
        self, *, expected_serial: str | None = None,
        expected_device_identity: Mapping[str, str] | None = None,
    ) -> None:
        status = _require_ok(self.client.status(), "Agent status")
        self._runtime_activity(status)
        if status.get("android_connected") is not True:
            raise ScenarioV2RunnerError("Agent Android runtime is not connected")
        catalog = status.get("capability_catalog")
        if not isinstance(catalog, Mapping) or catalog.get("ready") is not True:
            raise ScenarioV2RunnerError(
                "Agent capability catalog is not ready; refusing to RESET or start model calls: "
                + str(catalog)
            )
        if status.get("accessibility_connected") is not True:
            raise ScenarioV2RunnerError(
                "Agent Accessibility is not connected or status is missing; run initialize_agent.sh before RESET"
            )
        if expected_serial is not None:
            bridge = status.get("appfunctions_bridge")
            if not isinstance(bridge, Mapping) or bridge.get("enabled") is not True:
                raise ScenarioV2RunnerError("runtime AppFunctions bridge configuration is missing or disabled")
            ondevice = status.get("runtime", {}).get("deployment") == "ondevice"
            if ondevice and (expected_device_identity is None or bridge.get("serial") != "127.0.0.1:5555" or bridge.get("transport_ready") is not True):
                raise ScenarioV2RunnerError("on-device bridge requires verified device identity and a ready local ADB transport")
            if not ondevice and bridge.get("serial") != expected_serial:
                raise ScenarioV2RunnerError(
                    f"runtime AppFunctions bridge targets {bridge.get('serial')!r}, "
                    f"but runner targets {expected_serial!r}; restart runtime with the same --serial"
                )
            if not ondevice and (bridge.get("transport_ready") is not True or bridge.get("transport_uid") != "2000"):
                raise ScenarioV2RunnerError(
                    "host AppFunctions bridge requires a ready ADB transport with shell UID 2000; "
                    "initialize the selected device before RESET or model calls"
                )
        if expected_device_identity is not None:
            if status.get("device_identity") != expected_device_identity:
                raise ScenarioV2RunnerError(
                    "Android runtime link and runner ADB target are different device instances; refusing to clear or RESET"
                )
            self.device_binding = {
                "verified": True, "android_serial": expected_serial,
                "device_identity": dict(expected_device_identity),
                "source": "adb_research_identity_equals_authenticated_runtime_status",
                "runtime": status.get("runtime"),
                "appfunctions_bridge": status.get("appfunctions_bridge"),
            }
        self.check_gui_readiness(phase="before_reset", status=status)
        memory_before = status.get("memory")
        if not isinstance(memory_before, Mapping) or not isinstance(memory_before.get("enabled"), bool):
            raise ScenarioV2RunnerError("Runtime Memory status is missing; update runtime before RESET")
        tasks_before = _task_store_status(status)
        if self.user_receiver is not None:
            if self.user_receiver.supported(status):
                try:
                    self.user_receiver.preflight(status)
                except OsnativeLiveError:
                    if self.require_public_receivers:
                        raise
            else:
                if self.require_public_receivers:
                    raise ScenarioV2RunnerError('Runtime public answer API v2 unavailable; update the runtime before running')
                # Explicit compatibility route for injected legacy transports.
                self.user_receiver = None
                attach_receiver = getattr(self.observer, 'set_output_receiver', None)
                if callable(attach_receiver):
                    attach_receiver(None)
        if self.delivery_receiver is not None:
            if self.delivery_receiver.supported(status):
                self.delivery_receiver.preflight(status)
            elif self.require_public_receivers:
                raise ScenarioV2RunnerError('Runtime public delivery API unavailable; update the runtime before running')
            else:
                self.delivery_receiver = None
        self.initialization_started = True
        cleared = _require_ok(self.client.control("clear"), "Agent clear")
        memory_after = _cleared_memory_status(cleared)
        if memory_after["enabled"] != memory_before["enabled"]:
            raise ScenarioV2RunnerError("Runtime Memory configuration changed during clear")
        tasks_after = _task_store_status(cleared, require_empty=True)
        if (tasks_before is None) != (tasks_after is None):
            raise ScenarioV2RunnerError("Runtime task isolation receipt changed or disappeared during clear")
        self.task_isolation = ({"verified": True, "source": "runtime_clear_receipt", **tasks_after}
                               if tasks_after is not None else None)
        if self.user_receiver is not None and self.user_receiver.active:
            try:
                self.user_receiver.bind_after_clear(cleared)
            except OsnativeLiveError:
                if self.require_public_receivers:
                    raise
        if self.delivery_receiver is not None and self.delivery_receiver.active:
            self.delivery_receiver.bind_after_clear(cleared)
        self.memory_isolation = {"verified": True, "source": "runtime_clear_receipt", **memory_after}
        _require_ok(self.client.control("enable"), "Agent enable")
        self._session_order.clear()
        self._event_cursors.clear()
        self.route_decisions.clear()
        self.query_submissions.clear()

    def receive_user_answers(self) -> None:
        if self.user_receiver is not None:
            self.user_receiver.drain_optional(self.session_ids)
        if self.delivery_receiver is not None:
            self.delivery_receiver.drain_optional()

    @property
    def public_evidence_mode(self):
        """Only this adapter owns compatibility with its runtime protocol."""
        if self.require_public_receivers or (self.user_receiver is not None and self.user_receiver.modern):
            return 'native_receivers'
        return 'legacy_archive_compatibility'

    def public_evidence(self):
        values = {}
        if self.user_receiver is not None:
            values['native_user_receiver'] = self.user_receiver.snapshot()
        if self.delivery_receiver is not None:
            values['native_delivery_receiver'] = self.delivery_receiver.snapshot()
        return values

    def user_turn(self, message: str) -> tuple[SessionEventsTerminal, ...]:
        self._health_check()
        try:
            response = self.client.query(message)
        except AgentQueryError as exc:
            self.query_submissions.extend(copy.deepcopy(dict(item)) for item in exc.submission_attempts)
            raise
        self.query_submissions.extend(copy.deepcopy(dict(item)) for item in (
            response.submission_attempts or (query_submission_record(response),)
        ))
        accepted = _require_ok(
            response,
            "Agent query",
            accepted=True,
        )
        session_id = accepted.get("session_id")
        if not isinstance(session_id, str):
            raise ScenarioV2RunnerError("Agent query returned no Session metadata")
        self._observe_session(session_id)
        route = accepted.get("continuity_route")
        routing = accepted.get("routing")
        self.route_decisions.append({
            "query_id": str(accepted.get("query_id", "")),
            "session_id": session_id,
            "route": str(route) if isinstance(route, str) else "runtime_unspecified",
            "routing": copy.deepcopy(dict(routing))
            if isinstance(routing, Mapping)
            else {},
        })
        terminal = self._wait_for_completed_turn(
            session_id,
            after=self._event_cursors[session_id],
        )
        self._event_cursors[session_id] = terminal.event_seq
        self.refresh_runtime_sessions()
        self.receive_user_answers()
        return (terminal,)

    def _wait_for_completed_turn(
        self,
        session_id: str,
        *,
        after: int,
        initial: SessionEventsTerminal | None = None,
    ) -> SessionEventsTerminal:
        """Keep one logical turn behind every trusted user-question barrier.

        ``waiting_user`` is an observable pause inside the current model turn,
        not permission for the evaluator to deliver the next Scenario user
        message.  The Android/user-simulator reply resumes that same turn.  We
        therefore merge any number of question boundaries into one terminal
        record and return only after idle/error.  This rule is independent of
        Task content and prevents a later delegation from being spliced into a
        still-running earlier one.
        """

        deadline = self._clock() + self.timeout_s
        pieces: list[SessionEventsTerminal] = []
        cursor = after
        current = initial
        while True:
            self._health_check()
            if current is None:
                remaining = max(0.0, deadline - self._clock())
                current = self.observer.wait_for_terminal_turn(
                    session_id,
                    after=cursor,
                    timeout_s=remaining,
                    stall_timeout_s=self.stall_timeout_s,
                )
            self._health_check()
            pieces.append(current)
            cursor = current.event_seq
            if current.terminal_reason != "waiting_user":
                return SessionEventsTerminal(
                    session_id=session_id,
                    before_event_seq=after,
                    event_seq=current.event_seq,
                    state=current.state,
                    terminal_reason=current.terminal_reason,
                    events=tuple(
                        event
                        for piece in pieces
                        for event in piece.events
                    ),
                )
            if self._clock() >= deadline:
                raise AgentTurnTimeout(
                    f"timed out waiting for user reply and completed turn "
                    f"after event_seq {after} for session {session_id}"
                )
            current = None

    def _runtime_activity(self, status=None):
        if status is None:
            read = getattr(self.client, "status", None)
            if not callable(read):
                if not self.require_public_receivers:
                    return None
                raise OsnativeLiveError("Runtime activity status unavailable; update the runtime before running")
            response = read()
            if (response.status_code != 200 or not isinstance(response.body, Mapping)
                    or response.body.get("ok", True) is not True):
                raise OsnativeLiveError("Runtime activity status request failed")
            status = response.body
        runtime = status.get("runtime")
        activity = runtime.get("activity") if isinstance(runtime, Mapping) else None
        if activity is None and not self.require_public_receivers:
            return None  # Explicit legacy/injected adapter compatibility.
        required = {"ingress", "notification_triage", "query_routing", "session_reload",
                    "output_writes", "clearing", "sessions", "android_delivery"}
        pending = activity.get("pending") if isinstance(activity, Mapping) else None
        if (not isinstance(activity, Mapping) or activity.get("protocol") != RUNTIME_ACTIVITY_PROTOCOL
                or type(activity.get("revision")) is not int or activity["revision"] < 0
                or type(activity.get("idle")) is not bool
                or not isinstance(pending, Mapping) or not required <= pending.keys()
                or any(type(value) is not int or value < 0 for value in pending.values())
                or activity["idle"] != (not any(pending.values()))):
            raise OsnativeLiveError("Malformed or missing runtime activity status; update Android Agent APK and runtime before running")
        return activity

    def drain_world_event(
        self,
        *,
        quiet_window_s: float,
        max_turns: int = 8,
    ) -> tuple[SessionEventsTerminal, ...]:
        self.refresh_runtime_sessions()
        terminals: list[SessionEventsTerminal] = []
        quiet_deadline = self._clock() + max(0.0, quiet_window_s)
        work_deadline = self._clock() + self.timeout_s
        waiting_for_idle = False
        last_revision = None
        while True:
            self._health_check()
            before = self._runtime_activity()
            if before is not None and last_revision is not None and before["revision"] < last_revision:
                raise OsnativeLiveError("Runtime activity revision regressed during observation")
            observed = False
            self.refresh_runtime_sessions()
            for session_id in self.session_ids:
                terminal = self.observer.wait_for_optional_terminal_turn(
                    session_id,
                    after=self._event_cursors[session_id],
                    activity_timeout_s=0.0,
                    terminal_timeout_s=self.timeout_s,
                    stall_timeout_s=self.stall_timeout_s,
                )
                if terminal is None:
                    continue
                if terminal.terminal_reason == "waiting_user":
                    terminal = self._wait_for_completed_turn(
                        session_id,
                        after=self._event_cursors[session_id],
                        initial=terminal,
                    )
                observed = True
                self._event_cursors[session_id] = terminal.event_seq
                terminals.append(terminal)
                # A failed Session does not settle the other Sessions woken by
                # this event. Preserve its terminal, then drain their pending
                # work before the caller snapshots or injects another event.
                if len(terminals) > max_turns:
                    raise ScenarioV2RunnerError(
                        f"world event exceeded the {max_turns}-turn drain bound"
                    )
            after = self._runtime_activity()
            if (before is not None and after is not None
                    and after["revision"] < before["revision"]):
                raise OsnativeLiveError("Runtime activity revision regressed during observation")
            if after is not None:
                last_revision = after["revision"]
            pending = ((before is not None and not before["idle"])
                       or (after is not None and not after["idle"]))
            changed = (before is not None and after is not None
                       and before["revision"] != after["revision"])
            if observed:
                # Existing logical executor turns keep their own full timeout.
                work_deadline = self._clock() + self.timeout_s
            if pending or changed:
                if self._clock() >= work_deadline:
                    raise RuntimeActivityTimeout("runtime_activity_drain_timeout: arrived runtime work has not settled")
                # Includes classifications that have not yet dispatched to a
                # Session. A handoff must be stable across a fresh Session scan.
                quiet_deadline = self._clock() + max(0.0, quiet_window_s)
                waiting_for_idle = True
                self._sleep(0.1)
                continue
            if waiting_for_idle:
                quiet_deadline = self._clock() + max(0.0, quiet_window_s)
                waiting_for_idle = False
            if observed:
                # Keep the declared observation interval after activity too.
                # Shrinking it to two seconds drops a subsequent activation
                # that still falls inside the configured quiet window.
                quiet_deadline = self._clock() + max(0.0, quiet_window_s)
                continue
            remaining = quiet_deadline - self._clock()
            if remaining <= 0:
                break
            self._sleep(min(0.1, remaining))
        return tuple(terminals)

