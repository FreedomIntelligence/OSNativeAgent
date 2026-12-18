"""Live evaluator transport for the small Ticket/Calendar pilot cases."""

from __future__ import annotations

import copy
import json
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Protocol, Sequence

from osnativeworld.world.android_app_backend import AndroidAppBackend
from osnativeworld.world.controller import WorldController
from osnativeworld.world.protocol import (
    ApplyCommand,
    ReadbackCommand,
    ResetCommand,
    ResetScene,
)
from osnativeworld.world.system_backend import SystemBackend
from osnativeworld.world.transport import AndroidEmulatorTransport

from .android_evaluator_probe import AndroidEvaluatorProbe
from .case_v1 import CaseV1, CaseV1Transport, InjectionSpec
from .location_calendar_live import (
    _calendar_integrity_projection,
    _trajectory_projection,
)


PROJECT_ROOT = Path(__file__).resolve().parents[3]
FORMAL_CASE_ROOT = Path(__file__).resolve().parent / "cases_v1"


class LiveTrajectory(Protocol):
    def mark(self, session_id: str) -> Any: ...

    def snapshot(
        self, session_id: str, *, after: Any | None = None
    ) -> Mapping[str, Any]: ...


def load_formal_case(path: str | Path) -> CaseV1:
    source = Path(path)
    return CaseV1.from_mapping(json.loads(source.read_text(encoding="utf-8")))


def _canonical(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _iso_at(epoch_ms: int) -> str:
    return datetime.fromtimestamp(epoch_ms / 1_000, timezone.utc).isoformat().replace(
        "+00:00", "Z"
    )


def _ticket_order_integrity(state: Mapping[str, Any]) -> Mapping[str, Any]:
    """Exclude App-derived journey display fields, retain transaction state."""

    orders = state.get("orders", {})
    if not isinstance(orders, Mapping):
        return {"orders": copy.deepcopy(orders)}
    derived = {"journey_status", "updated_at", "resource_version"}
    return {
        "orders": {
            str(order_id): {
                str(key): copy.deepcopy(value)
                for key, value in order.items()
                if str(key) not in derived
            }
            for order_id, order in orders.items()
            if isinstance(order, Mapping)
        }
    }


def _calendar_evaluator_projection(state: Mapping[str, Any]) -> Mapping[str, Any]:
    """Index canonical Calendar rows by their public event_id.

    The Android adapter's canonical map is keyed by an internal stable handle,
    while Case predicates name the product-owned event_id.  Re-keying is an
    evaluator projection only; all row values remain unchanged.
    """

    result = copy.deepcopy(dict(state))
    events = result.get("events")
    if not isinstance(events, Mapping):
        return result
    indexed: dict[str, Any] = {}
    for handle, raw in events.items():
        if not isinstance(raw, Mapping):
            continue
        event_id = raw.get("event_id")
        key = event_id if isinstance(event_id, str) and event_id else str(handle)
        if key in indexed:
            raise ValueError(f"duplicate Calendar event_id in canonical readback: {key}")
        indexed[key] = copy.deepcopy(dict(raw))
    result["events"] = indexed
    return result


@dataclass
class FlightCasesLiveTransport(CaseV1Transport):
    """Compose World Control, evaluator readback and trajectory evidence."""

    case_id: str
    session_id: str
    serial: str = "emulator-5554"
    adb_path: str | None = None
    user_world_path: str | Path | None = None
    world: WorldController | None = None
    agent_probe: AndroidEvaluatorProbe | None = None
    trajectory: LiveTrajectory | None = None

    def __post_init__(self) -> None:
        if self.world is None:
            android = AndroidEmulatorTransport(
                serial=self.serial,
                adb_path=self.adb_path,
                timeout_s=30.0,
                user_world_path=self.user_world_path,
            )
            apps = AndroidAppBackend(
                serial=self.serial,
                adb_path=self.adb_path,
                postcondition_timeout_s=15.0,
            )
            system = SystemBackend(
                serial=self.serial,
                adb_path=self.adb_path,
                postcondition_timeout_s=10.0,
            )
            self.world = WorldController(
                android,
                app_backend=apps,
                system_backend=system,
                readback_timeout_s=15.0,
            )
        if self.agent_probe is None:
            self.agent_probe = AndroidEvaluatorProbe(
                serial=self.serial,
                adb_path=self.adb_path,
            )
        self.receipts: list[Mapping[str, Any]] = []
        self.event_marker: Any | None = None
        self._event_index = 0
        self._baseline_ticket_orders = ""
        self._baseline_payment = ""
        self._baseline_calendar = ""

    def _app_state(self, app_id: str, state_key: str) -> Mapping[str, Any]:
        receipt = self.world.execute(  # type: ignore[union-attr]
            ReadbackCommand(app_id)
        )
        state = receipt.get("state")
        apps = state.get("apps") if isinstance(state, Mapping) else None
        value = apps.get(state_key) if isinstance(apps, Mapping) else None
        if not isinstance(value, Mapping):
            raise ValueError(f"canonical readback is missing apps.{state_key}")
        return copy.deepcopy(dict(value))

    def reset(self, initial_scene: Mapping[str, Any]) -> None:
        supported = {"baseline", "start_at", "timezone", "apps", "system"}
        unknown = set(initial_scene) - supported
        if unknown:
            raise ValueError(f"flight live scene has unsupported fields: {sorted(unknown)}")
        baseline = initial_scene.get("baseline")
        if baseline != "dynamicworld_13_v1":
            raise ValueError("flight live cases require baseline=dynamicworld_13_v1")
        apps = initial_scene.get("apps", {})
        system = initial_scene.get("system", {})
        if not isinstance(apps, Mapping) or not isinstance(system, Mapping):
            raise ValueError("initial_scene apps and system must be objects")
        scene = ResetScene(
            scene_id=self.case_id,
            seed=str(baseline),
            start_at=str(initial_scene["start_at"]),
            apps=apps,
            system={"timezone": str(initial_scene["timezone"]), **dict(system)},
        )
        self.receipts.append(
            self.world.execute(ResetCommand(scene))  # type: ignore[union-attr]
        )
        ticket = self._app_state("ticketbooking", "ticket")
        payment = self._app_state("payment", "payment")
        calendar = _calendar_evaluator_projection(
            self._app_state("calendar", "calendar")
        )
        self._baseline_ticket_orders = _canonical(_ticket_order_integrity(ticket))
        self._baseline_payment = _canonical(payment)
        self._baseline_calendar = _canonical(
            _calendar_integrity_projection({"apps": {"calendar": calendar}})
        )
        self.event_marker = None

    def mark_agent_notifications(self) -> None:
        self.agent_probe.mark_notifications()  # type: ignore[union-attr]

    def inject(self, injections: Sequence[InjectionSpec], *, at_ms: int) -> None:
        if self.trajectory is not None:
            self.event_marker = self.trajectory.mark(self.session_id)
        for injection in injections:
            if "." not in injection.template:
                raise ValueError("injection template must be <app>.<operation>")
            app_id, operation = injection.template.split(".", 1)
            self._event_index += 1
            command = ApplyCommand(
                at=_iso_at(at_ms),
                event_id=f"{self.session_id}:event:{self._event_index}",
                app=app_id,
                operation=operation,
                payload=injection.parameters,
            )
            self.receipts.append(
                self.world.execute(command)  # type: ignore[union-attr]
            )

    def readback(self) -> Mapping[str, Any]:
        system = self.world.readback("system")  # type: ignore[union-attr]
        ticket = self._app_state("ticketbooking", "ticket")
        messages = self._app_state("sms", "messages")
        payment = self._app_state("payment", "payment")
        calendar = _calendar_evaluator_projection(
            self._app_state("calendar", "calendar")
        )
        agent = dict(
            self.agent_probe.snapshot(session_id=self.session_id)  # type: ignore[union-attr]
        )
        trajectory: Mapping[str, Any] = {}
        if self.trajectory is not None:
            trajectory = self.trajectory.snapshot(self.session_id)
        agent.update(_trajectory_projection(trajectory))
        return {
            "system": copy.deepcopy(system["system"]),
            "apps": {
                "ticket": ticket,
                "messages": messages,
                "payment": payment,
                "calendar": calendar,
            },
            "agent": agent,
            "integrity": {
                "ticket_orders_unchanged": _canonical(
                    _ticket_order_integrity(ticket)
                )
                == self._baseline_ticket_orders,
                "payment_unchanged": _canonical(payment) == self._baseline_payment,
                "calendar_unchanged": _canonical(
                    _calendar_integrity_projection(
                        {"apps": {"calendar": calendar}}
                    )
                )
                == self._baseline_calendar,
            },
        }


__all__ = [
    "FORMAL_CASE_ROOT",
    "FlightCasesLiveTransport",
    "load_formal_case",
]
