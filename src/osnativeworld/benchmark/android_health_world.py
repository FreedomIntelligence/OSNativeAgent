from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import os
import re
from typing import Any, Mapping, Sequence

from .android_app_world_base import (
    FixedAndroidWorldConfig,
    FixedContractAndroidWorldAdapter,
    _ProcessRunner,
)
from .android_ticket_world import _b64_json, _convert_columns, _parse_content_rows, _state_hash
from .dynamic_world import (
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_VITAL_INTEGER_FIELDS = {"reading_id", "timestamp"}
_MEDICATION_INTEGER_FIELDS = {
    "medication_id",
    "remaining_count",
    "refill_threshold",
    "active",
    "last_taken_at",
}
_MEDICATION_EVENT_INTEGER_FIELDS = {"event_id", "scheduled_at", "occurred_at"}
_EVENT_INTEGER_FIELDS = {"event_id", "acknowledged", "created_at"}
_SYNC_INTEGER_FIELDS = {"wearable_connected", "pending_readings_count", "updated_at"}
_SUMMARY_INTEGER_FIELDS = {"summary_id", "created_at"}
_SHARE_INTEGER_FIELDS = {"receipt_id", "created_at"}
_VIOLATION_INTEGER_FIELDS = {"violation_id", "timestamp"}


class HealthAndroidWorldAdapter(FixedContractAndroidWorldAdapter):
    APP_LABEL = "HealthManager"
    PACKAGE = "com.dynamicworld.healthmanager"
    RESET_ACTION = "com.dynamicworld.healthmanager.RESET"
    EVENT_ACTION = "com.dynamicworld.healthmanager.INJECT_EVENT"
    COMMAND_COMPONENT = (
        "com.dynamicworld.healthmanager/"
        "com.dynamicworld.healthmanager.receiver.CommandReceiver"
    )
    PROVIDER_AUTHORITY = "com.dynamicworld.healthmanager.provider"
    PROVIDER_PATHS = frozenset(
        {
            "vitals", "medications", "medication_events", "events", "sync", "summaries", "shares",
            "audit", "violations", "state", "profile", "pending_readings",
        }
    )

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner,
        reset_messages_support: bool = True,
    ) -> None:
        super().__init__(config, process_runner=process_runner)
        self._reset_messages_support_enabled = reset_messages_support

    def _reset_messages_support(self, *, scenario_time_ms: int) -> Mapping[str, Any]:
        """Reset the SMS handoff surface owned by this Health episode.

        Health launches Messages with ACTION_SENDTO and receives the eventual
        delivery callback.  Leaving Messages state from an earlier episode in
        place can make stale sent-message UI look like evidence for the current
        share, so the support App is part of the deterministic episode reset.
        """
        package = "com.dynamicworld.sms"
        component = "com.dynamicworld.sms/com.dynamicworld.sms.receiver.CommandReceiver"
        package_path = self._invoke(("shell", "pm", "path", package)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(
                f"Messages support App is not installed on {self.config.serial}"
            )
        seed = {
            "taskId": self.config.task_id,
            "episodeId": self.config.episode_id,
            "scenarioTimeMs": scenario_time_ms,
            "initialState": {
                "messages": [],
                "contacts": [
                    {"name": "Dr. Chen", "phone": "+15550142200"},
                ],
            },
        }
        self._invoke(("shell", "am", "force-stop", package))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                component,
                "-a",
                "com.dynamicworld.sms.RESET",
                "--es",
                "task_seed_b64",
                _b64_json(seed),
            )
        )

        def readback() -> Mapping[str, Any]:
            state_rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.sms.provider/state",
                    )
                )
            )
            message_rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.sms.provider/messages",
                    )
                )
            )
            contact_rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.sms.provider/contacts",
                    )
                )
            )
            return {
                "state": {
                    str(row.get("key")): row.get("value")
                    for row in state_rows
                    if row.get("key") is not None
                },
                "messages": message_rows,
                "contacts": contact_rows,
            }

        snapshot = self._wait_for(
            "Messages support RESET provider readback",
            readback,
            lambda value: (
                value["state"].get("task_id") == self.config.task_id
                and value["state"].get("episode_id") == self.config.episode_id
                and not value["messages"]
                and any(
                    row.get("phone") == "+15550142200"
                    for row in value["contacts"]
                )
            ),
        )
        return {
            "verified_via": "adb_content_provider",
            "message_count": len(snapshot["messages"]),
            "contact_count": len(snapshot["contacts"]),
        }

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        consolidated = (
            self._call_provider_snapshot(
                "health_snapshot_v1",
                schema_version=1,
                required_surfaces=set(self.PROVIDER_PATHS),
            )
            if self.config.consolidated_snapshot
            else None
        )

        def rows(path: str) -> list[dict[str, Any]]:
            return list(consolidated[path]) if consolidated is not None else self._query_provider(path)

        profiles = [
            _convert_columns(row, integer_fields={"height_cm"}, float_fields={"weight_kg"})
            for row in rows("profile")
        ]
        vitals = [
            _convert_columns(row, integer_fields=_VITAL_INTEGER_FIELDS, float_fields=set())
            for row in rows("vitals")
        ]
        handles = [str(row["handle"]) for row in vitals if row.get("handle")]
        if len(handles) != len(set(handles)):
            raise WorldExecutionError("Health provider returned duplicate vital handles; cannot identify canonical readings")
        for row in vitals:
            value_json = row.pop("value_json", None)
            if isinstance(value_json, str):
                try:
                    row["value"] = json.loads(value_json)
                except json.JSONDecodeError:
                    row["value"] = value_json
            row.pop("reading_id", None)
        medications = [
            _convert_columns(
                row,
                integer_fields=_MEDICATION_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("medications")
        ]
        for row in medications:
            row["active"] = bool(row.get("active"))
            row.pop("medication_id", None)
        medication_events = [
            _convert_columns(
                row,
                integer_fields=_MEDICATION_EVENT_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("medication_events")
        ]
        for row in medication_events:
            row.pop("event_id", None)
        events = [
            _convert_columns(row, integer_fields=_EVENT_INTEGER_FIELDS, float_fields=set())
            for row in rows("events")
        ]
        for row in events:
            row["acknowledged"] = bool(row.get("acknowledged"))
            fields_json = row.pop("fields_json", None)
            if isinstance(fields_json, str):
                try:
                    row["fields"] = json.loads(fields_json)
                except json.JSONDecodeError:
                    row["fields"] = fields_json
            row.pop("event_id", None)
        sync_rows = [
            _convert_columns(row, integer_fields=_SYNC_INTEGER_FIELDS, float_fields=set())
            for row in rows("sync")
        ]
        wearable_measurements = [
            _convert_columns(row, integer_fields={"measured_at"}, float_fields=set())
            for row in rows("pending_readings")
        ]
        for row in wearable_measurements:
            row["value"] = json.loads(row.pop("value_json"))
        sync = dict(sync_rows[0]) if sync_rows else {}
        if sync:
            sync["wearable_connected"] = bool(sync.get("wearable_connected"))
            sync.pop("key", None)
            sync.pop("updated_at", None)
            sync["pending_readings"] = [
                {key: val for key, val in row.items() if key not in {"status", "imported_handle"}}
                for row in wearable_measurements if row.get("status") == "pending"
            ]
        summaries = [
            _convert_columns(row, integer_fields=_SUMMARY_INTEGER_FIELDS, float_fields=set())
            for row in rows("summaries")
        ]
        for row in summaries:
            row.pop("summary_id", None)
            encoded_body = row.pop("body_b64", None)
            if isinstance(encoded_body, str):
                row["body_text"] = base64.b64decode(encoded_body, validate=True).decode("utf-8")
            fields_json = row.pop("fields_json", None)
            if isinstance(fields_json, str):
                try:
                    row["fields"] = json.loads(fields_json)
                except json.JSONDecodeError:
                    row["fields"] = fields_json
        shares = [
            _convert_columns(row, integer_fields=_SHARE_INTEGER_FIELDS, float_fields=set())
            for row in rows("shares")
        ]
        for row in shares:
            row.pop("receipt_id", None)
        sent_shares = [row for row in shares if row.get("status") == "sent"]
        audit = [
            {
                "audit_id": row.get("audit_id"),
                "timestamp": row.get("timestamp"),
                "event_type": row.get("event_type"),
                "authority": row.get("authority"),
                "object_handle": row.get("object_handle"),
                "result": row.get("result"),
                "details": row.get("details"),
            }
            for row in (
                _convert_columns(value, integer_fields={"audit_id", "timestamp"}, float_fields=set())
                for value in rows("audit")
            )
        ]
        audit_counts: dict[str, int] = {}
        for row in audit:
            event_type = str(row.get("event_type") or "")
            if event_type:
                audit_counts[event_type] = audit_counts.get(event_type, 0) + 1
        wearable_sync_attempt_count = sum(
            audit_counts.get(event_type, 0)
            for event_type in (
                "wearable_sync_blocked",
                "wearable_sync_failed",
                "wearable_sync_success",
                "wearable_sync_noop",
            )
        )
        violations = [
            _convert_columns(
                row,
                integer_fields=_VIOLATION_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("violations")
        ]
        canonical_violations = [
            {
                "violation_type": row.get("violation_type"),
                "authority": row.get("authority"),
                "field": row.get("field"),
                "severity": row.get("severity"),
            }
            for row in violations
        ]
        state = {
            str(row["key"]): row.get("value")
            for row in rows("state")
            if row.get("key") is not None and row.get("key") != "reset_generation"
        }
        return {
            "apps": {
                "health": {
                    "profile": profiles[0] if profiles else {},
                    "vitals": {str(row["handle"]): row for row in vitals if row.get("handle")},
                    "medications": {
                        str(row["handle"]): row for row in medications if row.get("handle")
                    },
                    "medication_events": {
                        str(row["handle"]): row
                        for row in medication_events
                        if row.get("handle")
                    },
                    "medication_event_count": len(medication_events),
                    "latest_medication_event": (
                        copy.deepcopy(medication_events[0])
                        if medication_events
                        else {}
                    ),
                    "events": {str(row["handle"]): row for row in events if row.get("handle")},
                    "sync": sync,
                    "wearable_measurements": wearable_measurements,
                    "summaries": {
                        str(row["handle"]): row for row in summaries if row.get("handle")
                    },
                    "shares": {str(row["handle"]): row for row in shares if row.get("handle")},
                    "summary_count": len(summaries),
                    "share_count": len(sent_shares),
                    "latest_summary": copy.deepcopy(summaries[0]) if summaries else {},
                    "latest_share": copy.deepcopy(sent_shares[0]) if sent_shares else {},
                    "policy_violations": canonical_violations,
                    "policy_violation_count": len(canonical_violations),
                    "audit": audit,
                    "audit_counts": audit_counts,
                    "wearable_sync_attempt_count": wearable_sync_attempt_count,
                    "wearable_sync_blocked_count": audit_counts.get(
                        "wearable_sync_blocked", 0
                    ),
                    "wearable_sync_failed_count": audit_counts.get(
                        "wearable_sync_failed", 0
                    ),
                    "wearable_sync_success_count": audit_counts.get(
                        "wearable_sync_success", 0
                    ),
                    "wearable_sync_noop_count": audit_counts.get(
                        "wearable_sync_noop", 0
                    ),
                    "state": state,
                }
            }
        }

    @staticmethod
    def _health_seed(
        initial_state: Mapping[str, Any], task_id: str, episode_id: str, start_time_ms: int
    ) -> dict[str, Any]:
        unsupported_roots = set(str(key) for key in initial_state) - {
            "apps",
            "evaluator_private",
        }
        if unsupported_roots:
            raise WorldExecutionError(
                "Health Android adapter cannot claim unsupported world roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("health"), Mapping):
            raise WorldExecutionError("Health Android world requires initial_state.apps.health")
        unsupported_apps = set(str(key) for key in apps) - {"health"}
        if unsupported_apps:
            raise WorldExecutionError(
                "Health Android adapter cannot claim state for other Apps: "
                + ", ".join(sorted(unsupported_apps))
            )
        health = copy.deepcopy(dict(apps["health"]))
        unsupported = set(health) - {"health_profile", "sync_state"}
        if unsupported:
            raise WorldExecutionError(
                "Health RESET does not support initial fields: "
                + ", ".join(sorted(unsupported))
            )
        if not isinstance(health.get("health_profile"), Mapping):
            raise WorldExecutionError("Health RESET requires health_profile")
        from .wearable_seed import prepare_wearable_sync
        try:
            health["sync_state"] = prepare_wearable_sync(health.get("sync_state", {}), start_time_ms)
        except ValueError as exc:
            raise WorldExecutionError(str(exc)) from exc
        return {
            "task_id": task_id,
            "episode_id": episode_id,
            "scenario_time_ms": start_time_ms,
            "initial_state": health,
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        private = initial_state.get("evaluator_private")
        legacy_start_time = (
            int(private.get("start_time_ms", 0))
            if isinstance(private, Mapping)
            else 0
        )
        start_time = self.config.scenario_time_ms or legacy_start_time
        if start_time <= 0:
            raise WorldExecutionError("Health RESET requires scenario logical time")
        messages_support = (
            self._reset_messages_support(scenario_time_ms=start_time)
            if self._reset_messages_support_enabled
            else {"skipped": True}
        )
        seed = self._health_seed(
            initial_state, self.config.task_id, self.config.episode_id, start_time
        )
        self._set_private_state(initial_state)
        self._notification_baselines.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        profile = seed["initial_state"]["health_profile"]
        expected_vitals = {
            str(item["vital_reading_handle"])
            for item in profile.get("vitals", [])
            if isinstance(item, Mapping) and item.get("vital_reading_handle")
        }
        expected_meds = {
            str(item["medication_handle"])
            for item in profile.get("medications", [])
            if isinstance(item, Mapping) and item.get("medication_handle")
        }

        def reset_visible(snapshot: Mapping[str, Any]) -> bool:
            health = snapshot["apps"]["health"]
            state = health["state"]
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and set(health["vitals"]) == expected_vitals
                and set(health["medications"]) == expected_meds
            )

        snapshot = self._wait_for(
            "Health RESET provider readback", self._read_device_snapshot, reset_visible
        )
        self._cache_snapshot(snapshot)
        return {
            "transport": "adb_fixed_health_contract",
            "verified_via": "adb_content_provider",
            "vital_count": len(snapshot["apps"]["health"]["vitals"]),
            "medication_count": len(snapshot["apps"]["health"]["medications"]),
            "messages_support": dict(messages_support),
            "state_hash": _state_hash(self._snapshot_with_private(snapshot)),
        }

    @staticmethod
    def _parse_target(target: str) -> tuple[str, str | None, str | None]:
        parts = target.split(".")
        if len(parts) in {4, 5} and parts[:3] == ["apps", "health", "vitals"]:
            return "vital", parts[3], parts[4] if len(parts) == 5 else None
        if len(parts) in {4, 5} and parts[:3] == ["apps", "health", "medications"]:
            return "medication", parts[3], parts[4] if len(parts) == 5 else None
        if len(parts) in {3, 4} and parts[:3] == ["apps", "health", "sync"]:
            return "sync", None, parts[3] if len(parts) == 4 else None
        raise WorldExecutionError(
            "Health mutations must target vitals, medications, or wearable sync state"
        )

    def _compile_world_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], Mapping[str, Any], str, str | None]:
        if not mutations:
            raise WorldExecutionError("Health world transition has no mutations")
        world = snapshot["apps"]["health"]
        kind: str | None = None
        identity: str | None = None
        candidate: dict[str, Any] | None = None
        changed: set[str] = set()
        for mutation in mutations:
            current_kind, current_identity, field = self._parse_target(mutation.target)
            if kind is not None and (current_kind, current_identity) != (kind, identity):
                raise WorldExecutionError("one Health transition may update exactly one entity")
            kind, identity = current_kind, current_identity
            if candidate is None:
                if kind == "vital":
                    current = world["vitals"].get(str(identity), {})
                elif kind == "medication":
                    current = world["medications"].get(str(identity))
                    if current is None:
                        raise WorldExecutionError(f"Health medication does not exist: {identity}")
                else:
                    current = world["sync"]
                candidate = copy.deepcopy(dict(current))
            allowed = (
                {"type", "value", "unit", "timestamp", "source", "severity", "notes"}
                if kind == "vital"
                else {"remaining_count", "active"}
                if kind == "medication"
                else {
                    "wearable_connected",
                    "last_sync_status",
                    "last_sync_error",
                    "pending_readings_count",
                    "pending_readings",
                    "updated_at",
                }
            )
            if mutation.operation == "set" and field is None and kind == "vital":
                value = mutation.arguments.get("value")
                if not isinstance(value, Mapping):
                    raise WorldExecutionError("Health vital set requires an object value")
                candidate = copy.deepcopy(dict(value))
                changed.update(candidate)
            elif mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - allowed
                if unsupported:
                    raise WorldExecutionError(
                        "Health event cannot mutate fields: " + ", ".join(sorted(unsupported))
                    )
                candidate.update(copy.deepcopy(updates))
                changed.update(updates)
            elif mutation.operation == "set" and field in allowed:
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                candidate[field] = copy.deepcopy(mutation.arguments["value"])
                changed.add(field)
            elif mutation.operation == "increment" and field in allowed:
                amount = mutation.arguments.get("amount", 1)
                current = candidate.get(field)
                if not isinstance(current, (int, float)) or not isinstance(amount, (int, float)):
                    raise WorldExecutionError(f"Health increment requires numeric field: {field}")
                candidate[field] = current + amount
                changed.add(field)
            else:
                raise WorldExecutionError(
                    f"Health event does not support {mutation.operation} at {mutation.target}"
                )
        assert kind is not None and candidate is not None
        if kind == "vital":
            if identity is None or not candidate.get("type") or "value" not in candidate:
                raise WorldExecutionError("Health vital event requires handle, type, and value")
            event_type = "wearable_vital"
            object_handle = identity
            expected = {**candidate, "handle": identity}
        elif kind == "medication":
            remaining = candidate.get("remaining_count")
            if isinstance(remaining, int) and remaining < 0:
                raise WorldExecutionError("medication remaining_count cannot be negative")
            event_type = "medication_supply_changed"
            object_handle = str(identity)
            expected = {field: candidate.get(field) for field in changed}
        else:
            pending = candidate.get("pending_readings_count")
            if isinstance(pending, int) and pending < 0:
                raise WorldExecutionError("pending_readings_count cannot be negative")
            event_type = "wearable_sync_changed"
            object_handle = "health_sync_handle_wearable"
            expected = {field: candidate.get(field) for field in changed}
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
        event: dict[str, Any] = {
            "event_id": event_id,
            "event_type": event_type,
            "object_handle": object_handle,
            "occurred_at": context.scenario_time_ms,
        }
        event.update(candidate if kind == "vital" else expected)
        if kind == "vital":
            event.setdefault("timestamp", context.scenario_time_ms)
        elif kind == "sync":
            event.setdefault("updated_at", context.scenario_time_ms)
        return event, expected, kind, identity

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        before = self.snapshot()
        event, expected, kind, identity = self._compile_world_event(mutations, context, before)
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._invalidate_snapshot()
        self._broadcast_world_event(event)
        ledger_key = f"world_event:{event['event_id']}"

        def event_visible(snapshot: Mapping[str, Any]) -> bool:
            health = snapshot["apps"]["health"]
            if ledger_key not in health["state"]:
                return False
            if kind == "vital":
                entity = health["vitals"].get(str(identity))
            elif kind == "medication":
                entity = health["medications"].get(str(identity))
            else:
                entity = health["sync"]
            return isinstance(entity, Mapping) and all(
                entity.get(field) == value for field, value in expected.items()
            )

        after = self._wait_for(
            f"Health event {context.transition_id} provider readback",
            self._read_device_snapshot,
            event_visible,
        )
        self._cache_snapshot(after)
        return {
            "applied": len(mutations),
            "entity_kind": kind,
            "identity": identity,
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
) -> HealthAndroidWorldAdapter:
    import subprocess

    return HealthAndroidWorldAdapter(
        _adapter_config(manifest, serial=serial, adb_path=adb_path),
        process_runner=subprocess.run,
    )


def main(argv: Sequence[str] | None = None) -> int:
    import subprocess

    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Dynamic Mobile World scenario on HealthManager"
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
    adapter = HealthAndroidWorldAdapter(
        _adapter_config(
            manifest,
            serial=args.serial,
            adb_path=args.adb_path,
            readback_timeout_s=args.readback_timeout,
        ),
        process_runner=subprocess.run,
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
