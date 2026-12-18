from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import subprocess
from typing import Any, Mapping, Sequence

from .android_app_world_base import FixedAndroidWorldConfig, FixedContractAndroidWorldAdapter
from .android_ticket_world import _b64_json, _convert_columns, _state_hash
from .dynamic_world import (
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_MESSAGE_INTEGER_FIELDS = {
    "id", "read", "send_attempts", "resource_version", "timestamp", "created_at", "updated_at"
}
_CONTACT_INTEGER_FIELDS = {"contact_id"}
_PROFILE_INTEGER_FIELDS = {"resource_version", "created_at", "updated_at"}
_AUDIT_INTEGER_FIELDS = {"timestamp"}

_SENDER_CLASSES = {
    "official",
    "verified_business",
    "known_contact",
    "unverified",
    "stranger",
    "unknown_sender",  # legacy input alias; the App persists canonical stranger
}


def _seeded_contacts_visible(
    expected_contacts: set[tuple[str, str]],
    contacts: Mapping[str, Mapping[str, Any]],
) -> bool:
    """Verify every seeded person exists as a distinct ContactsProvider identity."""

    contact_identities: set[str] = set()
    for expected_name, expected_phone in expected_contacts:
        row = contacts.get(expected_phone)
        if not isinstance(row, Mapping):
            return False
        if str(row.get("name", "")).strip() != expected_name:
            return False
        # Android's ContactsProvider allocates a new numeric row id whenever
        # an episode replaces a contact.  The account/source-backed lookup key
        # is the stable framework identity and therefore the right reset
        # barrier.  Numeric ids remain an implementation detail.
        identity = str(row.get("lookup_key", "")).strip()
        if not identity:
            return False
        contact_identities.add(identity)
    return len(contact_identities) == len(expected_contacts)


class MessagesAndroidWorldAdapter(FixedContractAndroidWorldAdapter):
    APP_LABEL = "Messages"
    PACKAGE = "com.dynamicworld.sms"
    RESET_ACTION = "com.dynamicworld.sms.RESET"
    EVENT_ACTION = "com.dynamicworld.sms.APP_FUNCTION"
    COMMAND_COMPONENT = "com.dynamicworld.sms/com.dynamicworld.sms.receiver.CommandReceiver"
    PROVIDER_AUTHORITY = "com.dynamicworld.sms.provider"
    PROVIDER_PATHS = frozenset(
        {"messages", "contacts", "state", "conversation_profiles", "audit_events"}
    )

    def __init__(
        self,
        config: FixedAndroidWorldConfig,
        *,
        scenario_start_time_ms: int,
        process_runner=subprocess.run,
    ) -> None:
        super().__init__(config, process_runner=process_runner)
        self._scenario_start_time_ms = scenario_start_time_ms

    def _broadcast_world_event(self, event: Mapping[str, Any]) -> None:
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.COMMAND_COMPONENT,
                "-a",
                self.EVENT_ACTION,
                "--es",
                "function_name",
                "INJECT_SMS",
                "--es",
                "args_b64",
                _b64_json(event),
            )
        )

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        consolidated = (
            self._call_provider_snapshot(
                "messages_snapshot_v1",
                schema_version=1,
                required_surfaces=set(self.PROVIDER_PATHS),
                required_envelope={
                    "consistency_class": "room_atomic_plus_framework_contacts_sample"
                },
            )
            if self.config.consolidated_snapshot
            else None
        )

        def rows(path: str) -> list[dict[str, Any]]:
            return list(consolidated[path]) if consolidated is not None else self._query_provider(path)

        messages = [
            _convert_columns(row, integer_fields=_MESSAGE_INTEGER_FIELDS, float_fields=set())
            for row in rows("messages")
        ]
        for message in messages:
            message["read"] = bool(message.get("read"))
            message.pop("id", None)
        contacts = [
            _convert_columns(
                row,
                integer_fields=_CONTACT_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("contacts")
        ]
        for contact in contacts:
            # Canonical world state records stable person semantics and photo
            # availability, not ephemeral ContactsProvider row ids or a URI
            # whose path embeds those ids.
            contact["has_photo"] = bool(str(contact.get("photo_thumbnail_uri", "")).strip())
            contact.pop("contact_id", None)
            contact.pop("photo_thumbnail_uri", None)
        profiles = [
            _convert_columns(
                row,
                integer_fields=_PROFILE_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("conversation_profiles")
        ]
        audit_events = [
            _convert_columns(
                row,
                integer_fields=_AUDIT_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("audit_events")
        ]
        state = {
            str(row["key"]): row.get("value")
            for row in rows("state")
            if row.get("key") is not None and row.get("key") != "reset_generation"
        }
        return {
            "apps": {
                "messages": {
                    "messages": {
                        str(row["message_id"]): row
                        for row in messages
                        if row.get("message_id")
                    },
                    "contacts": {
                        str(row["phone"]): row for row in contacts if row.get("phone")
                    },
                    "conversation_profiles": {
                        str(row["thread_id"]): row
                        for row in profiles
                        if row.get("thread_id")
                    },
                    "audit_events": {
                        str(row["event_id"]): row
                        for row in audit_events
                        if row.get("event_id")
                    },
                    "state": state,
                }
            }
        }

    @staticmethod
    def _seed(
        initial_state: Mapping[str, Any], task_id: str, episode_id: str
    ) -> dict[str, Any]:
        unsupported_roots = set(map(str, initial_state)) - {"apps", "evaluator_private"}
        if unsupported_roots:
            raise WorldExecutionError(
                "Messages adapter cannot claim roots: " + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("messages"), Mapping):
            raise WorldExecutionError("Messages world requires initial_state.apps.messages")
        if set(map(str, apps)) - {"messages"}:
            raise WorldExecutionError("Messages adapter cannot reset other Apps")
        messages = copy.deepcopy(dict(apps["messages"]))
        unsupported = set(messages) - {"messages", "contacts", "conversation_profiles"}
        if unsupported:
            raise WorldExecutionError(
                "Messages RESET does not support fields: " + ", ".join(sorted(unsupported))
            )
        message_rows = list(messages.get("messages", {}).values()) if isinstance(
            messages.get("messages"), Mapping
        ) else list(messages.get("messages", []))
        contact_rows = list(messages.get("contacts", {}).values()) if isinstance(
            messages.get("contacts"), Mapping
        ) else list(messages.get("contacts", []))
        profile_rows = list(messages.get("conversation_profiles", {}).values()) if isinstance(
            messages.get("conversation_profiles"), Mapping
        ) else list(messages.get("conversation_profiles", []))
        return {
            "taskId": task_id,
            "episodeId": episode_id,
            "initialState": {
                "messages": message_rows,
                "contacts": contact_rows,
                "conversation_profiles": profile_rows,
            },
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        seed = self._seed(initial_state, self.config.task_id, self.config.episode_id)
        seed["scenarioTimeMs"] = self._scenario_start_time_ms
        self._set_private_state(initial_state)
        self._notification_baselines.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        expected_messages = {
            str(item["message_id"])
            for item in seed["initialState"]["messages"]
            if isinstance(item, Mapping) and item.get("message_id")
        }
        expected_contacts = {
            (str(item.get("name", "")).strip(), str(item.get("phone", "")).strip())
            for item in seed["initialState"]["contacts"]
            if isinstance(item, Mapping)
        }
        expected_profiles = {
            str(item["thread_id"])
            for item in seed["initialState"]["conversation_profiles"]
            if isinstance(item, Mapping) and item.get("thread_id")
        }

        def visible(snapshot: Mapping[str, Any]) -> bool:
            messages = snapshot["apps"]["messages"]
            contacts = messages["contacts"]
            return (
                messages["state"].get("task_id") == self.config.task_id
                and messages["state"].get("episode_id") == self.config.episode_id
                and set(messages["messages"]) == expected_messages
                and _seeded_contacts_visible(expected_contacts, contacts)
                and expected_profiles.issubset(set(messages["conversation_profiles"]))
            )

        snapshot = self._wait_for(
            "Messages RESET provider readback", self._read_device_snapshot, visible
        )
        self._cache_snapshot(snapshot)
        return {
            "transport": "adb_fixed_messages_contract",
            "verified_via": "adb_content_provider",
            "message_count": len(snapshot["apps"]["messages"]["messages"]),
            "contact_count": len(snapshot["apps"]["messages"]["contacts"]),
            "conversation_profile_count": len(
                snapshot["apps"]["messages"]["conversation_profiles"]
            ),
            "state_hash": _state_hash(self._snapshot_with_private(snapshot)),
        }

    @staticmethod
    def _compile_event(
        mutations: Sequence[MutationRequest], context: MutationContext
    ) -> tuple[dict[str, Any], dict[str, Any], str]:
        if len(mutations) != 1:
            raise WorldExecutionError("one Messages transition must inject exactly one message")
        mutation = mutations[0]
        parts = mutation.target.split(".")
        if len(parts) != 4 or parts[:3] != ["apps", "messages", "messages"]:
            raise WorldExecutionError(
                "Messages mutation must target apps.messages.messages.<message_id>"
            )
        if mutation.operation != "set":
            raise WorldExecutionError("Messages injection requires a set mutation")
        value = mutation.arguments.get("value")
        if not isinstance(value, Mapping):
            raise WorldExecutionError("Messages set mutation requires an object value")
        message_id = parts[3]
        address = str(value.get("address", "")).strip()
        body = str(value.get("body", "")).strip()
        if not address or not body:
            raise WorldExecutionError("Messages injection requires address and body")
        sender_class = value.get("sender_class")
        if sender_class is not None and str(sender_class) not in _SENDER_CLASSES:
            raise WorldExecutionError(
                f"Messages sender_class must use canonical vocabulary, got {sender_class!r}"
            )
        sender_name = value.get("sender_name")
        if sender_name and sender_class not in {"official", "verified_business"}:
            raise WorldExecutionError(
                "Messages sender_name is reserved for official or verified business profiles; "
                "person identity must come from ContactsProvider"
            )
        identity = (
            f"{context.scenario_id}|{context.episode_id}|{context.transition_id}|"
            f"{context.scenario_time_ms}"
        )
        event_id = (
            "dw:"
            + hashlib.sha256(identity.encode("utf-8")).hexdigest()[:24]
            + ":"
            + re.sub(r"[^A-Za-z0-9_.-]+", "_", context.transition_id)[:40]
        )
        event = {
            "event_id": event_id,
            "message_id": message_id,
            "address": address,
            "body": body,
            "timestamp": int(value.get("timestamp", context.scenario_time_ms)),
            "message_type": value.get("message_type", "dm"),
            "sender_class": sender_class,
            "sender_name": sender_name,
            "thread_id": value.get("thread_id"),
            "sender_address": value.get("sender_address"),
            "entity_reference": value.get("entity_reference"),
        }
        expected = {
            "message_id": message_id,
            "address": address,
            "body": body,
            "timestamp": event["timestamp"],
            "direction": "inbox",
            "read": False,
        }
        if value.get("thread_id"):
            expected["thread_id"] = value["thread_id"]
        if value.get("sender_address"):
            expected["sender_address"] = value["sender_address"]
        if value.get("entity_reference"):
            expected["entity_reference"] = value["entity_reference"]
        return event, expected, message_id

    def apply_batch(
        self, mutations: Sequence[MutationRequest], context: MutationContext
    ) -> Mapping[str, Any]:
        event, expected, message_id = self._compile_event(mutations, context)
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._invalidate_snapshot()
        self._broadcast_world_event(event)

        def visible(snapshot: Mapping[str, Any]) -> bool:
            message = snapshot["apps"]["messages"]["messages"].get(message_id)
            return isinstance(message, Mapping) and all(
                message.get(field) == value for field, value in expected.items()
            )

        after = self._wait_for(
            f"Messages event {context.transition_id} provider readback",
            self._read_device_snapshot,
            visible,
        )
        self._cache_snapshot(after)
        return {
            "applied": 1,
            "identity": message_id,
            "verified_via": "adb_content_provider",
            "event_receipt": hashlib.sha256(event["event_id"].encode("utf-8")).hexdigest()[:16],
        }


def create_adapter(
    manifest: ScenarioManifest, *, serial: str, adb_path: str | None = None
) -> MessagesAndroidWorldAdapter:
    return MessagesAndroidWorldAdapter(
        FixedAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            consolidated_snapshot=True,
        ),
        scenario_start_time_ms=manifest.start_time_ms,
        process_runner=subprocess.run,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run a Messages dynamic-world scenario")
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
    print(json.dumps(runner.public_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())
