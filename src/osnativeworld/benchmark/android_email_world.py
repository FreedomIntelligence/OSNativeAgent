"""Evaluator-only Email adapter for opt-in development scenarios.

Uses the existing DynamicMobileWorldRunner contract without changing the frozen
App catalog or any subject runtime. Caller must hold BenchmarkDeviceLease.
"""
from __future__ import annotations

import base64
import copy
import json
import re
import shlex
import subprocess
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output
from .dynamic_world import (
    AndroidWorldMutationAdapter, MutationContext, MutationRequest,
    PublicWorldEvent, WorldExecutionError,
)


class EmailAndroidWorldAdapter(AndroidWorldMutationAdapter):
    PACKAGE = "com.dynamicworld.email"
    AUTHORITY = "com.dynamicworld.email.world"
    REQUIRED_TABLES = frozenset({"messages", "drafts", "attachments", "message_attachments", "operations", "world_events", "deliveries", "state"})
    exposure = "evaluator_only"
    MEASUREMENT_CONTRACT = Path(__file__).resolve().parents[3] / "apps/email/contracts/measurement-contract.json"

    def __init__(self, *, serial: str, adb_path: str = "adb", process_runner=subprocess.run):
        if not re.fullmatch(r"[A-Za-z0-9._:-]+", serial):
            raise ValueError("invalid device serial")
        self.serial = serial
        self.adb_path = adb_path
        self._run = process_runner
        self._last_receipts: list[dict[str, Any]] = []

    def _call(self, method: str, payload: Mapping[str, Any] | None = None) -> dict[str, Any]:
        remote = ["content", "call", "--uri", f"content://{self.AUTHORITY}", "--method", method]
        if payload is not None:
            encoded = base64.b64encode(json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()).decode()
            if len(encoded) > 100_000:
                raise WorldExecutionError("Email control payload exceeds bounded ADB transport; import large files via SAF")
            remote += ["--extra", "payload_b64:s:" + encoded]
        # RESET/mutations are never retried after an ambiguous transport result.
        try:
            result = self._run([self.adb_path, "-s", self.serial, "shell", shlex.join(remote)],
                               text=True, capture_output=True, timeout=30, check=False)
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(f"Email transport failed: {type(exc).__name__}") from exc
        if result.returncode or "Bundle[" not in result.stdout or "Error while accessing provider" in result.stderr:
            raise WorldExecutionError("Email provider call failed: " + (result.stderr or result.stdout)[:700])
        envelope = parse_bundle_output(result.stdout.strip())
        if "json" not in envelope:
            raise WorldExecutionError("Email provider omitted required json envelope")
        try:
            value = json.loads(envelope["json"])
        except (TypeError, ValueError) as exc:
            raise WorldExecutionError("Email provider returned invalid JSON") from exc
        if not isinstance(value, dict) or "error" in value:
            raise WorldExecutionError(f"Email provider operation rejected: {value}")
        return value

    @classmethod
    def canonicalize(cls, raw: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(raw, Mapping):
            raise WorldExecutionError("Email snapshot must be an observed object")
        try:
            contract = json.loads(cls.MEASUREMENT_CONTRACT.read_text(encoding="utf-8"))
            declared_tables = contract["required_tables"]
            declared_fields = contract["required_fields"]
        except (OSError, ValueError, KeyError, TypeError) as exc:
            raise WorldExecutionError("Email measurement contract is missing or unreadable") from exc
        if (not isinstance(declared_tables, list) or
                any(not isinstance(name, str) for name in declared_tables) or
                len(set(declared_tables)) != len(declared_tables) or
                set(declared_tables) != cls.REQUIRED_TABLES or
                not isinstance(declared_fields, dict)):
            raise WorldExecutionError("Email measurement contract disagrees with the admitted snapshot tables")
        missing = cls.REQUIRED_TABLES - raw.keys()
        if missing:
            raise WorldExecutionError(f"Incomplete Email snapshot: missing={sorted(missing)}")
        result = copy.deepcopy(dict(raw))
        for name in cls.REQUIRED_TABLES:
            if not isinstance(raw[name], list):
                raise WorldExecutionError(f"Email snapshot.{name} must be an observed array, including when empty")
            for index, row in enumerate(raw[name]):
                if not isinstance(row, dict):
                    raise WorldExecutionError(f"Email snapshot.{name}[{index}] must be an observed object")

        # The executable contract owns required evidence fields. Empty observed
        # tables have no rows to validate; an existing row cannot omit a field.
        for path, field_type in declared_fields.items():
            if not isinstance(path, str) or not isinstance(field_type, str):
                raise WorldExecutionError("Email measurement contract field declarations must be strings")
            if field_type not in {"string", "string[]", "integer", "array"}:
                raise WorldExecutionError(f"Unsupported Email measurement type {field_type!r} at {path}")
            parts = path.split(".")
            if len(parts) < 3 or parts[:2] != ["apps", "email"] or parts[2] not in cls.REQUIRED_TABLES:
                raise WorldExecutionError(f"Unsupported Email measurement field declaration: {path}")
            table = parts[2]
            if len(parts) == 3:
                cls._validate_measurement_type(raw[table], field_type, path)
            elif len(parts) >= 5 and parts[3] == "<id>":
                for index, row in enumerate(raw[table]):
                    value: Any = row
                    for component in parts[4:]:
                        if not isinstance(value, dict) or component not in value:
                            raise WorldExecutionError(f"Incomplete Email measurement: {path} missing in {table}[{index}]")
                        value = value[component]
                    cls._validate_measurement_type(value, field_type, f"{path} in {table}[{index}]")
            else:
                raise WorldExecutionError(f"Unsupported Email measurement field declaration: {path}")

        if len(raw["state"]) != 1:
            raise WorldExecutionError("Email snapshot must contain exactly one observed state row")
        state = raw["state"][0]
        for name, field_type in {"id": "integer", "account": "string", "revision": "integer", "epoch": "string"}.items():
            if name not in state:
                raise WorldExecutionError(f"Incomplete Email state row: missing {name}")
            cls._validate_measurement_type(state[name], field_type, "apps.email.state." + name)
        if state["id"] != 1 or state["revision"] < 0 or not state["account"] or not state["epoch"]:
            raise WorldExecutionError("Email state row disagrees with the singleton mailbox schema")
        if ("apps.email.messages.<id>.resourceVersion" not in declared_fields or
                declared_fields["apps.email.messages.<id>.resourceVersion"] != "integer"):
            raise WorldExecutionError("Email measurement contract omitted the mailbox revision dependency")
        for index, row in enumerate(raw["messages"]):
            if row["resourceVersion"] < 1 or row["resourceVersion"] > state["revision"]:
                raise WorldExecutionError(f"Email messages[{index}].resourceVersion exceeds or disagrees with observed state.revision")
        result["state_rows"] = result["state"]
        result["state"] = copy.deepcopy(raw["state"][0])
        for name in ("messages", "drafts", "attachments"):
            rows: dict[str, Any] = {}
            for row in raw[name]:
                if "id" not in row or not isinstance(row["id"], str) or not row["id"]:
                    raise WorldExecutionError(f"Email snapshot.{name} row omitted identity")
                if row["id"] in rows:
                    raise WorldExecutionError(f"Duplicate Email identity in {name}")
                rows[row["id"]] = copy.deepcopy(row)
            result[name + "_rows"] = result[name]
            result[name] = rows
        return {"apps": {"email": result}}

    @staticmethod
    def _validate_measurement_type(value: Any, field_type: str, path: str) -> None:
        predicates = {
            "string": lambda item: isinstance(item, str),
            "string[]": lambda item: isinstance(item, list) and all(isinstance(part, str) for part in item),
            "integer": lambda item: isinstance(item, int) and not isinstance(item, bool),
            "array": lambda item: isinstance(item, list),
        }
        if field_type not in predicates:
            raise WorldExecutionError(f"Unsupported Email measurement type {field_type!r} at {path}")
        if not predicates[field_type](value):
            raise WorldExecutionError(f"Email measurement {path} must be {field_type}")

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or set(apps) != {"email"} or not isinstance(apps["email"], Mapping):
            raise WorldExecutionError("Email development RESET requires exactly apps.email")
        self._call("reset", apps["email"])
        self._last_receipts = []
        return {"reset": True, "snapshot": self.snapshot()}

    @staticmethod
    def compile_event(mutation: MutationRequest, context: MutationContext, index: int) -> dict[str, Any]:
        parts = mutation.target.split(".")
        if len(parts) != 4 or parts[:3] != ["apps", "email", "messages"] or not re.fullmatch(r"[A-Za-z0-9_-]{1,160}", parts[3]):
            raise WorldExecutionError("Email mutation target must identify apps.email.messages.<id>")
        message_id = parts[3]
        event = {"eventId": f"{context.episode_id}:{context.transition_id}:{index}",
                 "logicalTime": context.scenario_time_ms, "messageId": message_id}
        if mutation.operation == "delete":
            if mutation.arguments:
                raise WorldExecutionError("Email delete accepts no arguments")
            event["type"] = "delete_message"
        elif mutation.operation in {"set", "merge"}:
            if set(mutation.arguments) != {"value"} or not isinstance(mutation.arguments["value"], Mapping):
                raise WorldExecutionError("Email set/merge requires one object-valued value")
            message = dict(mutation.arguments["value"])
            if "id" in message and message["id"] != message_id:
                raise WorldExecutionError("Email message identity conflicts with mutation target")
            message["id"] = message_id
            event.update(type="receive_message" if mutation.operation == "set" else "upsert_message", message=message)
        else:
            raise WorldExecutionError("Email adapter supports only set, merge and delete message mutations")
        return event

    def apply_batch(self, mutations: Sequence[MutationRequest], context: MutationContext) -> Mapping[str, Any]:
        # Validate the complete batch before making its first device write.
        events = [self.compile_event(item, context, index) for index, item in enumerate(mutations)]
        receipts = [self._call("apply_event", event) for event in events]
        self._last_receipts = receipts
        return {"receipts": receipts, "snapshot": self.snapshot(), "atomic_batch": False}

    def emit_public_event(self, event: PublicWorldEvent, context: MutationContext) -> Mapping[str, Any]:
        if event.surface != "android.notification" or event.source != self.PACKAGE or event.event_type != "email_received":
            raise WorldExecutionError("Email public event must refer to its ordinary incoming-mail notification")
        if not self._last_receipts:
            raise WorldExecutionError("Email notification has no associated mutation receipt")
        # Publication happens inside the App after commit, never through an oracle tool.
        result = self._run([self.adb_path, "-s", self.serial, "shell", "dumpsys", "notification", "--noredact"],
                           text=True, capture_output=True, timeout=15, check=False)
        message_id = event.payload.get("messageId")
        if result.returncode or self.PACKAGE not in result.stdout or (message_id and f"email:{message_id}" not in result.stdout):
            raise WorldExecutionError("App-owned Email notification was not observed")
        return {"observed": True, "surface": "notification", "source": self.PACKAGE}

    def snapshot(self) -> Mapping[str, Any]:
        return self.canonicalize(self._call("snapshot"))

    def public_query_for_acceptance(self, function: str, arguments: Mapping[str, Any]) -> Mapping[str, Any]:
        """Test-only domain path, never model discovery or an AppFunction parity claim."""
        return self._call("test_execute", {"function": function, "args": arguments})
