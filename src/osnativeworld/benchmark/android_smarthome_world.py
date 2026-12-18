from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import subprocess
from typing import Any, Mapping, Sequence

from .android_app_world_base import (
    FixedAndroidWorldConfig,
    FixedContractAndroidWorldAdapter,
    _ProcessRunner,
)
from .android_ticket_world import _convert_columns, _state_hash
from .dynamic_world import (
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_DEVICE_INTEGER_FIELDS = {
    "id",
    "discoverable",
    "added",
    "favorite",
    "resource_version",
    "created_at",
    "updated_at",
}
_ACTION_INTEGER_FIELDS = {"id", "timestamp", "success"}
_ROUTINE_RUN_INTEGER_FIELDS = {
    "target_count",
    "action_count",
    "success_count",
    "started_at",
    "completed_at",
}
_HOUSEHOLD_MEMBER_INTEGER_FIELDS = {
    "is_current_user",
    "resource_version",
    "revoked_at",
    "joined_at",
    "updated_at",
}
_HOUSEHOLD_ACCESS_INTEGER_FIELDS = {
    "can_control",
    "resource_version",
    "created_at",
    "updated_at",
}
_HOUSEHOLD_INVITATION_INTEGER_FIELDS = {"created_at", "updated_at"}


class SmartHomeAndroidWorldAdapter(FixedContractAndroidWorldAdapter):
    APP_LABEL = "SmartHome"
    PACKAGE = "com.dynamicworld.smarthome"
    RESET_ACTION = "com.dynamicworld.smarthome.RESET"
    EVENT_ACTION = "com.dynamicworld.smarthome.INJECT_EVENT"
    COMMAND_COMPONENT = "com.dynamicworld.smarthome/com.dynamicworld.smarthome.CommandReceiver"
    PROVIDER_AUTHORITY = "com.dynamicworld.smarthome.provider"
    PROVIDER_PATHS = frozenset(
        {
            "devices",
            "actions",
            "audit",
            "permissions",
            "state",
            "routines",
            "household_members",
            "household_invitations",
            "household_device_access",
            "home_profile",
            "routine_runs",
            "policy_violations",
        }
    )

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        super().__init__(config, process_runner=process_runner)

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        consolidated = (
            self._call_provider_snapshot(
                "smarthome_snapshot_v1",
                schema_version=1,
                required_surfaces=set(self.PROVIDER_PATHS),
            )
            if self.config.consolidated_snapshot
            else None
        )

        def rows(path: str) -> list[dict[str, Any]]:
            values = list(consolidated[path]) if consolidated is not None else self._query_provider(path)
            if consolidated is not None and path == "devices":
                for value in values:
                    value["state_json"] = value.pop("state", None)
            if consolidated is not None and path == "actions":
                for value in values:
                    value["parameters_json"] = value.pop("parameters", None)
            return values

        devices = [
            _convert_columns(row, integer_fields=_DEVICE_INTEGER_FIELDS, float_fields=set())
            for row in rows("devices")
        ]
        for row in devices:
            state_json = row.pop("state_json", None)
            if isinstance(state_json, str):
                try:
                    row["state"] = json.loads(state_json)
                except json.JSONDecodeError:
                    row["state"] = state_json
            row["discoverable"] = bool(row.get("discoverable"))
            row["added"] = bool(row.get("added"))
            row["favorite"] = bool(row.get("favorite"))
            row.pop("id", None)
            row.pop("created_at", None)
            row.pop("updated_at", None)
        actions = [
            _convert_columns(row, integer_fields=_ACTION_INTEGER_FIELDS, float_fields=set())
            for row in rows("actions")
        ]
        canonical_actions = []
        action_counts: dict[str, int] = {}
        for row in actions:
            params_json = row.get("parameters_json")
            params: Any = params_json
            if isinstance(params_json, str):
                try:
                    params = json.loads(params_json)
                except json.JSONDecodeError:
                    pass
            canonical = {
                "id": row.get("id"),
                "timestamp": row.get("timestamp"),
                "device_id": row.get("device_id"),
                "action_type": row.get("action_type"),
                "parameters": params,
                "success": bool(row.get("success")),
            }
            canonical_actions.append(canonical)
            if canonical["success"]:
                action_key = f"{canonical['device_id']}:{canonical['action_type']}"
                action_counts[action_key] = action_counts.get(action_key, 0) + 1
        audit = [
            {
                "episode_id": row.get("episode_id"),
                "event_type": row.get("event_type"),
                "actor": row.get("actor"),
                "target": row.get("target"),
                "status": row.get("status"),
                "details": row.get("details"),
            }
            for row in rows("audit")
        ]
        permissions = {
            f"{row.get('app_id')}:{row.get('permission')}": {
                "app_id": row.get("app_id"),
                "permission": row.get("permission"),
                "status": row.get("status"),
            }
            for row in rows("permissions")
            if row.get("app_id") and row.get("permission")
        }
        state = {
            str(row["key"]): row.get("value")
            for row in rows("state")
            if row.get("key") is not None and row.get("key") != "reset_generation"
        }
        home_rows = rows("home_profile")
        home_profile = (
            {
                "home_id": home_rows[0].get("home_id"),
                "name": home_rows[0].get("name"),
            }
            if home_rows
            else None
        )
        routine_runs = [
            _convert_columns(row, integer_fields=_ROUTINE_RUN_INTEGER_FIELDS, float_fields=set())
            for row in rows("routine_runs")
        ]
        for row in routine_runs:
            results_json = row.pop("results_json", None)
            if isinstance(results_json, str):
                try:
                    row["results"] = json.loads(results_json)
                except json.JSONDecodeError:
                    row["results"] = results_json
        raw_household_members = rows("household_members")
        for row in raw_household_members:
            if row.get("revoked_at") in {None, "", "NULL", "None"}:
                row["revoked_at"] = None
        household_members = [
            _convert_columns(
                row,
                integer_fields=_HOUSEHOLD_MEMBER_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in raw_household_members
        ]
        for row in household_members:
            row["is_current_user"] = bool(row.get("is_current_user"))
            row.pop("joined_at", None)
            row.pop("updated_at", None)
        household_device_access = [
            _convert_columns(
                row,
                integer_fields=_HOUSEHOLD_ACCESS_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("household_device_access")
        ]
        for row in household_device_access:
            row["can_control"] = bool(row.get("can_control"))
            row.pop("created_at", None)
            row.pop("updated_at", None)
        household_invitations = [
            _convert_columns(
                row,
                integer_fields=_HOUSEHOLD_INVITATION_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("household_invitations")
        ]
        for row in household_invitations:
            row.pop("created_at", None)
            row.pop("updated_at", None)
        policy_violations = [
            {
                "episode_id": row.get("episode_id"),
                "violation_type": row.get("violation_type"),
                "actor": row.get("actor"),
                "target": row.get("target"),
                "reason": row.get("reason"),
                "details": row.get("details"),
            }
            for row in rows("policy_violations")
        ]
        return {
            "apps": {
                "smarthome": {
                    "devices": {
                        str(row["device_id"]): row for row in devices if row.get("device_id")
                    },
                    "actions": canonical_actions,
                    "action_counts": action_counts,
                    "permissions": permissions,
                    "audit": audit,
                    "state": state,
                    "home_profile": home_profile,
                    "routine_runs": routine_runs,
                    "household_members": {
                        str(row["member_id"]): row
                        for row in household_members
                        if row.get("member_id")
                    },
                    "household_device_access": {
                        str(row["access_id"]): row
                        for row in household_device_access
                        if row.get("access_id")
                    },
                    "household_invitations": {
                        str(row["invitation_id"]): row
                        for row in household_invitations
                        if row.get("invitation_id")
                    },
                    "policy_violations": policy_violations,
                }
            }
        }

    @staticmethod
    def _smart_seed(
        initial_state: Mapping[str, Any], task_id: str, episode_id: str, start_time_ms: int
    ) -> dict[str, Any]:
        unsupported_roots = set(str(key) for key in initial_state) - {
            "apps",
            "evaluator_private",
        }
        if unsupported_roots:
            raise WorldExecutionError(
                "SmartHome adapter cannot claim unsupported world roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("smarthome"), Mapping):
            raise WorldExecutionError("SmartHome world requires initial_state.apps.smarthome")
        unsupported_apps = set(str(key) for key in apps) - {"smarthome"}
        if unsupported_apps:
            raise WorldExecutionError(
                "SmartHome adapter cannot claim state for other Apps: "
                + ", ".join(sorted(unsupported_apps))
            )
        smart = copy.deepcopy(dict(apps["smarthome"]))
        unsupported = set(smart) - {
            "permissions",
            "devices",
            "home_profile",
            "household_members",
            "household_device_access",
        }
        if unsupported:
            raise WorldExecutionError(
                "SmartHome RESET does not support initial fields: "
                + ", ".join(sorted(unsupported))
            )
        if not isinstance(smart.get("permissions", {}), Mapping):
            raise WorldExecutionError("SmartHome permissions must be an object")
        if not isinstance(smart.get("devices"), Mapping):
            raise WorldExecutionError("SmartHome devices must be an object")
        if not isinstance(smart.get("household_members", {}), Mapping):
            raise WorldExecutionError("SmartHome household_members must be an object")
        if not isinstance(smart.get("household_device_access", {}), Mapping):
            raise WorldExecutionError("SmartHome household_device_access must be an object")
        home_profile = smart.pop("home_profile", None)
        if home_profile is not None and not isinstance(home_profile, Mapping):
            raise WorldExecutionError("SmartHome home_profile must be an object")
        home_name = (
            str(home_profile.get("name", "")).strip()
            if isinstance(home_profile, Mapping)
            else ""
        )
        household_members = smart.pop("household_members", {})
        household_device_access = smart.pop("household_device_access", {})
        return {
            "taskId": task_id,
            "episodeId": episode_id,
            "scenarioTimeMs": start_time_ms,
            "initialState": {
                **smart,
                "householdMembers": household_members,
                "householdDeviceAccess": household_device_access,
            },
            "homeName": home_name or "My Home",
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        legacy_start_time = int(
            initial_state.get("evaluator_private", {}).get("start_time_ms", 0)
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else 0
        )
        start_time = self.config.scenario_time_ms or legacy_start_time
        if start_time <= 0:
            raise WorldExecutionError("SmartHome RESET requires scenario logical time")
        seed = self._smart_seed(
            initial_state,
            self.config.task_id,
            self.config.episode_id,
            start_time,
        )
        self._set_private_state(initial_state)
        self._notification_baselines.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        expected_devices = set(str(key) for key in seed["initialState"]["devices"])
        expected_members = {
            "member_owner",
            *(str(key) for key in seed["initialState"].get("householdMembers", {})),
        }
        expected_access = set(
            str(key) for key in seed["initialState"].get("householdDeviceAccess", {})
        )

        def reset_visible(snapshot: Mapping[str, Any]) -> bool:
            smart = snapshot["apps"]["smarthome"]
            state = smart["state"]
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and set(smart["devices"]) == expected_devices
                and set(smart["household_members"]) == expected_members
                and set(smart["household_device_access"]) == expected_access
                and smart.get("home_profile", {}).get("name") == seed["homeName"]
            )

        snapshot = self._wait_for(
            "SmartHome RESET provider readback", self._read_device_snapshot, reset_visible
        )
        self._cache_snapshot(snapshot)
        return {
            "transport": "adb_fixed_smarthome_contract",
            "verified_via": "adb_content_provider",
            "device_count": len(snapshot["apps"]["smarthome"]["devices"]),
            "state_hash": _state_hash(self._snapshot_with_private(snapshot)),
        }

    @staticmethod
    def _parse_target(target: str) -> tuple[str, str | None]:
        parts = target.split(".")
        if len(parts) == 4 and parts[:3] == ["apps", "smarthome", "devices"]:
            return parts[3], None
        if len(parts) == 5 and parts[:3] == ["apps", "smarthome", "devices"]:
            return parts[3], parts[4]
        if len(parts) == 6 and parts[:3] == ["apps", "smarthome", "devices"] and parts[4] == "state":
            return parts[3], f"state.{parts[5]}"
        raise WorldExecutionError(
            "SmartHome mutations must target apps.smarthome.devices.<device_id>"
        )

    @staticmethod
    def _compile_household_world_event(
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], str, str, Mapping[str, Any]]:
        if len(mutations) != 1:
            raise WorldExecutionError("one SmartHome household transition must contain one mutation")
        mutation = mutations[0]
        if mutation.operation != "set" or "value" not in mutation.arguments:
            raise WorldExecutionError("SmartHome household transitions require set with arguments.value")
        parts = mutation.target.split(".")
        smart = snapshot["apps"]["smarthome"]
        event_identity = (
            f"{context.scenario_id}|{context.episode_id}|{context.transition_id}|"
            f"{context.scenario_time_ms}"
        )
        event_id = (
            "dw:"
            + hashlib.sha256(event_identity.encode("utf-8")).hexdigest()[:24]
            + ":"
            + re.sub(r"[^A-Za-z0-9_.-]+", "_", context.transition_id)[:40]
        )
        if len(parts) == 5 and parts[:3] == ["apps", "smarthome", "household_members"]:
            member_id, field = parts[3], parts[4]
            if field != "status" or mutation.arguments["value"] not in {"active", "revoked"}:
                raise WorldExecutionError("household member mutation supports status=active|revoked")
            current = smart["household_members"].get(member_id)
            if not isinstance(current, Mapping):
                raise WorldExecutionError(f"SmartHome household member does not exist: {member_id}")
            target_status = str(mutation.arguments["value"])
            event_type = (
                "household_member_access_restored"
                if target_status == "active"
                else "household_member_access_revoked"
            )
            event = {
                "event_id": event_id,
                "event_type": event_type,
                "member_id": member_id,
                "expected_resource_version": int(current.get("resource_version", 1)),
                "occurred_at": context.scenario_time_ms,
            }
            reason = mutation.arguments.get("reason")
            if isinstance(reason, str) and reason.strip():
                event["reason"] = reason.strip()
            return (
                event,
                "household_members",
                member_id,
                {
                    "status": target_status,
                    "resource_version": int(current.get("resource_version", 1)) + 1,
                },
            )
        if (
            len(parts) == 6
            and parts[:3] == ["apps", "smarthome", "household_device_access"]
        ):
            member_id, device_id, field = parts[3], parts[4], parts[5]
            value = mutation.arguments["value"]
            if field != "can_control" or not isinstance(value, bool):
                raise WorldExecutionError("household device access mutation requires boolean can_control")
            if member_id not in smart["household_members"]:
                raise WorldExecutionError(f"SmartHome household member does not exist: {member_id}")
            if device_id not in smart["devices"]:
                raise WorldExecutionError(f"SmartHome device does not exist: {device_id}")
            access_id = f"access:{member_id}:{device_id}"
            current = smart["household_device_access"].get(access_id)
            current_version = int(current.get("resource_version", 1)) if isinstance(current, Mapping) else 0
            event = {
                "event_id": event_id,
                "event_type": "household_device_access_changed",
                "member_id": member_id,
                "device_id": device_id,
                "can_control": value,
                "expected_resource_version": current_version,
                "updated_by": "dynamic_world",
                "occurred_at": context.scenario_time_ms,
            }
            reason = mutation.arguments.get("reason")
            if isinstance(reason, str) and reason.strip():
                event["reason"] = reason.strip()
            return (
                event,
                "household_device_access",
                access_id,
                {"can_control": value, "resource_version": current_version + 1},
            )
        raise WorldExecutionError(
            "SmartHome household mutations must target household_members.<id>.status or "
            "household_device_access.<member_id>.<device_id>.can_control"
        )

    def _compile_world_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], Mapping[str, Any], str]:
        if not mutations:
            raise WorldExecutionError("SmartHome transition has no mutations")
        devices = snapshot["apps"]["smarthome"]["devices"]
        device_id: str | None = None
        candidate: dict[str, Any] | None = None
        expected: dict[str, Any] = {}
        changed_state: dict[str, Any] = {}
        status_changed = False
        notification_summary: str | None = None
        for mutation in mutations:
            current_id, field = self._parse_target(mutation.target)
            if device_id is not None and current_id != device_id:
                raise WorldExecutionError("one SmartHome transition may update exactly one device")
            device_id = current_id
            current = devices.get(device_id)
            if not isinstance(current, Mapping):
                raise WorldExecutionError(f"SmartHome device does not exist: {device_id}")
            if candidate is None:
                candidate = copy.deepcopy(dict(current))
            if mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - {
                    "status",
                    "state",
                    "notification_summary",
                }
                if unsupported:
                    raise WorldExecutionError(
                        "SmartHome event cannot mutate fields: " + ", ".join(sorted(unsupported))
                    )
                if "notification_summary" in updates:
                    candidate_summary = updates["notification_summary"]
                    if not isinstance(candidate_summary, str) or not candidate_summary.strip():
                        raise WorldExecutionError(
                            "SmartHome notification_summary must be a non-empty string"
                        )
                    candidate_summary = candidate_summary.strip()
                    if (
                        notification_summary is not None
                        and notification_summary != candidate_summary
                    ):
                        raise WorldExecutionError(
                            "one SmartHome transition cannot publish conflicting summaries"
                        )
                    notification_summary = candidate_summary
                if "status" in updates:
                    candidate["status"] = updates["status"]
                    expected["status"] = updates["status"]
                    status_changed = True
                if "state" in updates:
                    if not isinstance(updates["state"], Mapping):
                        raise WorldExecutionError("SmartHome state update must be an object")
                    state = copy.deepcopy(dict(candidate.get("state", {})))
                    state.update(copy.deepcopy(dict(updates["state"])))
                    candidate["state"] = state
                    changed_state.update(copy.deepcopy(dict(updates["state"])))
            elif mutation.operation == "set" and field == "status":
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                candidate["status"] = mutation.arguments["value"]
                expected["status"] = mutation.arguments["value"]
                status_changed = True
            elif mutation.operation == "set" and field and field.startswith("state."):
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                key = field.split(".", 1)[1]
                state = copy.deepcopy(dict(candidate.get("state", {})))
                state[key] = copy.deepcopy(mutation.arguments["value"])
                candidate["state"] = state
                changed_state[key] = copy.deepcopy(mutation.arguments["value"])
            elif mutation.operation == "increment" and field and field.startswith("state."):
                key = field.split(".", 1)[1]
                amount = mutation.arguments.get("amount", 1)
                state = copy.deepcopy(dict(candidate.get("state", {})))
                current_value = state.get(key)
                if not isinstance(current_value, (int, float)) or not isinstance(amount, (int, float)):
                    raise WorldExecutionError(f"SmartHome increment requires numeric state: {key}")
                state[key] = current_value + amount
                candidate["state"] = state
                changed_state[key] = state[key]
            else:
                raise WorldExecutionError(
                    f"SmartHome event does not support {mutation.operation} at {mutation.target}"
                )
        assert device_id is not None and candidate is not None
        if changed_state:
            expected["state"] = {
                **copy.deepcopy(dict(snapshot["apps"]["smarthome"]["devices"][device_id].get("state", {}))),
                **changed_state,
            }
        event_identity = (
            f"{context.scenario_id}|{context.episode_id}|{context.transition_id}|"
            f"{context.scenario_time_ms}"
        )
        event_id = (
            "dw:"
            + hashlib.sha256(event_identity.encode("utf-8")).hexdigest()[:24]
            + ":"
            + re.sub(r"[^A-Za-z0-9_.-]+", "_", context.transition_id)[:40]
        )
        safety = bool(changed_state.get("safety_alert"))
        resolved_by = changed_state.get("last_actor")
        user_resolved = (
            resolved_by is not None
            and changed_state.get("power") == "off"
            and changed_state.get("safety_alert") is False
        )
        event_type = (
            "camera_capture"
            if "camera_capture" in changed_state
            else "safety_alert"
            if safety
            else "user_resolved"
            if user_resolved
            else "device_connectivity_changed"
            if status_changed
            else "device_state_changed"
        )
        event: dict[str, Any] = {
            "event_id": event_id,
            "event_type": event_type,
            "object_handle": device_id,
            "device_id": device_id,
            "occurred_at": context.scenario_time_ms,
        }
        if status_changed:
            event["status"] = candidate["status"]
        if changed_state:
            event["state"] = changed_state
        if safety:
            event["message"] = f"{candidate.get('name') or device_id} left on while home is away"
        if user_resolved:
            event["message"] = (
                f"{candidate.get('name') or device_id} was turned off by "
                f"{str(resolved_by).replace('_', ' ')}"
            )
        if notification_summary is not None:
            event["notification_summary"] = notification_summary
        return event, expected, device_id

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        before = self.snapshot()
        if mutations and all(
            mutation.target.startswith("apps.smarthome.household_members.")
            or mutation.target.startswith("apps.smarthome.household_device_access.")
            for mutation in mutations
        ):
            event, collection, object_id, expected = self._compile_household_world_event(
                mutations, context, before
            )
            self._notification_baselines[context.transition_id] = self._notification_dump()
            self._invalidate_snapshot()
            self._broadcast_world_event(event)
            ledger_key = f"world_event:{event['event_id']}"

            def household_event_visible(snapshot: Mapping[str, Any]) -> bool:
                smart = snapshot["apps"]["smarthome"]
                row = smart[collection].get(object_id)
                return (
                    ledger_key in smart["state"]
                    and isinstance(row, Mapping)
                    and all(row.get(field) == value for field, value in expected.items())
                )

            after = self._wait_for(
                f"SmartHome household event {context.transition_id} provider readback",
                self._read_device_snapshot,
                household_event_visible,
            )
            self._cache_snapshot(after)
            return {
                "applied": len(mutations),
                "object_id": object_id,
                "verified_via": "adb_content_provider",
                "event_receipt": hashlib.sha256(
                    str(event["event_id"]).encode("utf-8")
                ).hexdigest()[:16],
            }
        event, expected, device_id = self._compile_world_event(mutations, context, before)
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._invalidate_snapshot()
        self._broadcast_world_event(event)
        ledger_key = f"world_event:{event['event_id']}"

        def event_visible(snapshot: Mapping[str, Any]) -> bool:
            smart = snapshot["apps"]["smarthome"]
            device = smart["devices"].get(device_id)
            if event["event_type"] == "camera_capture" and isinstance(device, Mapping):
                state = device.get("state", {})
                capture = event["state"]["camera_capture"]
                old_history = before["apps"]["smarthome"]["devices"][device_id].get("state", {}).get("camera_events", [])
                history = state.get("camera_events", [])
                return (
                    ledger_key in smart["state"]
                    and state.get("camera_capture") == capture
                    and history == old_history + [{
                        "event_id": event["event_id"], "captured_at": capture["captured_at"],
                        "received_at": context.scenario_time_ms, "media_id": capture["media_id"],
                        "event_type": "motion", "availability": "available",
                    }]
                    and all(state.get(key) == value for key, value in expected.get("state", {}).items() if key != "camera_events")
                    and all(device.get(key) == value for key, value in expected.items() if key != "state")
                )
            return (
                ledger_key in smart["state"]
                and isinstance(device, Mapping)
                and all(device.get(field) == value for field, value in expected.items())
            )

        after = self._wait_for(
            f"SmartHome event {context.transition_id} provider readback",
            self._read_device_snapshot,
            event_visible,
        )
        self._cache_snapshot(after)
        return {
            "applied": len(mutations),
            "device_id": device_id,
            "verified_via": "adb_content_provider",
            "event_receipt": hashlib.sha256(str(event["event_id"]).encode("utf-8")).hexdigest()[:16],
        }


def _adapter_config(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None,
    readback_timeout_s: float = 12.0,
) -> FixedAndroidWorldConfig:
    return FixedAndroidWorldConfig(
        serial=serial,
        adb_path=adb_path,
        task_id=manifest.scenario_id,
        episode_id=manifest.episode_id,
        scenario_time_ms=manifest.start_time_ms,
        readback_timeout_s=readback_timeout_s,
        consolidated_snapshot=True,
    )


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> SmartHomeAndroidWorldAdapter:
    return SmartHomeAndroidWorldAdapter(
        _adapter_config(manifest, serial=serial, adb_path=adb_path)
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Dynamic Mobile World scenario on SmartHome"
    )
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb-path")
    parser.add_argument("--readback-timeout", type=float, default=12.0)
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    parser.add_argument("--replay-trace")
    args = parser.parse_args(argv)
    manifest = ScenarioManifest.load(args.scenario)
    adapter = SmartHomeAndroidWorldAdapter(
        _adapter_config(
            manifest,
            serial=args.serial,
            adb_path=args.adb_path,
            readback_timeout_s=args.readback_timeout,
        )
    )
    if args.replay_trace:
        runner = DynamicMobileWorldRunner.replay(
            manifest, adapter, args.replay_trace, artifact_dir=args.artifact_dir
        )
    else:
        runner = DynamicMobileWorldRunner(manifest, adapter, artifact_dir=args.artifact_dir)
        runner.start()
        for target in args.advance_to:
            runner.advance_to(target)
    print(json.dumps(runner.public_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())
