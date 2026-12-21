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
from .android_ticket_world import (
    _SERIAL_RE,
    _b64_json,
    _convert_columns,
    _parse_content_rows,
    _state_hash,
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


_HOTEL_INTEGER_FIELDS = {"hotel_id", "available_rooms", "is_available"}
_HOTEL_FLOAT_FIELDS = {"rating", "price_per_night"}
_BOOKING_INTEGER_FIELDS = {
    "booking_id",
    "hotel_id",
    "num_guests",
    "num_rooms",
    "payment_result_version",
    "room_max_guests",
    "resource_version",
    "updated_at",
}
_BOOKING_FLOAT_FIELDS = {"room_rate_per_night", "settled_amount", "total_price"}
_OPERATION_INTEGER_FIELDS = {
    "booking_id",
    "before_version",
    "after_version",
    "timestamp",
}
_REVIEW_INTEGER_FIELDS = {"hotel_id", "verified_stay", "helpful_count", "created_at"}
_REVIEW_FLOAT_FIELDS = {"rating"}
_ROOM_INTEGER_FIELDS = {"hotel_id", "max_guests", "available_units", "breakfast_included", "resource_version", "updated_at"}
_ROOM_FLOAT_FIELDS = {"price_per_night"}
_ROOM_NIGHT_INTEGER_FIELDS = {
    "capacity_units", "available_units", "resource_version", "updated_at",
}
_ROOM_NIGHT_FLOAT_FIELDS = {"nightly_rate"}
_SAVED_HOTEL_INTEGER_FIELDS = {"hotel_id", "saved", "resource_version", "updated_at"}
_MAP_STATE_INTEGER_FIELDS = {"state_id", "selected_hotel_id", "resource_version", "updated_at"}
_HOTEL_MUTABLE_FIELDS = {"price_per_night", "available_rooms", "is_available", "photo_key"}
_HOTEL_MEDIA_KEYS = {
    "property_grand_bund",
    "property_riverside_garden",
    "property_metro_budget",
    "property_airport_garden",
}
_BOOKING_MUTABLE_FIELDS = {"status"}


@dataclass(frozen=True)
class HotelAndroidWorldConfig:
    serial: str = "emulator-5554"
    adb_path: str | None = None
    task_id: str = "dynamic_hotel_world"
    episode_id: str = "hotel_episode"
    scenario_time_ms: int = 0
    command_timeout_s: float = 10.0
    readback_timeout_s: float = 12.0
    poll_interval_s: float = 0.2
    snapshot_cache_ttl_s: float = 0.5
    max_output_chars: int = 2_000_000
    consolidated_snapshot: bool = False


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class HotelAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Evaluator-only adapter for a dynamic, real-Android hotel marketplace.

    RESET and INJECT_EVENT are fixed App contracts invoked directly by the host
    evaluator over ADB.  The Agent only sees normal HotelBooking UI and Android
    notifications; canonical provider readback is never exposed as an Agent tool.
    """

    exposure = "evaluator_only"

    PACKAGE = "com.dynamicworld.hotelbooking"
    RESET_ACTION = "com.dynamicworld.hotelbooking.RESET"
    EVENT_ACTION = "com.dynamicworld.hotelbooking.INJECT_EVENT"
    COMMAND_COMPONENT = (
        "com.dynamicworld.hotelbooking/"
        "com.dynamicworld.hotelbooking.receiver.CommandReceiver"
    )
    PROVIDER_AUTHORITY = "com.dynamicworld.hotelbooking.provider"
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
        config: HotelAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or HotelAndroidWorldConfig()
        if not _SERIAL_RE.fullmatch(self.config.serial):
            raise ValueError("ADB serial contains unsupported characters")
        if self.config.command_timeout_s <= 0 or self.config.readback_timeout_s <= 0:
            raise ValueError("ADB and readback timeouts must be positive")
        if self.config.poll_interval_s < 0:
            raise ValueError("poll_interval_s must be non-negative")
        if self.config.snapshot_cache_ttl_s < 0:
            raise ValueError("snapshot_cache_ttl_s must be non-negative")
        if self.config.scenario_time_ms <= 0:
            raise ValueError("scenario_time_ms must be a positive logical world time")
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
            raise WorldExecutionError(
                f"fixed ADB operation failed: {type(exc).__name__}: {exc}"
            ) from exc
        stdout = completed.stdout or ""
        stderr = completed.stderr or ""
        if len(stdout) + len(stderr) > self.config.max_output_chars:
            raise WorldExecutionError("fixed ADB operation exceeded bounded output limit")
        if completed.returncode != 0:
            detail = (stderr or stdout).strip().replace("\n", " ")[:500]
            raise WorldExecutionError(
                f"fixed ADB operation returned {completed.returncode}: {detail}"
            )
        return stdout

    def _ensure_device_and_app(self) -> None:
        state = self._invoke(("get-state",)).strip()
        if state != "device":
            raise WorldExecutionError(f"ADB device is not ready: {state!r}")
        package_path = self._invoke(("shell", "pm", "path", self.PACKAGE)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(f"HotelBooking is not installed on {self.config.serial}")
        self._invoke(("shell", "pm", "grant", self.PACKAGE, self.NOTIFICATION_PERMISSION))

    def _broadcast_reset(self, seed: Mapping[str, Any]) -> None:
        # Reset is a process/UI isolation boundary, not only a Room rewrite.
        # A live Hotel Activity can otherwise keep an old Compose navigation
        # stack and relaunch a stale Payment checkout after the database has
        # already moved to the next episode.
        self._invoke(("shell", "am", "force-stop", self.PACKAGE))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.COMMAND_COMPONENT,
                "-a",
                self.RESET_ACTION,
                "--es",
                "task_seed_b64",
                _b64_json(seed),
            )
        )

    def _reset_payment_companion(self) -> None:
        """Clear the downstream checkout App and prove the reset barrier.

        Hotel booking creation intentionally opens Payment. Every Hotel
        episode therefore owns Payment's initial empty state even when the
        task never submits payment. Without this composite reset a later task
        can observe a checkout created by the preceding episode.
        """

        seed = {
            "taskId": self.config.task_id,
            "episodeId": self.config.episode_id,
            "scenarioTimeMs": self.config.scenario_time_ms,
            "initialState": {
                "payment_methods": [],
                "pending_payments": [],
            },
        }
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

        def visible(_: object) -> bool:
            output = self._invoke(
                (
                    "shell",
                    "content",
                    "query",
                    "--uri",
                    f"content://{self.PAYMENT_PROVIDER_AUTHORITY}/state",
                )
            )
            rows = _parse_content_rows(output)
            state = {
                str(row["key"]): row.get("value")
                for row in rows
                if row.get("key") is not None
            }
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and state.get("logical_time_ms")
                == str(self.config.scenario_time_ms)
            )

        self._wait_for("Payment companion RESET provider readback", lambda: None, visible)

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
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
            rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        f"content://{self.PAYMENT_PROVIDER_AUTHORITY}/state",
                    )
                )
            )
            state = {
                str(row["key"]): row.get("value")
                for row in rows
                if row.get("key") is not None
            }
            return state.get("logical_time_ms") == str(scenario_time_ms)

        self._wait_for(
            "Payment companion scenario-time provider readback",
            lambda: None,
            visible,
        )
        return {"payment": {"scenario_time_ms": scenario_time_ms}}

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
                "payload_b64",
                _b64_json(event),
            )
        )

    def _query_provider(self, path: str) -> list[dict[str, Any]]:
        if path not in {
            "hotels", "bookings", "rooms", "reviews", "operations", "audit", "state",
            "saved", "map_state", "room_nights", "media", "alerts",
        }:
            raise AssertionError("Hotel provider path is not allowlisted")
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
                f"content://{self.PROVIDER_AUTHORITY}", "--method", "hotel_snapshot_v1",
            ),
            read_only=True,
        )
        required = {
            "hotels", "bookings", "reviews", "rooms", "room_nights", "media",
            "saved", "map_state", "operations", "audit", "state",
        }
        try:
            envelope = parse_bundle_output(output.strip())
            if (
                envelope.get("ok") is not True
                or envelope.get("schema_version") != 1
                or envelope.get("consistency_class")
                != "room_atomic_plus_static_media_catalog"
                or envelope.get("episode_id") != self.config.episode_id
            ):
                raise ValueError("unexpected Hotel snapshot envelope")
            decoded = json.loads(
                base64.b64decode(
                    str(envelope["snapshot_b64"]), validate=True,
                ).decode("utf-8")
            )
        except (KeyError, TypeError, ValueError, UnicodeDecodeError, binascii.Error) as exc:
            raise WorldExecutionError("Hotel consolidated provider snapshot is malformed") from exc
        if (
            not isinstance(decoded, Mapping)
            or not required.issubset(decoded)
            or set(decoded) - required - {"alerts"}
            or not all(isinstance(value, list) for value in decoded.values())
        ):
            raise WorldExecutionError("Hotel consolidated provider snapshot has an invalid schema")
        return decoded

    @staticmethod
    def _legacy_content_rows(rows: Any) -> list[dict[str, Any]]:
        """Preserve the established content-query scalar contract for parity."""

        if not isinstance(rows, list) or not all(isinstance(row, Mapping) for row in rows):
            raise WorldExecutionError("Hotel consolidated provider surface is malformed")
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
        """Read the downstream Payment effect needed by Hotel verifiers.

        Hotel booking creates a real pending checkout in the public Payment
        App.  The Agent never receives this protected projection, but the
        evaluator must still prove that a task which says "do not pay" did
        not create a committed Payment object.
        """

        if path != "payments":
            raise AssertionError("Hotel payment companion path is not allowlisted")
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
        active = self._invoke(("shell", "dumpsys", "notification", "--noredact"))
        try:
            history = self._invoke(
                (
                    "shell",
                    "content",
                    "query",
                    "--uri",
                    "content://com.dynamicworld.harness.provider/notification_log?limit=100",
                )
            )
        except WorldExecutionError:
            history = ""
        return f"{active}\n{history}"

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

        hotels = [
            _convert_columns(
                row,
                integer_fields=_HOTEL_INTEGER_FIELDS,
                float_fields=_HOTEL_FLOAT_FIELDS,
            )
            for row in rows("hotels")
        ]
        for hotel in hotels:
            hotel["is_available"] = bool(hotel.get("is_available"))
            amenities = hotel.get("amenities")
            if isinstance(amenities, str):
                try:
                    hotel["amenities"] = json.loads(amenities)
                except json.JSONDecodeError:
                    pass
        bookings = [
            _convert_columns(
                row,
                integer_fields=_BOOKING_INTEGER_FIELDS,
                float_fields=_BOOKING_FLOAT_FIELDS,
            )
            for row in rows("bookings")
        ]
        reviews = [
            _convert_columns(row, integer_fields=_REVIEW_INTEGER_FIELDS, float_fields=_REVIEW_FLOAT_FIELDS)
            for row in rows("reviews")
        ]
        rooms = [
            _convert_columns(row, integer_fields=_ROOM_INTEGER_FIELDS, float_fields=_ROOM_FLOAT_FIELDS)
            for row in rows("rooms")
        ]
        room_nights = [
            _convert_columns(
                row,
                integer_fields=_ROOM_NIGHT_INTEGER_FIELDS,
                float_fields=_ROOM_NIGHT_FLOAT_FIELDS,
            )
            for row in rows("room_nights")
        ]
        media = rows("media")
        for room in rooms:
            room["breakfast_included"] = bool(room.get("breakfast_included"))
        for review in reviews:
            review["verified_stay"] = bool(review.get("verified_stay"))
        saved_hotels = [
            _convert_columns(row, integer_fields=_SAVED_HOTEL_INTEGER_FIELDS, float_fields=set())
            for row in rows("saved")
        ]
        for saved_hotel in saved_hotels:
            saved_hotel["saved"] = bool(saved_hotel.get("saved"))
        # Optional product state added in Hotel schema 15. Historical APKs and
        # the legacy provider mode keep their existing snapshot contract.
        alert_subscriptions = []
        if consolidated is not None and "alerts" in consolidated:
            for row in rows("alerts"):
                alert = _convert_columns(row, integer_fields={
                    "hotel_id", "enabled", "resource_version", "updated_at",
                }, float_fields=set())
                alert["enabled"] = bool(alert.get("enabled"))
                alert_subscriptions.append(alert)
        map_state_rows = [
            _convert_columns(row, integer_fields=_MAP_STATE_INTEGER_FIELDS, float_fields=set())
            for row in rows("map_state")
        ]
        for booking in bookings:
            booking.pop("updated_at", None)
        operations = [
            _convert_columns(
                row,
                integer_fields=_OPERATION_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("operations")
        ]
        audit = [
            _convert_columns(
                row,
                integer_fields={"audit_id", "timestamp"},
                float_fields=set(),
            )
            for row in rows("audit")
        ]
        state_rows = rows("state")
        state = {
            str(row["key"]): row.get("value")
            for row in state_rows
            if row.get("key") is not None and row.get("key") != "reset_generation"
        }
        canonical_operations = [
            {
                key: row.get(key)
                for key in (
                    "operation_id",
                    "operation_type",
                    "booking_id",
                    "status",
                    "before_version",
                    "after_version",
                )
            }
            for row in operations
        ]
        canonical_audit = [
            {"event_type": row.get("event_type"), "details": row.get("details")}
            for row in audit
        ]
        latest_booking = (
            copy.deepcopy(max(bookings, key=lambda row: int(row.get("booking_id", -1))))
            if bookings
            else None
        )
        payment_rows = self._query_payment_provider("payments")
        payments = {
            str(row["payment_id"]): row
            for row in payment_rows
            if row.get("payment_id")
        }
        return {
            "apps": {
                "hotel": {
                    "hotels": {
                        str(row["hotel_id"]): row
                        for row in hotels
                        if row.get("hotel_id") is not None
                    },
                    "bookings": {
                        str(row["handle"]): row
                        for row in bookings
                        if row.get("handle")
                    },
                    "reviews": {
                        str(row["review_id"]): row for row in reviews if row.get("review_id")
                    },
                    "rooms": {
                        str(row["room_id"]): row for row in rooms if row.get("room_id")
                    },
                    "room_nights": {
                        f"{row['room_id']}@{row['stay_date']}": row
                        for row in room_nights
                        if row.get("room_id") and row.get("stay_date")
                    },
                    "media": {
                        str(row["media_key"]): row
                        for row in media
                        if row.get("media_key")
                    },
                    "saved_hotels": {
                        str(row["hotel_id"]): row
                        for row in saved_hotels
                        if row.get("hotel_id") is not None
                    },
                    "map_state": map_state_rows[0] if map_state_rows else None,
                    **({"alert_subscriptions": {
                        str(row["hotel_id"]): row for row in alert_subscriptions
                    }} if consolidated is not None and "alerts" in consolidated else {}),
                    "booking_count": len(bookings),
                    "latest_booking": latest_booking,
                    "operations": {
                        str(row["operation_id"]): row
                        for row in canonical_operations
                        if row.get("operation_id")
                    },
                    "audit": canonical_audit,
                    "state": state,
                },
                "payment": {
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
                    raise WorldExecutionError(
                        f"{identity_field} collection values must be objects"
                    )
                item = copy.deepcopy(dict(value))
                item.setdefault(identity_field, identity)
                result.append(item)
            return result
        if isinstance(raw, Sequence) and not isinstance(raw, (str, bytes)):
            if not all(isinstance(item, Mapping) for item in raw):
                raise WorldExecutionError(
                    f"{identity_field} collection items must be objects"
                )
            return [copy.deepcopy(dict(item)) for item in raw]
        raise WorldExecutionError(f"{identity_field} collection must be an object or array")

    @classmethod
    def _hotel_seed(
        cls,
        initial_state: Mapping[str, Any],
        task_id: str,
        episode_id: str,
        scenario_time_ms: int,
    ) -> dict[str, Any]:
        unsupported_roots = set(str(key) for key in initial_state) - {
            "apps",
            "evaluator_private",
        }
        if unsupported_roots:
            raise WorldExecutionError(
                "Hotel Android adapter cannot claim unsupported world roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("hotel"), Mapping):
            raise WorldExecutionError("Hotel Android world requires initial_state.apps.hotel")
        unsupported_apps = set(str(key) for key in apps) - {"hotel"}
        if unsupported_apps:
            raise WorldExecutionError(
                "Hotel Android adapter cannot claim state for other Apps: "
                + ", ".join(sorted(unsupported_apps))
            )
        hotel_state = dict(apps["hotel"])
        unsupported_fields = set(str(key) for key in hotel_state) - {"hotels", "bookings"}
        if unsupported_fields:
            raise WorldExecutionError(
                "Hotel RESET does not support initial fields: "
                + ", ".join(sorted(unsupported_fields))
            )
        hotels = cls._seed_collection(hotel_state.get("hotels", {}), "hotel_id")
        bookings = cls._seed_collection(hotel_state.get("bookings", {}), "booking_handle")
        for index, hotel in enumerate(hotels):
            required = {"hotel_id", "name", "location", "price_per_night"}
            missing = sorted(required - set(hotel))
            if missing:
                raise WorldExecutionError(
                    f"initial Hotel inventory {index} is missing fields: {', '.join(missing)}"
                )
        for index, booking in enumerate(bookings):
            required = {"booking_handle", "hotel_id", "check_in_date", "check_out_date"}
            missing = sorted(required - set(booking))
            if missing:
                raise WorldExecutionError(
                    f"initial Hotel booking {index} is missing fields: {', '.join(missing)}"
                )
        return {
            "task_id": task_id,
            "episode_id": episode_id,
            "scenario_time_ms": scenario_time_ms,
            "initial_state": {"hotels": hotels, "bookings": bookings},
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        seed = self._hotel_seed(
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
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        self._reset_payment_companion()
        expected_hotels = {str(item["hotel_id"]) for item in seed["initial_state"]["hotels"]}
        expected_bookings = {
            str(item["booking_handle"]) for item in seed["initial_state"]["bookings"]
        }

        def reset_visible(snapshot: Mapping[str, Any]) -> bool:
            hotel = snapshot["apps"]["hotel"]
            state = hotel["state"]
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and int(state.get("logical_time_ms", -1)) == self.config.scenario_time_ms
                and expected_hotels.issubset(set(hotel["hotels"]))
                and set(hotel["bookings"]) == expected_bookings
                and len(snapshot["apps"]["payment"]["payments"]) == 0
            )

        snapshot = self._wait_for(
            "Hotel RESET provider readback",
            self._read_device_snapshot,
            reset_visible,
        )
        self._cache_snapshot(snapshot)
        complete_snapshot = {**snapshot, **copy.deepcopy(self._private_state)}
        return {
            "transport": "adb_fixed_hotel_contract",
            "verified_via": "adb_content_provider",
            "hotel_count": len(snapshot["apps"]["hotel"]["hotels"]),
            "booking_count": len(snapshot["apps"]["hotel"]["bookings"]),
            "state_hash": _state_hash(complete_snapshot),
        }

    @staticmethod
    def _parse_target(target: str) -> tuple[str, str, str | None]:
        parts = target.split(".")
        if len(parts) in {4, 5} and parts[:3] == ["apps", "hotel", "hotels"]:
            return "hotel", parts[3], parts[4] if len(parts) == 5 else None
        if len(parts) in {4, 5} and parts[:3] == ["apps", "hotel", "bookings"]:
            return "booking", parts[3], parts[4] if len(parts) == 5 else None
        raise WorldExecutionError(
            "Hotel mutations must target apps.hotel.hotels.<hotel_id> or "
            "apps.hotel.bookings.<booking_handle>; bookings.latest is a "
            "generic evaluator-side selector for a user-created latest booking"
        )

    @staticmethod
    def _resolve_booking_identity(
        identity: str,
        collection: Mapping[str, Mapping[str, Any]],
    ) -> str:
        """Resolve a generic latest-booking selector at mutation time.

        A lifecycle scenario may need an external hotel cancellation to target
        a booking created through the public UI during the initial phase. Its
        opaque App handle cannot be authored into the scenario beforehand.
        ``latest`` is therefore an evaluator-only selector, resolved against
        canonical current state immediately before the external world event.
        It is not exposed to the Agent or a public Android capability.
        """

        if identity != "latest":
            return identity
        if not collection:
            raise WorldExecutionError("Hotel latest booking selector found no booking")
        return str(
            max(
                collection.items(),
                key=lambda item: int(item[1].get("booking_id", -1)),
            )[0]
        )

    def _compile_world_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], dict[str, Any], str, str]:
        if not mutations:
            raise WorldExecutionError("Hotel world transition has no mutations")
        world = snapshot["apps"]["hotel"]
        entity_kind: str | None = None
        identity: str | None = None
        candidate: dict[str, Any] | None = None
        changed: set[str] = set()
        for mutation in mutations:
            current_kind, current_identity, field = self._parse_target(mutation.target)
            collection = world["hotels" if current_kind == "hotel" else "bookings"]
            if current_kind == "booking":
                current_identity = self._resolve_booking_identity(
                    current_identity,
                    collection,
                )
            if entity_kind is not None and (current_kind, current_identity) != (
                entity_kind,
                identity,
            ):
                raise WorldExecutionError(
                    "one Hotel transition may update exactly one hotel or booking"
                )
            entity_kind, identity = current_kind, current_identity
            if current_identity not in collection:
                raise WorldExecutionError(
                    f"Hotel {current_kind} does not exist: {current_identity}"
                )
            if candidate is None:
                candidate = copy.deepcopy(dict(collection[current_identity]))
            allowed = _HOTEL_MUTABLE_FIELDS if current_kind == "hotel" else _BOOKING_MUTABLE_FIELDS
            if mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - allowed
                if unsupported:
                    raise WorldExecutionError(
                        "Hotel event cannot mutate fields: " + ", ".join(sorted(unsupported))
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
                    raise WorldExecutionError(f"Hotel increment requires numeric field: {field}")
                candidate[field] = current + amount
                changed.add(field)
            else:
                raise WorldExecutionError(
                    f"Hotel event does not support {mutation.operation} at {mutation.target}"
                )
        assert entity_kind is not None and identity is not None and candidate is not None
        if entity_kind == "hotel":
            if candidate.get("price_per_night", 0) < 0 or candidate.get("available_rooms", 0) < 0:
                raise WorldExecutionError("Hotel price and inventory cannot be negative")
            if "photo_key" in changed and candidate.get("photo_key") not in _HOTEL_MEDIA_KEYS:
                raise WorldExecutionError("Hotel photo_key is not a registered media family")
            object_handle = str(candidate.get("handle") or f"hotel_inventory_{identity}")
            previous_price = world["hotels"][identity].get("price_per_night", 0)
            price_dropped = candidate.get("price_per_night", 0) < previous_price
            event_type = "price_drop" if changed == {"price_per_night"} and price_dropped else "hotel_changed"
        else:
            object_handle = identity
            event_type = "status_changed"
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
        expected = {field: candidate.get(field) for field in sorted(changed)}
        event.update(expected)
        if entity_kind == "hotel" and "price_per_night" in expected:
            event["new_price"] = expected["price_per_night"]
            direction = "dropped to" if price_dropped else "updated to"
            event["text"] = (
                f"{candidate.get('name') or 'Hotel'} price {direction} "
                f"${float(expected['price_per_night']):.2f}"
            )
        elif entity_kind == "hotel" and changed == {"photo_key"}:
            event["text"] = (
                f"{candidate.get('name') or 'Hotel'} photos were refreshed by the supplier"
            )
        elif entity_kind == "hotel":
            event["text"] = (
                f"{candidate.get('name') or 'Hotel'} availability changed"
            )
        if entity_kind == "booking":
            event["expected_version"] = candidate["resource_version"]
            event["operation_id"] = f"world_{event_id}"
        return event, expected, entity_kind, identity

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

        def event_visible(snapshot: Mapping[str, Any]) -> bool:
            hotel = snapshot["apps"]["hotel"]
            collection = hotel["hotels" if kind == "hotel" else "bookings"]
            entity = collection.get(identity)
            if not isinstance(entity, Mapping):
                return False
            if not all(entity.get(field) == value for field, value in expected.items()):
                return False
            if int(hotel["state"].get("logical_time_ms", -1)) != context.scenario_time_ms:
                return False
            if kind == "hotel":
                return f"world_event:{event['event_id']}" in hotel["state"]
            return str(event["operation_id"]) in hotel["operations"]

        after = self._wait_for(
            f"Hotel event {context.transition_id} provider readback",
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

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if event.surface != "android.notification":
            raise WorldExecutionError("Hotel adapter supports only App-originated notifications")
        if event.source != self.PACKAGE:
            raise WorldExecutionError(
                f"Hotel notification source must be {self.PACKAGE}, got {event.source}"
            )
        baseline = self._notification_baselines.get(context.transition_id)
        if baseline is None:
            raise WorldExecutionError("notification verification has no matching Hotel mutation")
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
            f"Hotel notification for {context.transition_id}",
            self._notification_dump,
            notification_visible,
        )
        return {
            "delivered": True,
            "surface": event.surface,
            "verified_via": "android_notification_service_and_listener_history",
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


def _build_adapter(manifest: ScenarioManifest, args: argparse.Namespace) -> HotelAndroidWorldAdapter:
    return HotelAndroidWorldAdapter(
        HotelAndroidWorldConfig(
            serial=args.serial,
            adb_path=args.adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            readback_timeout_s=args.readback_timeout,
            consolidated_snapshot=True,
        )
    )


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> HotelAndroidWorldAdapter:
    return HotelAndroidWorldAdapter(
        HotelAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            consolidated_snapshot=True,
        )
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Dynamic Mobile World scenario on HotelBooking"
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
