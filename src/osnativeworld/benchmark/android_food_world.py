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
import urllib.parse
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from ..android_bridge import parse_bundle_output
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
_RESTAURANT_INTEGER_FIELDS = {"restaurant_id", "delivery_time_min", "delivery_window_start_at", "delivery_window_end_at", "order_cutoff_at"}
_RESTAURANT_FLOAT_FIELDS = {"rating", "delivery_fee", "min_order"}
_ORDER_INTEGER_FIELDS = {
    "order_id",
    "restaurant_id",
    "resource_version",
    "next_transition_at",
    "estimated_delivery_start_at",
    "estimated_delivery_end_at",
    "confirmed_at",
    "preparing_at",
    "out_for_delivery_at",
    "delivered_at",
    "cancelled_at",
    "created_at",
    "updated_at",
    "payment_result_version",
}
_ORDER_FLOAT_FIELDS = {
    "subtotal", "delivery_fee", "tax", "tip", "total", "settled_amount",
}
_ORDER_PHASE_FIELDS = {
    "confirmed": "confirmed_at",
    "preparing": "preparing_at",
    "out_for_delivery": "out_for_delivery_at",
    "delivered": "delivered_at",
}


def superseded_food_status(order: Mapping[str, Any], expected: Mapping[str, Any],
                           event_at: int) -> dict[str, Any] | None:
    """Prove a delayed status-only event was overtaken by the real lifecycle.

    Phase timestamps, rather than status ordering alone, must attest that the
    requested phase existed at the event's time and a later phase followed it.
    This never invents a historical projection or rewinds an order.
    """
    if set(expected) != {"status"}:
        return None
    requested, observed = expected["status"], order.get("status")
    phases = list(_ORDER_PHASE_FIELDS)
    if requested not in phases or observed not in phases:
        return None
    if phases.index(observed) <= phases.index(requested):
        return None
    requested_at = order.get(_ORDER_PHASE_FIELDS[requested])
    observed_at = order.get(_ORDER_PHASE_FIELDS[observed])
    if (not isinstance(requested_at, int) or isinstance(requested_at, bool)
            or not isinstance(observed_at, int) or isinstance(observed_at, bool)
            or not 0 < requested_at <= event_at < observed_at):
        return None
    return {
        "requested_status": requested, "observed_status": observed,
        "requested_event_at": event_at, "requested_phase_at": requested_at,
        "observed_phase_at": observed_at,
    }


_ORDER_ITEM_INTEGER_FIELDS = {"item_id", "order_id", "menu_item_id", "quantity"}
_ORDER_ITEM_FLOAT_FIELDS = {"unit_price"}
_MENU_INTEGER_FIELDS = {
    "item_id",
    "restaurant_id",
    "stock_count",
    "resource_version",
    "updated_at",
}
_MENU_FLOAT_FIELDS = {"price"}
_AUDIT_INTEGER_FIELDS = {"audit_id", "before_version", "after_version", "timestamp"}
_RATING_INTEGER_FIELDS = {"order_id", "restaurant_id", "stars", "created_at", "updated_at"}
_MERCHANT_REVIEW_INTEGER_FIELDS = {
    "restaurant_id", "stars", "created_at", "updated_at", "resource_version"
}
_SUPPORT_INTEGER_FIELDS = {"order_id", "created_at", "updated_at"}
_REORDER_DRAFT_INTEGER_FIELDS = {"source_order_id", "restaurant_id", "created_at", "updated_at"}
_REORDER_DRAFT_FLOAT_FIELDS = {"current_subtotal"}
_REORDER_ITEM_INTEGER_FIELDS = {"menu_item_id", "quantity"}
_REORDER_ITEM_FLOAT_FIELDS = {"original_unit_price", "current_unit_price"}
_COURIER_INTEGER_FIELDS = {"completed_deliveries", "resource_version", "updated_at"}
_COURIER_FLOAT_FIELDS = {"rating"}
_ASSIGNMENT_INTEGER_FIELDS = {
    "order_id", "assigned_at", "picked_up_at", "completed_at", "resource_version", "updated_at"
}
_ROUTE_INTEGER_FIELDS = {
    "distance_m", "planned_duration_s", "eta_at", "current_sample_sequence",
    "resource_version", "updated_at",
}
_ROUTE_FLOAT_FIELDS = {"current_progress", "current_latitude", "current_longitude"}
_LOCATION_SAMPLE_INTEGER_FIELDS = {
    "sequence", "eta_at", "recorded_at", "resource_version"
}
_LOCATION_SAMPLE_FLOAT_FIELDS = {"latitude", "longitude", "progress", "speed_mps"}
_MUTABLE_ORDER_FIELDS = {"status", "status_reason"}
_MUTABLE_MENU_FIELDS = {"price", "is_available"}
_MUTABLE_REVIEW_FIELDS = {
    "restaurant_id", "author_name", "stars", "comment", "verified_order"
}
_MUTABLE_LOCATION_SAMPLE_FIELDS = {
    "route_id", "sequence", "latitude", "longitude", "progress", "speed_mps",
    "traffic_level", "eta_at",
}


def _canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _state_hash(value: Mapping[str, Any]) -> str:
    return hashlib.sha256(_canonical_json(value).encode("utf-8")).hexdigest()


def _b64_json(value: Mapping[str, Any]) -> str:
    return base64.b64encode(_canonical_json(value).encode("utf-8")).decode("ascii")


def _parse_content_rows(output: str) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line.startswith("Row:"):
            continue
        try:
            payload = line.split(" ", 2)[2]
        except IndexError as exc:
            raise WorldExecutionError(f"malformed Food provider row: {line[:200]}") from exc
        row: dict[str, Any] = {}
        for field in _ROW_SPLIT_RE.split(payload):
            if "=" not in field:
                raise WorldExecutionError(f"malformed Food provider field: {field[:200]}")
            key, value = field.split("=", 1)
            normalized: Any = value.strip()
            if normalized in {"NULL", "null"}:
                normalized = None
            row[key.strip()] = normalized
        rows.append(row)
    return rows


def _convert_columns(
    row: Mapping[str, Any],
    *,
    integer_fields: set[str],
    float_fields: set[str],
    boolean_fields: set[str] = frozenset(),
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
    for key in boolean_fields:
        value = converted.get(key)
        if value is None:
            continue
        rendered = str(value).strip().lower()
        if rendered in {"1", "true"}:
            converted[key] = True
        elif rendered in {"0", "false"}:
            converted[key] = False
        else:
            raise WorldExecutionError(f"provider returned non-boolean {key}: {value!r}")
    return converted


@dataclass(frozen=True)
class FoodAndroidWorldConfig:
    """Evaluator-side configuration for the fixed FoodDelivery Android contract."""

    serial: str = "emulator-5554"
    adb_path: str | None = None
    task_id: str = "dynamic_food_world"
    episode_id: str = "food_episode"
    scenario_time_ms: int = 0
    command_timeout_s: float = 10.0
    readback_timeout_s: float = 12.0
    poll_interval_s: float = 0.2
    snapshot_cache_ttl_s: float = 0.5
    max_output_chars: int = 2_000_000
    timezone: str | None = None
    synchronize_framework_clock: bool = False
    consolidated_snapshot: bool = True


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class FoodAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Mutate real FoodDelivery state without exposing an App CRUD tool.

    RESET, WORLD_EVENT, and provider readback are invoked directly by the host
    evaluator over ADB and are not registered as Agent tools.  The model never
    receives those payloads.  Its only live signal is the ordinary
    notification posted by FoodDelivery and captured by Android's authorized
    NotificationListenerService in the Harness.
    """

    exposure = "evaluator_only"

    PACKAGE = "com.dynamicworld.fooddelivery"
    RESET_ACTION = "com.dynamicworld.fooddelivery.RESET"
    RESET_COMPONENT = (
        "com.dynamicworld.fooddelivery/"
        "com.dynamicworld.fooddelivery.receiver.CommandReceiver"
    )
    WORLD_EVENT_ACTION = "com.dynamicworld.fooddelivery.WORLD_EVENT"
    WORLD_EVENT_COMPONENT = (
        "com.dynamicworld.fooddelivery/"
        "com.dynamicworld.fooddelivery.receiver.FoodWorldEventReceiver"
    )
    TIME_ADVANCE_ACTION = "com.dynamicworld.fooddelivery.TIME_ADVANCE"
    PROVIDER_AUTHORITY = "com.dynamicworld.fooddelivery.provider"
    NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"

    def __init__(
        self,
        config: FoodAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or FoodAndroidWorldConfig()
        if not _SERIAL_RE.fullmatch(self.config.serial):
            raise ValueError("ADB serial contains unsupported characters")
        if self.config.command_timeout_s <= 0 or self.config.readback_timeout_s <= 0:
            raise ValueError("ADB and readback timeouts must be positive")
        if self.config.scenario_time_ms <= 0:
            raise ValueError("scenario_time_ms must be a positive logical world time")
        if self.config.poll_interval_s < 0:
            raise ValueError("poll_interval_s must be non-negative")
        if self.config.snapshot_cache_ttl_s < 0:
            raise ValueError("snapshot_cache_ttl_s must be non-negative")
        validate_android_timezone(self.config.timezone)
        self._adb_path = self.config.adb_path or self._resolve_adb_path()
        self._process_runner = process_runner
        self._private_state: dict[str, Any] = {}
        self._notification_baselines: dict[str, str] = {}
        self._event_ids: set[str] = set()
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

    def _invoke(self, arguments: Sequence[str], *, timeout_s: float | None = None) -> str:
        command = [self._adb_path, "-s", self.config.serial, *arguments]
        try:
            completed = self._process_runner(
                command,
                capture_output=True,
                text=True,
                timeout=timeout_s or self.config.command_timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(
                f"fixed Food Android operation failed: {type(exc).__name__}: {exc}"
            ) from exc
        stdout = completed.stdout or ""
        stderr = completed.stderr or ""
        if len(stdout) + len(stderr) > self.config.max_output_chars:
            raise WorldExecutionError("fixed Food Android operation exceeded bounded output limit")
        if completed.returncode != 0:
            detail = (stderr or stdout).strip().replace("\n", " ")[:500]
            raise WorldExecutionError(
                f"fixed Food Android operation returned {completed.returncode}: {detail}"
            )
        return stdout

    def _ensure_device_and_app(self) -> None:
        state = self._invoke(("get-state",)).strip()
        if state != "device":
            raise WorldExecutionError(f"ADB device is not ready: {state!r}")
        package_path = self._invoke(("shell", "pm", "path", self.PACKAGE)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(f"FoodDelivery is not installed on {self.config.serial}")
        self._invoke(("shell", "pm", "grant", self.PACKAGE, self.NOTIFICATION_PERMISSION))

    def _synchronize_framework_time(self, scenario_time_ms: int) -> dict[str, Any]:
        """Materialize declared world time on Android, not only inside App state."""
        return synchronize_android_framework_time(
            self._invoke,
            timezone=self.config.timezone,
            synchronize_clock=self.config.synchronize_framework_clock,
            scenario_time_ms=scenario_time_ms,
        )

    def _broadcast_reset(self, seed: Mapping[str, Any]) -> None:
        # A benchmark reset is an episode boundary for both persisted business
        # state and in-process UI state.  Without stopping the old process,
        # Compose can retain a checkout navigation stack after Room has been
        # reset, so the next launcher open resumes an impossible empty cart.
        # Match the isolation contract used by AndroidAppWorldAdapter: the
        # explicit receiver below starts a fresh process to seed the episode.
        self._invoke(("shell", "am", "force-stop", self.PACKAGE))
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
                "episode_id",
                self.config.episode_id,
                "--es",
                "seed_b64",
                _b64_json(seed),
            )
        )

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

    def _broadcast_time_advance(self, scenario_time_ms: int) -> None:
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.RESET_COMPONENT,
                "-a",
                self.TIME_ADVANCE_ACTION,
                "--el",
                "scenario_time_ms",
                str(scenario_time_ms),
            )
        )

    def _query_provider(
        self,
        path: str,
        *,
        event_id: str | None = None,
    ) -> list[dict[str, Any]]:
        if path not in {
            "restaurants", "orders", "order_items", "menu", "ratings", "merchant_reviews", "support",
            "reorder_drafts", "reorder_items", "couriers", "delivery_assignments",
            "delivery_routes", "location_samples", "saved_addresses", "audit", "state",
        }:
            raise AssertionError("Food provider path is not allowlisted")
        suffix = path
        if event_id is not None:
            if path != "state":
                raise AssertionError("Food event ledger lookup is available only on state")
            suffix += "?event_id=" + urllib.parse.quote(event_id, safe="")
        output = self._invoke(
            (
                "shell",
                "content",
                "query",
                "--uri",
                f"content://{self.PROVIDER_AUTHORITY}/{suffix}",
            )
        )
        return _parse_content_rows(output)

    def _notification_dump(self) -> str:
        return self._invoke(("shell", "dumpsys", "notification", "--noredact"))

    def _read_consolidated_snapshot(self) -> Mapping[str, Any]:
        output = self._invoke(
            (
                "shell",
                "content",
                "call",
                "--uri",
                f"content://{self.PROVIDER_AUTHORITY}",
                "--method",
                "food_snapshot_v3",
            )
        )
        try:
            envelope = parse_bundle_output(output.strip())
            encoded = envelope["snapshot_b64"]
            if envelope.get("ok") is not True or envelope.get("schema_version") != 3:
                raise ValueError("unexpected snapshot envelope")
            decoded = json.loads(base64.b64decode(str(encoded), validate=True).decode("utf-8"))
        except (KeyError, TypeError, ValueError, UnicodeDecodeError, binascii.Error) as exc:
            raise WorldExecutionError("Food consolidated provider snapshot is malformed") from exc
        if not isinstance(decoded, Mapping):
            raise WorldExecutionError("Food consolidated provider snapshot must be an object")
        required = {
            "restaurants", "orders", "order_items", "menu", "audit", "ratings", "merchant_reviews", "support",
            "reorder_drafts", "reorder_items", "couriers", "delivery_assignments",
            "delivery_routes", "location_samples", "state",
            "saved_addresses",
        }
        if set(decoded) != required or not all(isinstance(decoded[key], list) for key in required):
            raise WorldExecutionError("Food consolidated provider snapshot has an invalid schema")
        return decoded

    def _read_device_snapshot(self) -> dict[str, Any]:
        consolidated = self._read_consolidated_snapshot() if self.config.consolidated_snapshot else None
        restaurants = [
            _convert_columns(
                row,
                integer_fields=_RESTAURANT_INTEGER_FIELDS,
                float_fields=_RESTAURANT_FLOAT_FIELDS,
                boolean_fields={"is_open"},
            )
            for row in (
                consolidated["restaurants"]
                if consolidated is not None
                else self._query_provider("restaurants")
            )
        ]
        orders = [
            _convert_columns(
                row,
                integer_fields=_ORDER_INTEGER_FIELDS,
                float_fields=_ORDER_FLOAT_FIELDS,
                boolean_fields={"inventory_reserved"},
            )
            for row in (consolidated["orders"] if consolidated is not None else self._query_provider("orders"))
        ]
        order_items = [
            _convert_columns(
                row,
                integer_fields=_ORDER_ITEM_INTEGER_FIELDS,
                float_fields=_ORDER_ITEM_FLOAT_FIELDS,
            )
            for row in (
                consolidated["order_items"]
                if consolidated is not None
                else self._query_provider("order_items")
            )
        ]
        order_items_by_order: dict[str, list[dict[str, Any]]] = {}
        for item in order_items:
            order_id = item.get("order_id")
            if order_id is None:
                continue
            # item_id is a Room storage identity; the stable fixture identity
            # is the menu item inside its parent order.
            canonical_item = dict(item)
            canonical_item.pop("item_id", None)
            canonical_item.pop("order_id", None)
            order_items_by_order.setdefault(str(order_id), []).append(canonical_item)
        for order in orders:
            order_id = order.get("order_id")
            if order_id is not None:
                order["items"] = order_items_by_order.get(str(order_id), [])
        menu = [
            _convert_columns(
                row,
                integer_fields=_MENU_INTEGER_FIELDS,
                float_fields=_MENU_FLOAT_FIELDS,
                boolean_fields={"is_available"},
            )
            for row in (consolidated["menu"] if consolidated is not None else self._query_provider("menu"))
        ]
        audit = [
            _convert_columns(
                row,
                integer_fields=_AUDIT_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in (consolidated["audit"] if consolidated is not None else self._query_provider("audit"))
        ]
        for event in audit:
            # Room's autoincrement row id is a storage cursor, not the stable
            # audit identity. operation_id/object_handle plus logical time are
            # the semantic event key and remain available to evaluators.
            event.pop("audit_id", None)
        ratings = [
            _convert_columns(row, integer_fields=_RATING_INTEGER_FIELDS, float_fields=set())
            for row in (consolidated["ratings"] if consolidated is not None else self._query_provider("ratings"))
        ]
        merchant_reviews = [
            _convert_columns(
                row,
                integer_fields=_MERCHANT_REVIEW_INTEGER_FIELDS,
                float_fields=set(),
                boolean_fields={"verified_order"},
            )
            for row in (consolidated["merchant_reviews"] if consolidated is not None else self._query_provider("merchant_reviews"))
        ]
        support = [
            _convert_columns(row, integer_fields=_SUPPORT_INTEGER_FIELDS, float_fields=set())
            for row in (consolidated["support"] if consolidated is not None else self._query_provider("support"))
        ]
        reorder_drafts = [
            _convert_columns(row, integer_fields=_REORDER_DRAFT_INTEGER_FIELDS, float_fields=_REORDER_DRAFT_FLOAT_FIELDS)
            for row in (consolidated["reorder_drafts"] if consolidated is not None else self._query_provider("reorder_drafts"))
        ]
        reorder_items = [
            _convert_columns(row, integer_fields=_REORDER_ITEM_INTEGER_FIELDS, float_fields=_REORDER_ITEM_FLOAT_FIELDS)
            for row in (consolidated["reorder_items"] if consolidated is not None else self._query_provider("reorder_items"))
        ]
        couriers = [
            _convert_columns(
                row,
                integer_fields=_COURIER_INTEGER_FIELDS,
                float_fields=_COURIER_FLOAT_FIELDS,
                boolean_fields={"fictional_profile"},
            )
            for row in (consolidated["couriers"] if consolidated is not None else self._query_provider("couriers"))
        ]
        assignments = [
            _convert_columns(
                row,
                integer_fields=_ASSIGNMENT_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in (consolidated["delivery_assignments"] if consolidated is not None else self._query_provider("delivery_assignments"))
        ]
        routes = [
            _convert_columns(
                row,
                integer_fields=_ROUTE_INTEGER_FIELDS,
                float_fields=_ROUTE_FLOAT_FIELDS,
            )
            for row in (consolidated["delivery_routes"] if consolidated is not None else self._query_provider("delivery_routes"))
        ]
        location_samples = [
            _convert_columns(
                row,
                integer_fields=_LOCATION_SAMPLE_INTEGER_FIELDS,
                float_fields=_LOCATION_SAMPLE_FLOAT_FIELDS,
            )
            for row in (consolidated["location_samples"] if consolidated is not None else self._query_provider("location_samples"))
        ]
        saved_addresses = [
            dict(row)
            for row in (
                consolidated["saved_addresses"]
                if consolidated is not None
                else self._query_provider("saved_addresses")
            )
        ]
        state_rows = (
            list(consolidated["state"])
            if consolidated is not None
            else self._query_provider("state")
        )
        if consolidated is None:
            for event_id in sorted(self._event_ids):
                state_rows.extend(self._query_provider("state", event_id=event_id))
        state = {
            str(row["key"]): row.get("value")
            for row in state_rows
            if row.get("key") is not None
        }
        return {
            "apps": {
                "food": {
                    "restaurants": {
                        str(row["restaurant_id"]): row
                        for row in restaurants
                        if row.get("restaurant_id") is not None
                    },
                    "orders": {
                        str(row["order_id"]): row
                        for row in orders
                        if row.get("order_id") is not None
                    },
                    "menu": {
                        str(row["item_id"]): row
                        for row in menu
                        if row.get("item_id") is not None
                    },
                    "audit": audit,
                    "ratings": {
                        str(row["rating_id"]): row for row in ratings if row.get("rating_id") is not None
                    },
                    "merchant_reviews": {
                        str(row["review_id"]): row
                        for row in merchant_reviews
                        if row.get("review_id") is not None
                    },
                    "support": {
                        str(row["support_id"]): row for row in support if row.get("support_id") is not None
                    },
                    "reorder_drafts": {
                        str(row["draft_id"]): row for row in reorder_drafts if row.get("draft_id") is not None
                    },
                    "reorder_items": {
                        str(row["draft_item_id"]): row for row in reorder_items if row.get("draft_item_id") is not None
                    },
                    "couriers": {
                        str(row["courier_id"]): row
                        for row in couriers
                        if row.get("courier_id") is not None
                    },
                    "delivery_assignments": {
                        str(row["assignment_id"]): row
                        for row in assignments
                        if row.get("assignment_id") is not None
                    },
                    "delivery_routes": {
                        str(row["route_id"]): row
                        for row in routes
                        if row.get("route_id") is not None
                    },
                    "location_samples": {
                        str(row["sample_id"]): row
                        for row in location_samples
                        if row.get("sample_id") is not None
                    },
                    "saved_addresses": {
                        str(row["id"]): row
                        for row in saved_addresses
                        if row.get("id") is not None
                    },
                    "state": state,
                }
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
                raise WorldExecutionError(
                    f"timed out waiting for {description}; last={repr(last)[:500]}"
                )
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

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
                item.setdefault(identity_field, int(identity) if str(identity).isdigit() else identity)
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

    @classmethod
    def _food_seed(
        cls,
        initial_state: Mapping[str, Any],
        task_id: str,
        episode_id: str,
        scenario_time_ms: int,
    ) -> dict[str, Any]:
        if scenario_time_ms <= 0:
            raise WorldExecutionError("Food RESET requires positive scenario_time_ms")
        unsupported_roots = set(str(key) for key in initial_state) - {
            "apps",
            "evaluator_private",
        }
        if unsupported_roots:
            raise WorldExecutionError(
                "Food Android adapter cannot claim unsupported world roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("food"), Mapping):
            raise WorldExecutionError("Food Android world requires initial_state.apps.food")
        unsupported_apps = set(str(key) for key in apps) - {"food"}
        if unsupported_apps:
            raise WorldExecutionError(
                "Food Android adapter cannot claim state for other Apps: "
                + ", ".join(sorted(unsupported_apps))
            )
        food = dict(apps["food"])
        unsupported_fields = set(str(key) for key in food) - {
            "restaurants",
            "orders",
            "menu",
            "merchant_reviews",
            "couriers",
            "delivery_assignments",
            "delivery_routes",
            "location_samples",
            "saved_addresses",
        }
        if unsupported_fields:
            raise WorldExecutionError(
                "Food RESET does not support initial fields: "
                + ", ".join(sorted(unsupported_fields))
            )
        # Canonical evaluator envelope accepted by the App's single
        # FoodDomainService reset boundary. It seeds actual Room entities;
        # neither this envelope nor its private world metadata reaches the
        # Agent-visible notification stream.
        return {
            "taskId": task_id,
            "episodeId": episode_id,
            "scenarioTimeMs": scenario_time_ms,
            "initialState": {
                "restaurants": cls._seed_collection(
                    food.get("restaurants", {}),
                    "restaurant_id",
                ),
                "orders": cls._seed_collection(food.get("orders", {}), "order_id"),
                "menu": cls._seed_collection(food.get("menu", {}), "item_id"),
                "merchant_reviews": cls._seed_collection(
                    food.get("merchant_reviews", {}), "review_id"
                ),
                "couriers": cls._seed_collection(food.get("couriers", {}), "courier_id"),
                "delivery_assignments": cls._seed_collection(
                    food.get("delivery_assignments", {}), "assignment_id"
                ),
                "delivery_routes": cls._seed_collection(
                    food.get("delivery_routes", {}), "route_id"
                ),
                "location_samples": cls._seed_collection(
                    food.get("location_samples", {}), "sample_id"
                ),
                "savedAddresses": cls._seed_collection(
                    food.get("saved_addresses", {}), "id"
                ),
            },
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        framework_state = self._synchronize_framework_time(self.config.scenario_time_ms)
        seed = self._food_seed(
            initial_state,
            self.config.task_id,
            self.config.episode_id,
            self.config.scenario_time_ms,
        )
        self._private_state = (
            {"evaluator_private": copy.deepcopy(initial_state["evaluator_private"])}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )
        self._notification_baselines.clear()
        self._event_ids.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        expected_order_ids = {
            str(item["order_id"])
            for item in seed["initialState"]["orders"]
            if item.get("order_id") is not None
        }
        expected_restaurant_ids = {
            str(item["restaurant_id"])
            for item in seed["initialState"]["restaurants"]
            if item.get("restaurant_id") is not None
        }
        expected_menu_ids = {
            str(item["item_id"])
            for item in seed["initialState"]["menu"]
            if item.get("item_id") is not None
        }
        expected_review_ids = {
            str(item["review_id"])
            for item in seed["initialState"]["merchant_reviews"]
            if item.get("review_id") is not None
        }
        expected_courier_ids = {
            str(item["courier_id"])
            for item in seed["initialState"]["couriers"]
            if item.get("courier_id") is not None
        }
        expected_assignment_ids = {
            str(item["assignment_id"])
            for item in seed["initialState"]["delivery_assignments"]
            if item.get("assignment_id") is not None
        }
        expected_route_ids = {
            str(item["route_id"])
            for item in seed["initialState"]["delivery_routes"]
            if item.get("route_id") is not None
        }
        expected_sample_ids = {
            str(item["sample_id"])
            for item in seed["initialState"]["location_samples"]
            if item.get("sample_id") is not None
        }
        expected_saved_addresses = {
            str(item["id"]): copy.deepcopy(dict(item))
            for item in seed["initialState"]["savedAddresses"]
            if item.get("id") is not None
        }

        def reset_visible(snapshot: Mapping[str, Any]) -> bool:
            food = snapshot["apps"]["food"]
            state = food["state"]
            return (
                state.get("episode_id") == self.config.episode_id
                and state.get("logical_time_ms") == str(self.config.scenario_time_ms)
                and state.get("logical_clock_mode") == "scenario_controlled"
                and expected_restaurant_ids == set(food["restaurants"])
                and expected_order_ids.issubset(food["orders"])
                and expected_menu_ids.issubset(food["menu"])
                and expected_review_ids == set(food["merchant_reviews"])
                and expected_courier_ids == set(food["couriers"])
                and expected_assignment_ids == set(food["delivery_assignments"])
                and expected_route_ids == set(food["delivery_routes"])
                and expected_sample_ids == set(food["location_samples"])
                and expected_saved_addresses == food["saved_addresses"]
            )

        snapshot = self._wait_for(
            "Food RESET provider readback",
            self._read_device_snapshot,
            reset_visible,
        )
        self._cache_snapshot(snapshot)
        return {
            "transport": "adb_fixed_food_contract",
            "verified_via": "adb_content_provider",
            "order_count": len(snapshot["apps"]["food"]["orders"]),
            "menu_count": len(snapshot["apps"]["food"]["menu"]),
            "merchant_review_count": len(snapshot["apps"]["food"]["merchant_reviews"]),
            "courier_count": len(snapshot["apps"]["food"]["couriers"]),
            "delivery_route_count": len(snapshot["apps"]["food"]["delivery_routes"]),
            "location_sample_count": len(snapshot["apps"]["food"]["location_samples"]),
            "saved_address_count": len(snapshot["apps"]["food"]["saved_addresses"]),
            "scenario_time_ms": self.config.scenario_time_ms,
            "framework_state": framework_state,
            "state_hash": _state_hash({**snapshot, **copy.deepcopy(self._private_state)}),
        }

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        if not isinstance(scenario_time_ms, int) or isinstance(scenario_time_ms, bool):
            raise TypeError("scenario_time_ms must be an integer")
        if scenario_time_ms <= 0:
            raise ValueError("scenario_time_ms must be positive")

        framework_state = self._synchronize_framework_time(scenario_time_ms)

        before = self.snapshot()
        raw_current = before["apps"]["food"]["state"].get("logical_time_ms")
        try:
            current = int(str(raw_current))
        except (TypeError, ValueError) as exc:
            raise WorldExecutionError("Food logical_time_ms is missing or malformed") from exc
        if scenario_time_ms < current:
            raise WorldExecutionError(
                f"Food logical time cannot move backwards: {scenario_time_ms} < {current}"
            )
        due_exists = any(
            isinstance(order.get("next_transition_at"), int)
            and 0 < order["next_transition_at"] <= scenario_time_ms
            for order in before["apps"]["food"]["orders"].values()
        )
        if scenario_time_ms == current and not due_exists:
            return {
                "scenario_time_ms": current,
                "orders_changed": 0,
                "framework_state": framework_state,
                "verified_via": "adb_content_provider",
            }

        before_versions = {
            order_id: order.get("resource_version")
            for order_id, order in before["apps"]["food"]["orders"].items()
        }
        self._invalidate_snapshot()
        self._broadcast_time_advance(scenario_time_ms)

        def time_settled(snapshot: Mapping[str, Any]) -> bool:
            food = snapshot["apps"]["food"]
            if food["state"].get("logical_time_ms") != str(scenario_time_ms):
                return False
            return all(
                not isinstance(order.get("next_transition_at"), int)
                or order["next_transition_at"] <= 0
                or order["next_transition_at"] > scenario_time_ms
                for order in food["orders"].values()
            )

        after = self._wait_for(
            f"Food logical time {scenario_time_ms} reconcile readback",
            self._read_device_snapshot,
            time_settled,
        )
        self._cache_snapshot(after)
        orders_changed = sum(
            1
            for order_id, order in after["apps"]["food"]["orders"].items()
            if before_versions.get(order_id) != order.get("resource_version")
        )
        return {
            "scenario_time_ms": scenario_time_ms,
            "orders_changed": orders_changed,
            "framework_state": framework_state,
            "verified_via": "adb_content_provider",
        }

    @staticmethod
    def _parse_target(target: str) -> tuple[str, str, str | None]:
        parts = target.split(".")
        if len(parts) not in {4, 5} or parts[:2] != ["apps", "food"]:
            raise WorldExecutionError(
                "Food mutations must target apps.food.orders.<order_id>, "
                "apps.food.menu.<item_id>, apps.food.merchant_reviews.<review_id>, "
                "or apps.food.location_samples.<sample_id>"
            )
        collection = parts[2]
        if collection not in {"orders", "menu", "merchant_reviews", "location_samples"}:
            raise WorldExecutionError(
                "Food mutation collection must be orders, menu, merchant_reviews, "
                "or location_samples"
            )
        return collection, parts[3], parts[4] if len(parts) == 5 else None

    def _compile_world_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], str, dict[str, Any], int]:
        if not mutations:
            raise WorldExecutionError("Food world transition has no mutations")
        collection_name: str | None = None
        object_id: str | None = None
        candidate: dict[str, Any] | None = None
        changed_fields: set[str] = set()
        for mutation in mutations:
            collection, current_id, field = self._parse_target(mutation.target)
            if collection_name is not None and (collection, current_id) != (
                collection_name,
                object_id,
            ):
                raise WorldExecutionError(
                    "one Food transition may update exactly one order, menu item, or review"
                )
            collection_name, object_id = collection, current_id
            objects = snapshot["apps"]["food"][collection]
            if current_id not in objects and collection not in {
                "merchant_reviews", "location_samples"
            }:
                raise WorldExecutionError(f"Food object does not exist: {mutation.target}")
            if candidate is None:
                identity_field = (
                    "sample_id" if collection == "location_samples" else "review_id"
                )
                candidate = copy.deepcopy(
                    dict(objects.get(current_id, {identity_field: current_id}))
                )
            allowed = (
                _MUTABLE_ORDER_FIELDS if collection == "orders"
                else _MUTABLE_MENU_FIELDS if collection == "menu"
                else _MUTABLE_REVIEW_FIELDS if collection == "merchant_reviews"
                else _MUTABLE_LOCATION_SAMPLE_FIELDS
            )
            if mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - allowed
                if unsupported:
                    raise WorldExecutionError(
                        "Food WORLD_EVENT cannot mutate fields: "
                        + ", ".join(sorted(unsupported))
                    )
                candidate.update(copy.deepcopy(updates))
                changed_fields.update(updates)
            elif mutation.operation == "set" and field in allowed:
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                candidate[field] = copy.deepcopy(mutation.arguments["value"])
                changed_fields.add(field)
            elif mutation.operation == "increment" and field == "price" and collection == "menu":
                amount = mutation.arguments.get("amount", 1)
                current = candidate.get("price")
                if not isinstance(current, (int, float)) or not isinstance(amount, (int, float)):
                    raise WorldExecutionError("Food menu price increment requires numbers")
                candidate["price"] = current + amount
                changed_fields.add("price")
            else:
                raise WorldExecutionError(
                    f"Food WORLD_EVENT does not support {mutation.operation} at {mutation.target}"
                )
        assert collection_name is not None and object_id is not None and candidate is not None
        if collection_name == "location_samples":
            required = {
                "route_id", "sequence", "latitude", "longitude", "progress",
                "speed_mps", "traffic_level", "eta_at",
            }
            if not required.issubset(candidate):
                raise WorldExecutionError(
                    "Food location sample requires route, sequence, coordinates, progress, "
                    "speed, traffic, and ETA"
                )
            numeric_fields = {
                "latitude", "longitude", "progress", "speed_mps"
            }
            if (
                not isinstance(candidate["route_id"], str)
                or not candidate["route_id"].strip()
                or not isinstance(candidate["sequence"], int)
                or isinstance(candidate["sequence"], bool)
                or not all(
                    isinstance(candidate[field], (int, float))
                    and not isinstance(candidate[field], bool)
                    for field in numeric_fields
                )
                or not isinstance(candidate["traffic_level"], str)
                or candidate["traffic_level"] not in {"light", "moderate", "heavy", "severe"}
                or not isinstance(candidate["eta_at"], int)
                or isinstance(candidate["eta_at"], bool)
            ):
                raise WorldExecutionError("Food location sample fields are invalid")
            event_type = "delivery_tracking_sample"
        elif collection_name == "merchant_reviews":
            required = {"restaurant_id", "author_name", "stars"}
            if not required.issubset(candidate):
                raise WorldExecutionError(
                    "Food merchant review requires restaurant_id, author_name, and stars"
                )
            if (
                not isinstance(candidate["restaurant_id"], int)
                or isinstance(candidate["restaurant_id"], bool)
                or not isinstance(candidate["author_name"], str)
                or not candidate["author_name"].strip()
                or not isinstance(candidate["stars"], int)
                or isinstance(candidate["stars"], bool)
                or candidate["stars"] not in range(1, 6)
            ):
                raise WorldExecutionError("Food merchant review fields are invalid")
            event_type = "merchant_review_changed"
        elif collection_name == "menu":
            if "price" in changed_fields:
                price = candidate.get("price")
                if not isinstance(price, (int, float)) or isinstance(price, bool) or price < 0:
                    raise WorldExecutionError("Food menu price must be a non-negative number")
                event_type = "menu_price_changed"
            else:
                if not isinstance(candidate.get("is_available"), bool):
                    raise WorldExecutionError("Food menu is_available must be boolean")
                event_type = "menu_stock_changed"
        else:
            if "status" not in changed_fields:
                raise WorldExecutionError("Food order WORLD_EVENT must change status")
            status = candidate.get("status")
            if not isinstance(status, str) or not status.strip():
                raise WorldExecutionError("Food order status must be non-empty")
            event_type = "order_status_changed"
        identity = (
            f"{context.scenario_id}|{context.episode_id}|{context.transition_id}|"
            f"{context.scenario_time_ms}"
        )
        event_id = "dw:" + hashlib.sha256(identity.encode("utf-8")).hexdigest()[:24]
        event: dict[str, Any] = {
            "event_id": event_id,
            "event_type": event_type,
            "occurred_at": context.scenario_time_ms,
        }
        expected = {field: candidate.get(field) for field in sorted(changed_fields)}
        if collection_name == "location_samples":
            event.update(
                {
                    "sample_id": object_id,
                    "route_id": candidate["route_id"],
                    "sample_sequence": candidate["sequence"],
                    "latitude": candidate["latitude"],
                    "longitude": candidate["longitude"],
                    "route_progress": candidate["progress"],
                    "speed_mps": candidate["speed_mps"],
                    "traffic_level": candidate["traffic_level"],
                    "eta_at": candidate["eta_at"],
                }
            )
        elif collection_name == "orders":
            try:
                event["order_id"] = int(object_id)
            except ValueError:
                event["order_handle"] = candidate.get("order_handle") or object_id
            else:
                if candidate.get("order_handle"):
                    event["order_handle"] = candidate["order_handle"]
            event["status"] = candidate["status"]
            if candidate.get("status_reason"):
                event["reason"] = candidate["status_reason"]
        elif collection_name == "menu":
            try:
                event["menu_item_id"] = int(object_id)
            except ValueError as exc:
                raise WorldExecutionError("Food menu item IDs must be integers") from exc
            if "price" in changed_fields:
                event["new_price"] = candidate["price"]
            if "is_available" in changed_fields:
                # FoodDelivery models availability as real inventory. A stock
                # event, not an evaluator-selected boolean, drives the App's
                # public is_available projection.
                event["stock_count"] = 20 if candidate["is_available"] else 0
        else:
            event.update(
                {
                    "review_id": object_id,
                    "restaurant_id": candidate["restaurant_id"],
                    "author_name": candidate["author_name"],
                    "stars": candidate["stars"],
                    "comment": candidate.get("comment", ""),
                    "verified_order": candidate.get("verified_order", True),
                }
            )
        before_version = candidate.get("resource_version", 0)
        if not isinstance(before_version, int):
            raise WorldExecutionError("Food provider resource_version must be an integer")
        return event, collection_name, expected, before_version

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        before = self.snapshot()
        raw_current = before["apps"]["food"]["state"].get("logical_time_ms")
        try:
            current = int(str(raw_current))
        except (TypeError, ValueError) as exc:
            raise WorldExecutionError("Food logical_time_ms is missing or malformed") from exc
        if context.scenario_time_ms > current:
            self.advance_scenario_time(context.scenario_time_ms)
            before = self.snapshot()
        event, collection, expected, before_version = self._compile_world_event(
            mutations,
            context,
            before,
        )
        object_id = str(
            event.get(
                "order_id",
                event.get(
                    "menu_item_id",
                    event.get("review_id", event.get("sample_id", "")),
                ),
            )
        )
        prior_object = before["apps"]["food"][collection].get(object_id, {})
        superseded = (superseded_food_status(prior_object, expected, context.scenario_time_ms)
                      if collection == "orders" else None)
        if superseded is not None:
            # Acknowledge an obsolete scheduled milestone without sending an
            # illegal backwards transition or a duplicate public notification.
            # Only this status postcondition may be superseded; task scoring
            # continues to use the actual live state and delivery history.
            return {
                "applied": 0, "collection": collection, "object_id": object_id,
                "resource_version": before_version, "state_changed": False,
                "verified_via": "adb_content_provider",
                "superseded_by_lifecycle": {
                    "path": f"apps.food.orders.{object_id}.status", **superseded,
                },
            }
        if context.scenario_time_ms < current:
            raise WorldExecutionError(
                "Food mutation scenario time predates the persisted logical clock"
            )
        # Food advances due internal transitions before processing a World
        # event. A delivery may therefore already have reached the requested
        # status. The App acknowledges this as a durable successful no-op;
        # requiring a further version increment would falsely time out.
        already_satisfied = collection == "orders" and all(
            prior_object.get(field) == value for field, value in expected.items()
        )
        if (collection == "orders" and expected.get("status") == prior_object.get("status")
                and not already_satisfied):
            expected = {"status": expected["status"]}
            already_satisfied = True
        closed = {"cancelled", "refunded"}
        if (collection == "orders" and prior_object.get("status") in closed
                and "status" in expected and expected["status"] not in closed):
            return {
                "applied": 0,
                "collection": collection,
                "object_id": object_id,
                "resource_version": before_version,
                "state_changed": False,
                "verified_via": "adb_content_provider",
                "preempted_by_subject": {
                    "path": f"apps.food.{collection}.{object_id}",
                    "observed_status": prior_object.get("status"),
                    "observed_status_reason": prior_object.get("status_reason"),
                    "requested": dict(expected),
                },
            }
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._event_ids.add(str(event["event_id"]))
        self._invalidate_snapshot()
        self._broadcast_world_event(event)
        ledger_key = f"world_event:{event['event_id']}"

        def event_visible(snapshot: Mapping[str, Any]) -> bool:
            food = snapshot["apps"]["food"]
            obj = food[collection].get(object_id)
            if not isinstance(obj, Mapping) or ledger_key not in food["state"]:
                return False
            version = obj.get("resource_version")
            return (
                isinstance(version, int)
                and (version > before_version or (already_satisfied and version == before_version))
                and all(obj.get(field) == value for field, value in expected.items())
            )

        after = self._wait_for(
            f"Food WORLD_EVENT {context.transition_id} provider readback",
            self._read_device_snapshot,
            event_visible,
        )
        self._cache_snapshot(after)
        obj = after["apps"]["food"][collection][object_id]
        return {
            "applied": len(mutations),
            "collection": collection,
            "object_id": object_id,
            "resource_version": obj.get("resource_version"),
            "state_changed": obj.get("resource_version") != before_version,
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
                "Food Android adapter supports only App-originated notification events"
            )
        if event.source != self.PACKAGE:
            raise WorldExecutionError(
                f"Food notification source must be {self.PACKAGE}, got {event.source}"
            )
        baseline = self._notification_baselines.get(context.transition_id)
        if baseline is None:
            raise WorldExecutionError("notification verification has no matching Food mutation")
        expected_text = [
            str(event.payload[key])
            for key in ("channel", "title", "text")
            if isinstance(event.payload.get(key), str) and event.payload[key]
        ]

        def notification_visible(output: str) -> bool:
            return (
                output != baseline
                and self.PACKAGE in output
                and all(value in output for value in expected_text)
            )

        output = self._wait_for(
            f"Food notification for {context.transition_id}",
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


def _build_adapter(manifest: ScenarioManifest, args: argparse.Namespace) -> FoodAndroidWorldAdapter:
    return FoodAndroidWorldAdapter(
        FoodAndroidWorldConfig(
            serial=args.serial,
            adb_path=args.adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            readback_timeout_s=args.readback_timeout,
            timezone=manifest.initialization.timezone,
            synchronize_framework_clock=(
                "android.system.wall_clock" in manifest.initialization.framework_surfaces
            ),
        )
    )


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> FoodAndroidWorldAdapter:
    """Public factory used by the agent-agnostic episode orchestrator."""

    return FoodAndroidWorldAdapter(
        FoodAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            timezone=manifest.initialization.timezone,
            synchronize_framework_clock=(
                "android.system.wall_clock" in manifest.initialization.framework_surfaces
            ),
        )
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Dynamic Mobile World scenario on FoodDelivery"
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
