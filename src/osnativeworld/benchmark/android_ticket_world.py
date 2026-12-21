from __future__ import annotations

import argparse
import base64
import binascii
import copy
import hashlib
import json
import os
import re
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output

from .adb_read_recovery import run_readback_command
from .android_framework_time import (
    synchronize_android_framework_time,
    validate_android_timezone,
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


_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_ROW_SPLIT_RE = re.compile(r",\s+(?=[A-Za-z_][A-Za-z0-9_]*=)")
_TRIP_INTEGER_FIELDS = {
    "depart_ts",
    "arrive_ts",
    "duration_min",
    "stops",
    "seats_left",
    "delay_min",
    "resource_version",
    "last_updated_at",
}
_TRIP_FLOAT_FIELDS = {"price"}
_ORDER_INTEGER_FIELDS = {"depart_ts", "traveler_count", "created_at", "updated_at"}
_ORDER_FLOAT_FIELDS = {"price", "unit_price"}
_MUTABLE_TRIP_FIELDS = {
    "service_status",
    "delay_min",
    "terminal",
    "arrival_terminal",
    "seats_left",
    "price",
    "depart_ts",
    "arrive_ts",
    "status_reason",
}
_WORLD_EVENT_FIELD_NAMES = {
    "service_status": "status",
    "delay_min": "delay_min",
    "terminal": "terminal",
    "arrival_terminal": "arrival_terminal",
    "seats_left": "seats_left",
    "price": "price",
    "depart_ts": "depart_ts",
    "arrive_ts": "arrive_ts",
    "status_reason": "reason",
}


def _canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _state_hash(value: Mapping[str, Any]) -> str:
    return hashlib.sha256(_canonical_json(value).encode("utf-8")).hexdigest()


def _b64_json(value: Mapping[str, Any]) -> str:
    raw = _canonical_json(value).encode("utf-8")
    return base64.b64encode(raw).decode("ascii")


def _coerce_scalar(value: str) -> Any:
    stripped = value.strip()
    if stripped in {"NULL", "null"}:
        return None
    return stripped


def _parse_content_rows(output: str) -> list[dict[str, Any]]:
    """Parse the stable ``content query`` row format used by Android shell.

    Values are deliberately left as strings here.  Each canonical provider
    contract owns its column types and converts them below; this parser is not
    a generic ContentProvider interface.
    """

    rows: list[dict[str, Any]] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line.startswith("Row:"):
            continue
        try:
            payload = line.split(" ", 2)[2]
        except IndexError as exc:
            raise WorldExecutionError(f"malformed content query row: {line[:200]}") from exc
        row: dict[str, Any] = {}
        for field in _ROW_SPLIT_RE.split(payload):
            if "=" not in field:
                raise WorldExecutionError(f"malformed content query field: {field[:200]}")
            key, value = field.split("=", 1)
            row[key.strip()] = _coerce_scalar(value)
        rows.append(row)
    return rows


def _convert_columns(
    row: Mapping[str, Any],
    *,
    integer_fields: set[str],
    float_fields: set[str],
) -> dict[str, Any]:
    converted = dict(row)
    for key in integer_fields:
        value = converted.get(key)
        if value is not None:
            try:
                converted[key] = int(str(value))
            except ValueError as exc:
                raise WorldExecutionError(f"provider returned non-integer {key}: {value!r}") from exc
    for key in float_fields:
        value = converted.get(key)
        if value is not None:
            try:
                converted[key] = float(str(value))
            except ValueError as exc:
                raise WorldExecutionError(f"provider returned non-number {key}: {value!r}") from exc
    return converted


@dataclass(frozen=True)
class TicketAndroidWorldConfig:
    """Fixed evaluator-side Android transport configuration.

    There is intentionally no configurable action, package, component, URI,
    or shell fragment.  A different protected App contract (for example a
    future Calendar WORLD_EVENT receiver) should get a separate adapter rather
    than widening this one into a generic ADB or App-database tool.
    """

    serial: str = "emulator-5554"
    adb_path: str | None = None
    task_id: str = "dynamic_ticket_world"
    episode_id: str = "ticket_episode"
    scenario_start_time_ms: int = 0
    command_timeout_s: float = 10.0
    readback_timeout_s: float = 12.0
    poll_interval_s: float = 0.2
    snapshot_cache_ttl_s: float = 0.5
    max_output_chars: int = 2_000_000
    timezone: str | None = None
    synchronize_framework_clock: bool = False
    consolidated_snapshot: bool = False


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class TicketAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Project a Dynamic Mobile World transition through Android OS surfaces.

    This class belongs to the benchmark/evaluator plane.  It is never
    registered in the Agent ToolGateway.  Its only write paths are the fixed
    Ticket RESET and WORLD_EVENT receivers, invoked directly through ADB.
    Ground-truth verification reads the canonical provider, while Agent-visible
    delivery is verified from the real Android notification service.  The
    adapter never sends a direct prompt or oracle payload to the Agent.
    """

    exposure = "evaluator_only"

    PACKAGE = "com.dynamicworld.ticketbooking"
    RESET_ACTION = "com.dynamicworld.ticketbooking.RESET"
    RESET_COMPONENT = (
        "com.dynamicworld.ticketbooking/"
        "com.dynamicworld.ticketbooking.receiver.CommandReceiver"
    )
    WORLD_EVENT_ACTION = "com.dynamicworld.ticketbooking.WORLD_EVENT"
    WORLD_EVENT_COMPONENT = (
        "com.dynamicworld.ticketbooking/"
        "com.dynamicworld.ticketbooking.receiver.WorldEventReceiver"
    )
    PROVIDER_AUTHORITY = "com.dynamicworld.ticketbooking.provider"
    NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"
    PAYMENT_PACKAGE = "com.dynamicworld.payment"
    PAYMENT_RESET_ACTION = "com.dynamicworld.payment.RESET"
    PAYMENT_TIME_ADVANCE_ACTION = "com.dynamicworld.payment.TIME_ADVANCE"
    PAYMENT_COMMAND_COMPONENT = (
        "com.dynamicworld.payment/"
        "com.dynamicworld.payment.receiver.CommandReceiver"
    )
    PAYMENT_PROVIDER_AUTHORITY = "com.dynamicworld.payment.provider"

    def __init__(
        self,
        config: TicketAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or TicketAndroidWorldConfig()
        if not _SERIAL_RE.fullmatch(self.config.serial):
            raise ValueError("ADB serial contains unsupported characters")
        if self.config.command_timeout_s <= 0 or self.config.readback_timeout_s <= 0:
            raise ValueError("ADB and readback timeouts must be positive")
        if self.config.poll_interval_s < 0:
            raise ValueError("poll_interval_s must be non-negative")
        if self.config.snapshot_cache_ttl_s < 0:
            raise ValueError("snapshot_cache_ttl_s must be non-negative")
        validate_android_timezone(self.config.timezone)
        self._adb_path = self.config.adb_path or self._resolve_adb_path()
        self._process_runner = process_runner
        self._private_state: dict[str, Any] = {}
        self._notification_baselines: dict[str, str] = {}
        self._snapshot_cache: dict[str, Any] | None = None
        self._snapshot_cache_at = 0.0

    @staticmethod
    def _resolve_adb_path() -> str:
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        if sdk:
            candidate = Path(sdk) / "platform-tools" / "adb"
            if candidate.exists():
                return str(candidate)
        return "adb"

    def _invoke(
        self, arguments: Sequence[str], *, timeout_s: float | None = None,
        read_only: bool = False,
    ) -> str:
        command = [self._adb_path, "-s", self.config.serial, *arguments]
        try:
            completed = run_readback_command(
                self._process_runner,
                command,
                timeout_s=timeout_s or self.config.command_timeout_s,
                read_only=read_only,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(f"fixed ADB operation failed: {type(exc).__name__}: {exc}") from exc
        stdout = completed.stdout or ""
        stderr = completed.stderr or ""
        if len(stdout) + len(stderr) > self.config.max_output_chars:
            raise WorldExecutionError("fixed ADB operation exceeded bounded output limit")
        if completed.returncode != 0:
            detail = (stderr or stdout).strip().replace("\n", " ")[:500]
            raise WorldExecutionError(
                f"fixed ADB operation returned {completed.returncode}: {detail}"
            )
        if "ticket_snapshot_v1" in arguments and "Bundle[" not in stdout:
            # Android's content CLI can exit zero on provider-access errors.
            # Keep this a transport failure, with its stderr, rather than
            # reporting a corrupt database snapshot. Never replay APPLY here.
            diagnostics = {
                "returncode": completed.returncode,
                "stdout_chars": len(stdout),
                "stderr_chars": len(stderr),
                "stdout_sha256": hashlib.sha256(stdout.encode("utf-8")).hexdigest(),
                "stderr_sha256": hashlib.sha256(stderr.encode("utf-8")).hexdigest(),
                "detail": (stderr or stdout).strip().replace("\n", " ")[:500],
            }
            raise WorldExecutionError(
                "Ticket snapshot transport returned no Bundle: "
                + json.dumps(diagnostics, ensure_ascii=False, sort_keys=True)
            )
        return stdout

    def _ensure_device_and_app(self) -> None:
        state = self._invoke(("get-state",)).strip()
        if state != "device":
            raise WorldExecutionError(f"ADB device is not ready: {state!r}")
        package_path = self._invoke(("shell", "pm", "path", self.PACKAGE)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(f"TicketBooking is not installed on {self.config.serial}")
        payment_path = self._invoke(
            ("shell", "pm", "path", self.PAYMENT_PACKAGE)
        ).strip()
        if not payment_path.startswith("package:"):
            raise WorldExecutionError(f"Payment is not installed on {self.config.serial}")
        # API 33+ requires a runtime grant before the App can expose a real OS
        # notification.  This is a fixed package/permission pair, not a shell
        # capability exposed to the model.
        self._invoke(
            ("shell", "pm", "grant", self.PACKAGE, self.NOTIFICATION_PERMISSION)
        )

    def _broadcast_reset(self, seed: Mapping[str, Any]) -> None:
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

    def _payment_companion_seed(
        self, initial_state: Mapping[str, Any]
    ) -> dict[str, Any]:
        # Import lazily because the shared fixed Android adapter imports the
        # Ticket row parser; a module-level import would create a cycle.
        from .android_payment_world import PaymentAndroidWorldAdapter

        apps = initial_state.get("apps")
        payment = apps.get("payment", {}) if isinstance(apps, Mapping) else {}
        return PaymentAndroidWorldAdapter._seed(
            {"apps": {"payment": copy.deepcopy(payment)}},
            self.config.task_id,
            self.config.episode_id,
            self.config.scenario_start_time_ms,
        )

    def _reset_payment_companion(
        self, initial_state: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        seed = self._payment_companion_seed(initial_state)
        self._invoke(("shell", "am", "force-stop", self.PAYMENT_PACKAGE))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.PAYMENT_COMMAND_COMPONENT,
                "-a",
                self.PAYMENT_RESET_ACTION,
                "--es",
                "task_seed_b64",
                _b64_json(seed),
            )
        )

        expected_method_ids = {
            str(item["method_id"])
            for item in seed["initialState"]["payment_methods"]
        }
        expected_payment_ids = {
            str(item["payment_id"])
            for item in seed["initialState"]["settled_payments"]
        }

        def visible(_: object) -> bool:
            state = {
                str(row["key"]): row.get("value")
                for row in self._query_payment_provider("state")
                if row.get("key") is not None
            }
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and state.get("logical_time_ms")
                == str(self.config.scenario_start_time_ms)
                and {
                    str(row["method_id"])
                    for row in self._query_payment_provider("methods")
                    if row.get("method_id")
                }
                == expected_method_ids
                and {
                    str(row["payment_id"])
                    for row in self._query_payment_provider("payments")
                    if row.get("payment_id")
                }
                == expected_payment_ids
            )

        self._wait_for("Payment companion RESET provider readback", lambda: None, visible)
        return seed

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        framework_state = synchronize_android_framework_time(
            self._invoke,
            timezone=self.config.timezone,
            synchronize_clock=self.config.synchronize_framework_clock,
            scenario_time_ms=scenario_time_ms,
        )
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.PAYMENT_COMMAND_COMPONENT,
                "-a",
                self.PAYMENT_TIME_ADVANCE_ACTION,
                "--el",
                "scenario_time_ms",
                str(scenario_time_ms),
            )
        )

        def visible(_: object) -> bool:
            state = {
                str(row["key"]): row.get("value")
                for row in self._query_payment_provider("state")
                if row.get("key") is not None
            }
            return state.get("logical_time_ms") == str(scenario_time_ms)

        self._wait_for(
            "Payment companion scenario-time provider readback",
            lambda: None,
            visible,
        )
        return {
            "payment": {"scenario_time_ms": scenario_time_ms},
            "framework_state": framework_state,
        }

    def _broadcast_world_event(self, event: Mapping[str, Any]) -> None:
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.WORLD_EVENT_COMPONENT,
                "-a",
                self.WORLD_EVENT_ACTION,
                "--es",
                "event_b64",
                _b64_json(event),
            )
        )

    def _query_provider(self, path: str) -> list[dict[str, Any]]:
        if path not in {"trips", "orders", "order_travelers", "audit", "state"}:
            raise AssertionError("Ticket provider path is not allowlisted")
        output = self._invoke(
            (
                "shell",
                "content",
                "query",
                "--uri",
                f"content://{self.PROVIDER_AUTHORITY}/{path}",
            ),
            read_only=True,
        )
        return _parse_content_rows(output)

    def _read_consolidated_snapshot(self) -> Mapping[str, Any]:
        output = self._invoke(
            (
                "shell", "content", "call", "--uri",
                f"content://{self.PROVIDER_AUTHORITY}", "--method", "ticket_snapshot_v1",
            ),
            read_only=True,
        )
        required = {
            "trips", "orders", "audit", "state", "profiles", "disruptions",
            "order_travelers",
        }
        envelope: dict[str, Any] = {}
        try:
            envelope = parse_bundle_output(output.strip())
            if (
                envelope.get("ok") is not True
                or envelope.get("schema_version") != 1
                or envelope.get("consistency_class") != "room_atomic"
                or envelope.get("episode_id") != self.config.episode_id
            ):
                raise ValueError("unexpected Ticket snapshot envelope")
            decoded = json.loads(
                base64.b64decode(
                    str(envelope["snapshot_b64"]), validate=True,
                ).decode("utf-8")
            )
        except (KeyError, TypeError, ValueError, UnicodeDecodeError, binascii.Error) as exc:
            # The World runner retains str(error), not the Python exception
            # chain. Preserve enough metadata to diagnose the failed read
            # without logging the snapshot's private records or accepting it.
            diagnostics = {
                "cause": type(exc).__name__,
                "detail": str(exc)[:240],
                "response_sha256": hashlib.sha256(output.encode("utf-8")).hexdigest(),
                "response_chars": len(output),
                "envelope_keys": sorted(envelope),
                "ok": envelope.get("ok"),
                "schema_version": envelope.get("schema_version"),
                "consistency_class": envelope.get("consistency_class"),
                "episode_matches": envelope.get("episode_id") == self.config.episode_id,
                "provider_error": str(envelope.get("error", ""))[:240],
            }
            raise WorldExecutionError(
                "Ticket consolidated provider snapshot is malformed: "
                + json.dumps(diagnostics, ensure_ascii=False, sort_keys=True)
            ) from exc
        if (
            not isinstance(decoded, Mapping)
            or set(decoded) != required
            or not all(isinstance(decoded[key], list) for key in required)
        ):
            raise WorldExecutionError("Ticket consolidated provider snapshot has an invalid schema")
        return decoded

    @staticmethod
    def _legacy_content_rows(rows: Any) -> list[dict[str, Any]]:
        if not isinstance(rows, list) or not all(isinstance(row, Mapping) for row in rows):
            raise WorldExecutionError("Ticket consolidated provider surface is malformed")
        return [
            {
                str(key): (
                    None if value is None
                    else str(float(value)) if key == "settled_amount"
                    else "1" if value is True
                    else "0" if value is False
                    else value if isinstance(value, str)
                    else str(value)
                )
                for key, value in row.items()
            }
            for row in rows
        ]

    def _query_payment_provider(self, path: str) -> list[dict[str, Any]]:
        if path not in {"methods", "payments", "state"}:
            raise AssertionError("Ticket payment companion path is not allowlisted")
        output = self._invoke(
            (
                "shell",
                "content",
                "query",
                "--uri",
                f"content://{self.PAYMENT_PROVIDER_AUTHORITY}/{path}",
            ),
            read_only=True,
        )
        return _parse_content_rows(output)

    def _notification_dump(self) -> str:
        return self._invoke(("shell", "dumpsys", "notification", "--noredact"))

    def _read_device_snapshot(self) -> dict[str, Any]:
        consolidated = (
            self._read_consolidated_snapshot()
            if self.config.consolidated_snapshot
            else None
        )

        def rows(path: str) -> list[dict[str, Any]]:
            if consolidated is None:
                return self._query_provider(path)
            return self._legacy_content_rows(consolidated[path])

        trips = [
            _convert_columns(
                row,
                integer_fields=_TRIP_INTEGER_FIELDS,
                float_fields=_TRIP_FLOAT_FIELDS,
            )
            for row in rows("trips")
        ]
        orders = [
            _convert_columns(
                row,
                integer_fields=_ORDER_INTEGER_FIELDS,
                float_fields=_ORDER_FLOAT_FIELDS,
            )
            for row in rows("orders")
        ]
        orders_by_trip: dict[str, list[dict[str, Any]]] = {}
        # Preserve the App's real per-passenger rows, including an observed
        # empty table. Never synthesize passengers from the order header.
        order_travelers = [
            _convert_columns(row, integer_fields={"position", "created_at"}, float_fields=set())
            for row in rows("order_travelers")
        ]
        for order in orders:
            trip_id = order.get("trip_id")
            if trip_id is None:
                continue
            orders_by_trip.setdefault(str(trip_id), []).append(copy.deepcopy(order))
        audit = [
            _convert_columns(row, integer_fields={"timestamp"}, float_fields=set())
            for row in rows("audit")
        ]
        state_rows = rows("state")
        state = {
            str(row["key"]): row.get("value")
            for row in state_rows
            # reset_generation is an App-internal ABA/fencing token.  It must
            # change on every reset so stale in-process work cannot commit,
            # but it is not part of the semantic mobile world.  Keeping it in
            # canonical readback made identical product-baseline provisions
            # hash differently.
            if row.get("key") is not None and row.get("key") != "reset_generation"
        }
        payment_rows = self._query_payment_provider("payments")
        payments = {
            str(row["payment_id"]): row
            for row in payment_rows
            if row.get("payment_id")
        }
        payment_methods: dict[str, dict[str, Any]] = {}
        for raw in self._query_payment_provider("methods"):
            row = _convert_columns(
                raw,
                integer_fields={"version", "created_at", "updated_at"},
                float_fields=set(),
            )
            method_id = row.get("method_id")
            if not isinstance(method_id, str) or not method_id.strip():
                raise WorldExecutionError(
                    "Payment companion provider returned malformed method_id"
                )
            row["is_default"] = str(row.get("is_default", "0")).lower() in {
                "1",
                "true",
            }
            payment_methods[method_id] = row
        return {
            "apps": {
                "ticket": {
                    "trips": {
                        str(row["trip_id"]): row
                        for row in trips
                        if row.get("trip_id") is not None
                    },
                    "orders": {
                        str(row["order_id"]): row
                        for row in orders
                        if row.get("order_id") is not None
                    },
                    # Dynamic order ids are intentionally App-owned.  These
                    # evaluator-only canonical views let task verifiers bind
                    # the observed effect to a trip without guessing UUIDs or
                    # exposing a privileged order API to either Agent.
                    "orders_by_trip": orders_by_trip,
                    "order_travelers": order_travelers,
                    "latest_order": copy.deepcopy(orders[0]) if orders else None,
                    "audit": audit,
                    "state": state,
                },
                "payment": {
                    "methods": payment_methods,
                    "payments": payments,
                },
            }
        }

    def _cache_snapshot(self, snapshot: Mapping[str, Any]) -> dict[str, Any]:
        cached = copy.deepcopy(dict(snapshot))
        self._snapshot_cache = cached
        self._snapshot_cache_at = time.monotonic()
        return copy.deepcopy(cached)

    def _invalidate_snapshot(self) -> None:
        self._snapshot_cache = None
        self._snapshot_cache_at = 0.0

    def _wait_for(
        self,
        description: str,
        read: Callable[[], Any],
        predicate: Callable[[Any], bool],
    ) -> Any:
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: Any = None
        while True:
            last = read()
            if predicate(last):
                return last
            if time.monotonic() >= deadline:
                preview = repr(last)[:500]
                raise WorldExecutionError(f"timed out waiting for {description}; last={preview}")
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    @staticmethod
    def _ticket_seed(
        initial_state: Mapping[str, Any],
        task_id: str,
        episode_id: str,
        scenario_time_ms: int,
    ) -> dict[str, Any]:
        if scenario_time_ms <= 0:
            raise WorldExecutionError(
                "Ticket RESET requires the manifest scenario start time"
            )
        unsupported_roots = set(str(key) for key in initial_state) - {
            "apps",
            "evaluator_private",
        }
        if unsupported_roots:
            raise WorldExecutionError(
                "Ticket Android adapter cannot claim unsupported world roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("ticket"), Mapping):
            raise WorldExecutionError("Ticket Android world requires initial_state.apps.ticket")
        unsupported_apps = set(str(key) for key in apps) - {"ticket", "payment"}
        if unsupported_apps:
            raise WorldExecutionError(
                "Ticket Android adapter cannot claim state for other Apps: "
                + ", ".join(sorted(unsupported_apps))
            )
        ticket = dict(apps["ticket"])
        unsupported_ticket_fields = set(str(key) for key in ticket) - {"trips", "orders"}
        if unsupported_ticket_fields:
            raise WorldExecutionError(
                "Ticket RESET does not support initial fields: "
                + ", ".join(sorted(unsupported_ticket_fields))
            )
        trips = TicketAndroidWorldAdapter._seed_collection(ticket.get("trips", {}), "trip_id")
        orders = TicketAndroidWorldAdapter._seed_collection(ticket.get("orders", {}), "order_id")
        required = {"trip_id", "mode", "carrier", "origin", "destination", "price"}
        normalized_trips: list[dict[str, Any]] = []
        for index, trip in enumerate(trips):
            missing = sorted(required - set(trip))
            if missing:
                raise WorldExecutionError(
                    f"initial Ticket trip {index} is missing fields: {', '.join(missing)}"
                )
            normalized = dict(trip)
            if "service_status" in normalized:
                normalized["status"] = normalized.pop("service_status")
            normalized_trips.append(normalized)
        return {
            "taskId": task_id,
            "episodeId": episode_id,
            "scenarioTimeMs": scenario_time_ms,
            "initialState": {"trips": normalized_trips, "orders": orders},
        }

    @staticmethod
    def _seed_collection(raw: Any, identity_field: str) -> list[dict[str, Any]]:
        if raw is None:
            return []
        if isinstance(raw, Mapping):
            result: list[dict[str, Any]] = []
            for identity, value in raw.items():
                if not isinstance(value, Mapping):
                    raise WorldExecutionError(f"{identity_field} collection values must be objects")
                item = copy.deepcopy(dict(value))
                item.setdefault(identity_field, str(identity))
                if str(item[identity_field]) != str(identity):
                    raise WorldExecutionError(
                        f"{identity_field} key/value mismatch: {identity!r} != {item[identity_field]!r}"
                    )
                result.append(item)
            return result
        if isinstance(raw, Sequence) and not isinstance(raw, (str, bytes)):
            if not all(isinstance(item, Mapping) for item in raw):
                raise WorldExecutionError(f"{identity_field} collection items must be objects")
            return [copy.deepcopy(dict(item)) for item in raw]
        raise WorldExecutionError(f"{identity_field} collection must be an object or array")

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        seed = self._ticket_seed(
            initial_state,
            self.config.task_id,
            self.config.episode_id,
            self.config.scenario_start_time_ms,
        )
        framework_state = synchronize_android_framework_time(
            self._invoke,
            timezone=self.config.timezone,
            synchronize_clock=self.config.synchronize_framework_clock,
            scenario_time_ms=self.config.scenario_start_time_ms,
        )
        self._private_state = (
            {"evaluator_private": copy.deepcopy(initial_state["evaluator_private"])}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )
        self._notification_baselines.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        payment_seed = self._reset_payment_companion(initial_state)
        expected_trip_ids = {
            str(item["trip_id"]) for item in seed["initialState"]["trips"]
        }
        expected_order_ids = {
            str(item["order_id"])
            for item in seed["initialState"]["orders"]
            if item.get("order_id") is not None
        }
        expected_method_ids = {
            str(item["method_id"])
            for item in payment_seed["initialState"]["payment_methods"]
        }
        expected_payment_ids = {
            str(item["payment_id"])
            for item in payment_seed["initialState"]["settled_payments"]
        }
        expected_trips = {
            str(item["trip_id"]): {
                "service_status" if field == "status" else field: value
                for field, value in item.items()
                if value is not None
            }
            for item in seed["initialState"]["trips"]
        }

        def reset_visible(snapshot: Mapping[str, Any]) -> bool:
            ticket = snapshot["apps"]["ticket"]
            state = ticket["state"]
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and set(ticket["trips"]) == expected_trip_ids
                # Object presence is insufficient: RESET must preserve the
                # declared public facts, including distinct arrival terminals.
                and all(
                    all(ticket["trips"][trip_id].get(field) == value
                        for field, value in declared.items())
                    for trip_id, declared in expected_trips.items()
                )
                and set(ticket["orders"]) == expected_order_ids
                and set(snapshot["apps"]["payment"]["methods"])
                == expected_method_ids
                and set(snapshot["apps"]["payment"]["payments"])
                == expected_payment_ids
            )

        snapshot = self._wait_for(
            "Ticket RESET provider readback",
            self._read_device_snapshot,
            reset_visible,
        )
        self._cache_snapshot(snapshot)
        complete_snapshot = {**snapshot, **copy.deepcopy(self._private_state)}
        materialized_base = copy.deepcopy(snapshot)
        for app_state in materialized_base.get("apps", {}).values():
            if isinstance(app_state, dict):
                app_state.pop("state", None)
                app_state.pop("audit", None)
        return {
            "transport": "adb_fixed_ticket_contract",
            "verified_via": "adb_content_provider",
            "trip_count": len(snapshot["apps"]["ticket"]["trips"]),
            "order_count": len(snapshot["apps"]["ticket"]["orders"]),
            "payment_method_count": len(snapshot["apps"]["payment"]["methods"]),
            "framework_state": framework_state,
            "materialized_base_state_sha256": _state_hash(materialized_base),
            "state_hash": _state_hash(complete_snapshot),
        }

    @staticmethod
    def _parse_trip_target(target: str) -> tuple[str, str | None]:
        parts = target.split(".")
        if len(parts) == 4 and parts[:3] == ["apps", "ticket", "trips"]:
            return parts[3], None
        if len(parts) == 5 and parts[:3] == ["apps", "ticket", "trips"]:
            return parts[3], parts[4]
        raise WorldExecutionError(
            "Ticket world mutations must target apps.ticket.trips.<trip_id>"
            " or one allowlisted mutable field"
        )

    def _compile_world_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], dict[str, Any]]:
        if not mutations:
            raise WorldExecutionError("Ticket world transition has no mutations")
        ticket_trips = snapshot["apps"]["ticket"]["trips"]
        trip_id: str | None = None
        candidate: dict[str, Any] | None = None
        changed_fields: set[str] = set()
        for mutation in mutations:
            current_trip_id, field = self._parse_trip_target(mutation.target)
            if trip_id is not None and current_trip_id != trip_id:
                raise WorldExecutionError(
                    "one Ticket transition may update exactly one trip; split multi-trip changes"
                )
            trip_id = current_trip_id
            if current_trip_id not in ticket_trips:
                raise WorldExecutionError(f"Ticket trip does not exist: {current_trip_id}")
            if candidate is None:
                candidate = copy.deepcopy(dict(ticket_trips[current_trip_id]))
            if mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - _MUTABLE_TRIP_FIELDS
                if unsupported:
                    raise WorldExecutionError(
                        "Ticket WORLD_EVENT cannot mutate fields: "
                        + ", ".join(sorted(unsupported))
                    )
                candidate.update(copy.deepcopy(updates))
                changed_fields.update(updates)
            elif mutation.operation == "set" and field in _MUTABLE_TRIP_FIELDS:
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                candidate[field] = copy.deepcopy(mutation.arguments["value"])
                changed_fields.add(field)
            elif mutation.operation == "increment" and field in _MUTABLE_TRIP_FIELDS:
                amount = mutation.arguments.get("amount", 1)
                current = candidate.get(field)
                if not isinstance(current, (int, float)) or not isinstance(amount, (int, float)):
                    raise WorldExecutionError(f"Ticket increment requires numeric field: {field}")
                candidate[field] = current + amount
                changed_fields.add(field)
            else:
                raise WorldExecutionError(
                    f"Ticket WORLD_EVENT does not support {mutation.operation} at {mutation.target}"
                )
        assert trip_id is not None and candidate is not None
        for field in ("delay_min", "seats_left", "price"):
            value = candidate.get(field)
            if isinstance(value, (int, float)) and value < 0:
                raise WorldExecutionError(f"Ticket WORLD_EVENT {field} cannot be negative")
        depart = candidate.get("depart_ts")
        arrive = candidate.get("arrive_ts")
        if isinstance(depart, int) and isinstance(arrive, int) and arrive <= depart:
            raise WorldExecutionError("Ticket WORLD_EVENT arrive_ts must be after depart_ts")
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
        event: dict[str, Any] = {
            "event_id": event_id,
            "event_type": "scenario_transition",
            "trip_id": trip_id,
            "occurred_at": context.scenario_time_ms,
        }
        expected: dict[str, Any] = {}
        for field in sorted(changed_fields):
            event[_WORLD_EVENT_FIELD_NAMES[field]] = candidate.get(field)
            expected[field] = candidate.get(field)
        return event, expected

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        before = self.snapshot()
        event, expected = self._compile_world_event(mutations, context, before)
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._invalidate_snapshot()
        self._broadcast_world_event(event)
        ledger_key = f"world_event:{event['event_id']}"
        trip_id = str(event["trip_id"])

        def event_visible(snapshot: Mapping[str, Any]) -> bool:
            ticket = snapshot["apps"]["ticket"]
            trip = ticket["trips"].get(trip_id)
            if not isinstance(trip, Mapping) or ledger_key not in ticket["state"]:
                return False
            return all(trip.get(field) == value for field, value in expected.items())

        after = self._wait_for(
            f"Ticket WORLD_EVENT {context.transition_id} provider readback",
            self._read_device_snapshot,
            event_visible,
        )
        self._cache_snapshot(after)
        trip = after["apps"]["ticket"]["trips"][trip_id]
        return {
            "applied": len(mutations),
            "trip_id": trip_id,
            "resource_version": trip.get("resource_version"),
            "verified_via": "adb_content_provider",
            "event_receipt": hashlib.sha256(str(event["event_id"]).encode("utf-8")).hexdigest()[:16],
        }

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if event.surface != "android.notification":
            raise WorldExecutionError(
                "Ticket Android adapter currently supports only App-originated notification events; "
                "add a separate fixed-contract adapter for other Android surfaces"
            )
        if event.source != self.PACKAGE:
            raise WorldExecutionError(
                f"Ticket notification source must be {self.PACKAGE}, got {event.source}"
            )
        baseline = self._notification_baselines.get(context.transition_id)
        if baseline is None:
            raise WorldExecutionError("notification verification has no matching world mutation")
        expected_text = [
            str(event.payload[key])
            for key in ("channel", "title", "text")
            if isinstance(event.payload.get(key), str) and event.payload[key]
        ]

        def notification_visible(output: str) -> bool:
            return (
                output != baseline
                and self.PACKAGE in output
                and all(text in output for text in expected_text)
            )

        output = self._wait_for(
            f"Ticket notification for {context.transition_id}",
            self._notification_dump,
            notification_visible,
        )
        return {
            "delivered": True,
            "surface": event.surface,
            "verified_via": "android_notification_service",
            "notification_dump_hash": hashlib.sha256(output.encode("utf-8")).hexdigest(),
        }

    def snapshot(self) -> Mapping[str, Any]:
        now = time.monotonic()
        if (
            self._snapshot_cache is not None
            and now - self._snapshot_cache_at <= self.config.snapshot_cache_ttl_s
        ):
            snapshot = copy.deepcopy(self._snapshot_cache)
        else:
            snapshot = self._cache_snapshot(self._read_device_snapshot())
        snapshot.update(copy.deepcopy(self._private_state))
        return snapshot


def _build_adapter(manifest: ScenarioManifest, args: argparse.Namespace) -> TicketAndroidWorldAdapter:
    return TicketAndroidWorldAdapter(
        TicketAndroidWorldConfig(
            serial=args.serial,
            adb_path=args.adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_start_time_ms=manifest.start_time_ms,
            readback_timeout_s=args.readback_timeout,
            timezone=manifest.initialization.timezone,
            synchronize_framework_clock=(
                "android.system.wall_clock" in manifest.initialization.framework_surfaces
            ),
            consolidated_snapshot=True,
        )
    )


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> TicketAndroidWorldAdapter:
    """Public factory used by the agent-agnostic episode orchestrator."""

    return TicketAndroidWorldAdapter(
        TicketAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_start_time_ms=manifest.start_time_ms,
            timezone=manifest.initialization.timezone,
            synchronize_framework_clock=(
                "android.system.wall_clock" in manifest.initialization.framework_surfaces
            ),
            consolidated_snapshot=True,
        )
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Dynamic Mobile World scenario on TicketBooking"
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
    adapter = _build_adapter(manifest, args)
    if args.replay_trace:
        runner = DynamicMobileWorldRunner.replay(
            manifest,
            adapter,
            args.replay_trace,
            artifact_dir=args.artifact_dir,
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
