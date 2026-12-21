"""Shared benchmark GUI records and public phone catalog; no subject controller."""
from __future__ import annotations
import copy
import hashlib
import json
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping
from osnativeworld.android_app_registry import AndroidAppIdentity, AndroidAppRegistry
from .world_catalog import MobileWorldCatalog

_TICKET_PACKAGE = "com.dynamicworld.ticketbooking"
_CALENDAR_PACKAGE = "com.dynamicworld.calendar"
_NOTES_PACKAGE = "org.osnative.notes"

class GuiPlatformError(RuntimeError):
    pass

def frozen_phone_app_identities(
    registry: AndroidAppRegistry | None = None,
) -> tuple[AndroidAppIdentity, ...]:
    """Return the task-invariant launcher roster for the frozen phone profile."""

    active_registry = registry or AndroidAppRegistry.from_catalog()
    catalog = MobileWorldCatalog.load()
    roster = catalog.raw.get("phone_roster", {})
    if not isinstance(roster, Mapping) or roster.get("profile") != "osnative-18":
        raise GuiPlatformError("catalog has no frozen osnative-18 phone roster")
    raw_ids = [
        *roster.get("product_apps", []),
        *roster.get("system_apps", []),
    ]
    if (
        len(raw_ids) != 18
        or len(set(raw_ids)) != 18
        or any(not isinstance(item, str) for item in raw_ids)
    ):
        raise GuiPlatformError("frozen phone roster must contain 18 unique Apps")
    identities = []
    for app_id in raw_ids:
        resolution = active_registry.resolve(app_id=app_id)
        identity = resolution.identity
        if identity is None or not identity.public_execution:
            raise GuiPlatformError(f"phone roster App is not public: {app_id}")
        identities.append(identity)
    return tuple(identities)


class GuiTrace:
    """Append-only, stage-sliceable trajectory for one GUI Scenario."""

    def __init__(self, run_dir: str | Path) -> None:
        self.run_dir = Path(run_dir).resolve()
        self.run_dir.mkdir(parents=True, exist_ok=False)
        self.path = self.run_dir / "trajectory.jsonl"
        self.records: list[dict[str, Any]] = []
        self.started_monotonic = time.monotonic()

    def record(self, event_type: str, **data: Any) -> Mapping[str, Any]:
        if event_type == 'observation' and data.get('screenshot_path') and data.get('screenshot_sha256'):
            image = Path(data['screenshot_path']).read_bytes()
            digest = hashlib.sha256(image).hexdigest()
            if digest != data['screenshot_sha256']:
                raise ValueError('GUI observation screenshot digest mismatch')
            directory = self.run_dir / 'images'
            directory.mkdir(exist_ok=True)
            destination = directory / digest
            if destination.exists() and destination.read_bytes() != image:
                raise ValueError('conflicting archived GUI image')
            if not destination.exists():
                destination.write_bytes(image)
            data['image_archive_path'] = str(destination.resolve())
        record = {
            "seq": len(self.records) + 1,
            "recorded_at_ms": int(time.time() * 1_000),
            "event_type": str(event_type),
            "data": copy.deepcopy(data),
        }
        self.records.append(record)
        with self.path.open("a", encoding="utf-8") as handle:
            handle.write(
                json.dumps(record, ensure_ascii=False, sort_keys=True) + "\n"
            )
        return record

    def mark(self) -> int:
        return len(self.records)

    def snapshot(self, after: int | None = None) -> Mapping[str, Any]:
        start = 0 if after is None else max(0, int(after))
        return {"records": copy.deepcopy(self.records[start:])}


@dataclass(frozen=True)
class GuiActivationResult:
    activation_id: str
    kind: str
    status: str
    steps: int
    terminal_reason: str
    error: str | None = None


def _records(snapshot: Mapping[str, Any]) -> list[Mapping[str, Any]]:
    values = snapshot.get("records", [])
    return [item for item in values if isinstance(item, Mapping)]


def project_gui_stage(snapshot: Mapping[str, Any]) -> dict[str, Any]:
    """Project public GUI actions into the same semantic evidence fields."""

    from .notification_evidence import trace_delivery_evidence

    records = _records(snapshot)
    deliveries: list[str] = []
    package_names: set[str] = set()
    visible_texts: list[str] = []
    actions: list[Mapping[str, Any]] = []
    goal_statuses: list[str] = []
    personal_data_tools: list[str] = []
    for record in records:
        event_type = record.get("event_type")
        data = record.get("data", {})
        if not isinstance(data, Mapping):
            continue
        if event_type == "delivery":
            text = str(data.get("text", "")).strip()
            if text:
                deliveries.append(text)
        elif event_type == "observation":
            package_names.update(
                str(item) for item in data.get("package_names", []) if str(item)
            )
            visible_texts.extend(
                str(item) for item in data.get("visible_texts", []) if str(item)
            )
        elif event_type == "gui_action":
            action = data.get("action")
            if isinstance(action, Mapping):
                actions.append(action)
        elif event_type == "personal_data_tool":
            arguments = data.get("arguments")
            if isinstance(arguments, Mapping):
                tool_name = str(arguments.get("tool_name", ""))
                if tool_name:
                    personal_data_tools.append(tool_name)
        elif event_type == "policy_step":
            action = data.get("action")
            if isinstance(action, Mapping) and action.get("action_type") == "status":
                goal_statuses.append(str(action.get("goal_status", "")))
    rendered = "\n".join(visible_texts).casefold()
    ticket_observed = _TICKET_PACKAGE in package_names
    calendar_observed = _CALENDAR_PACKAGE in package_names
    note_actions = [
        item
        for item in actions
        if item.get("action_type") in {"input_text", "click"}
    ]
    return {
        "delivery_count": len(deliveries),
        "user_delivery_evidence": trace_delivery_evidence(snapshot),
        "delivery_texts": deliveries,
        "notify_count": len(deliveries),
        "notify_texts": deliveries,
        "question_count": sum(
            record.get("event_type") == "question" for record in records
        ),
        "accepted": bool(goal_statuses) and goal_statuses[-1] == "complete",
        "tool_call_count": len(personal_data_tools),
        "tool_names": personal_data_tools,
        "device_tool_names": [],
        "gui_action_count": len(actions),
        "gui_action_types": [str(item.get("action_type", "")) for item in actions],
        "observed_packages": sorted(package_names),
        "used_note_create": _NOTES_PACKAGE in package_names and len(note_actions) >= 2,
        "used_ticket_read": ticket_observed,
        "used_ticket_search": ticket_observed
        and "ha222" in rendered
        and "ha220" in rendered,
        "used_calendar_read": calendar_observed,
        "used_location_read": False,
        "used_monitor_register": False,
        "used_monitor_remove": False,
    }

