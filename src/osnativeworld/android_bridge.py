"""Host bridges for Android provider contracts invoked directly through ADB.

The bridges never read Harness SQLite files or notification private extras,
which keeps host evaluation on the same paths as an agent runtime.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import os
import re
import shlex
import subprocess
from dataclasses import dataclass, field
from typing import Any, Mapping

from .android_transport import AndroidTransportEpochLost


class _BoundedAuditLog(list[dict[str, Any]]):
    """List-compatible diagnostic ring that cannot grow for daemon lifetime."""

    def __init__(self, max_items: int = 512) -> None:
        super().__init__()
        self.max_items = max_items

    def append(self, item: dict[str, Any]) -> None:
        if len(self) >= self.max_items:
            del self[: len(self) - self.max_items + 1]
        super().append(item)


def _utf8_b64(value: str) -> str:
    """Canonical no-newline base64 for ADB content-call string values."""

    return base64.b64encode(value.encode("utf-8")).decode("ascii")


def _redacted_audit_request(extras: Mapping[str, Any] | None) -> dict[str, Any]:
    """Keep transport diagnostics without retaining reversible user text.

    Free-form text crosses the ADB content-call boundary in ``*_b64`` fields.
    Persisting those values in a bridge audit would silently defeat the
    Android receipt's content-minimization guarantees, so audits retain only a
    byte count and SHA-256 digest.
    """

    redacted: dict[str, Any] = {}
    for key, value in (extras or {}).items():
        if not key.endswith("_b64"):
            redacted[key] = value
            continue
        encoded = str(value)
        try:
            raw = base64.b64decode(encoded, validate=True)
        except (binascii.Error, TypeError, ValueError):
            raw = encoded.encode("utf-8", errors="replace")
        redacted[key] = {
            "redacted": True,
            "byte_length": len(raw),
            "sha256": hashlib.sha256(raw).hexdigest(),
        }
    return redacted


class AndroidContentProviderNotFound(RuntimeError):
    """Android resolved no provider, so no requested operation was executed."""


def _adb_content_call(adb: str, serial: str, authority: str, method: str,
                      extras: Mapping[str, Any] | None = None,
                      *, timeout_seconds: float = 30.0) -> dict[str, Any]:
    remote = ["content", "call", "--uri", f"content://{authority}", "--method", method]
    for key, value in (extras or {}).items():
        if isinstance(value, bool):
            kind, rendered = "b", ("true" if value else "false")
        elif isinstance(value, int):
            kind = "i" if key in {"max_events", "max_messages", "expected_version"} else "l"
            rendered = str(value)
        else:
            kind, rendered = "s", str(value)
            if ":" in rendered or "\n" in rendered or "\r" in rendered:
                raise ValueError(f"android_content_string_binding_unsafe:{key}")
        remote.extend(["--extra", f"{key}:{kind}:{rendered}"])
    # adb shell historically joins argv without preserving embedded spaces;
    # pass one shell-quoted command so user-visible titles/bodies stay intact.
    cmd = [adb, "-s", serial, "shell", shlex.join(remote)]
    proc = subprocess.run(
        cmd,
        check=True,
        capture_output=True,
        text=True,
        timeout=max(0.1, timeout_seconds),
    )
    raw = proc.stdout.strip()
    if "Bundle[" not in raw:
        if "Could not find provider:" in raw + proc.stderr:
            raise AndroidContentProviderNotFound("android_content_provider_not_found")
        # `adb shell content call` can exit zero while Android prints a
        # provider-access failure instead of a Bundle.  Do not reinterpret an
        # absent envelope as an epoch change.
        raise RuntimeError("android_content_call_missing_bundle")
    return parse_bundle_output(raw)


def _adb_capability_call(
    adb: str,
    serial: str,
    authority: str,
    method: str,
    extras: Mapping[str, Any] | None,
    *,
    expected_episode_id: str | None,
    timeout_seconds: float,
) -> dict[str, Any]:
    payload = dict(extras or {})
    if expected_episode_id is not None:
        payload["expected_episode_id"] = expected_episode_id
    result = _adb_content_call(
        adb,
        serial,
        authority,
        method,
        payload,
        timeout_seconds=timeout_seconds,
    )
    if expected_episode_id is not None:
        actual_episode_id = result.get("episode_id")
        if not isinstance(actual_episode_id, str) or not actual_episode_id:
            raise RuntimeError(f"android_capability_episode_missing:{authority}")
        if actual_episode_id != expected_episode_id:
            raise AndroidTransportEpochLost(
                f"android_capability_episode_changed:{authority}"
            )
    return result


def _adb_capability_read_call(
    adb: str,
    serial: str,
    authority: str,
    method: str,
    extras: Mapping[str, Any] | None,
    *,
    expected_episode_id: str | None,
    timeout_seconds: float,
) -> dict[str, Any]:
    """Retry one idempotent read when Android returned no usable envelope.

    A real, non-empty episode mismatch remains terminal. Mutating capability
    calls deliberately continue to use `_adb_capability_call` directly.
    """

    for attempt in range(2):
        try:
            return _adb_capability_call(
                adb,
                serial,
                authority,
                method,
                extras,
                expected_episode_id=expected_episode_id,
                timeout_seconds=timeout_seconds,
            )
        except RuntimeError as exc:
            transient = str(exc).startswith((
                "android_content_call_missing_bundle",
                "android_capability_episode_missing:",
            ))
            if attempt == 0 and transient:
                continue
            raise
    raise AssertionError("unreachable")


@dataclass
class AndroidEventStream:
    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.harness.provider"
    session_id: str | None = None
    client_id: str | None = None
    max_events: int = 100
    ttl_ms: int = 900_000
    audit_log: list[dict[str, Any]] = field(default_factory=list, init=False, repr=False)

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")

    def _call(self, method: str, extras: Mapping[str, Any] | None = None) -> dict[str, Any]:
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/events", method, extras,
        )
        self.audit_log.append({
            "method": method,
            "request": dict(extras or {}),
            "response": dict(result),
        })
        return result

    def register(self, *, client_id: str = "osnativeworld", max_events: int = 100,
                 ttl_ms: int = 900_000, start_sequence: int | None = None) -> dict[str, Any]:
        extras: dict[str, Any] = {"client_id": client_id, "max_events": max_events, "ttl_ms": ttl_ms}
        if start_sequence is not None:
            extras["start_sequence"] = start_sequence
        result = self._call("events_register", extras)
        if result.get("ok"):
            self.session_id = str(result.get("session_id"))
            self.client_id = client_id
            self.max_events = max_events
            self.ttl_ms = ttl_ms
        return result

    def renew(self) -> dict[str, Any]:
        if not self.client_id:
            raise RuntimeError("register the event stream first")
        expected_session = self.session_id
        result = self.register(
            client_id=self.client_id,
            max_events=self.max_events,
            ttl_ms=self.ttl_ms,
        )
        if result.get("ok") and expected_session and self.session_id != expected_session:
            # Keep the last trusted identity latched. Otherwise a provider
            # reset would fail once, then silently accept the replacement
            # cursor on the next renew and could skip unacknowledged events.
            self.session_id = expected_session
            raise AndroidTransportEpochLost(
                "event_stream_session_changed_during_renewal"
            )
        return result

    def drain(self, *, after_sequence: int | None = None, max_events: int | None = None) -> dict[str, Any]:
        if not self.session_id:
            raise RuntimeError("register the event stream first")
        extras: dict[str, Any] = {"session_id": self.session_id}
        if after_sequence is not None:
            extras["after_sequence"] = after_sequence
        if max_events is not None:
            extras["max_events"] = max_events
        result = self._call("events_drain", extras)
        if not result.get("ok"):
            result["events"] = []
            return result
        raw = result.get("events_json", "[]")
        try:
            events = json.loads(raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_events_json") from exc
        if not isinstance(events, list):
            raise RuntimeError("invalid_events_json")
        result["events"] = events
        return result

    def ack(self, through_sequence: int) -> dict[str, Any]:
        if not self.session_id:
            raise RuntimeError("register the event stream first")
        return self._call("events_ack", {"session_id": self.session_id, "through_sequence": through_sequence})

    def unregister(self) -> dict[str, Any]:
        if not self.session_id:
            return {"ok": True}
        result = self._call("events_unregister", {"session_id": self.session_id})
        self.session_id = None
        self.client_id = None
        return result

    def effect_status(self, operation_key: str) -> dict[str, Any]:
        return self._call("effect_status", {"operation_key": operation_key})

    def reset_status(self) -> dict[str, Any]:
        return self._call("reset_status")

    def ingress_barrier(
        self,
        *,
        user_session_id: str,
        world_sequence: int,
    ) -> dict[str, Any]:
        """Atomically freeze the user tail for this exact delivered world row."""

        if not self.session_id:
            raise RuntimeError("register the event stream first")
        normalized_user_session = str(user_session_id).strip()
        if not normalized_user_session:
            raise ValueError("user_session_id_must_not_be_empty")
        if isinstance(world_sequence, bool) or not isinstance(world_sequence, int):
            raise ValueError("world_sequence_must_be_an_integer")
        if world_sequence < 1:
            raise ValueError("world_sequence_must_be_positive")
        return self._call(
            "ingress_barrier",
            {
                "user_session_id": normalized_user_session,
                "world_session_id": self.session_id,
                "world_sequence": world_sequence,
            },
        )


@dataclass
class AndroidUserMessageStream:
    """Independent durable stream for Android user instructions/replies."""

    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.harness.provider"
    session_id: str | None = None
    client_id: str | None = None
    max_messages: int = 100
    ttl_ms: int = 900_000
    audit_log: list[dict[str, Any]] = field(default_factory=list, init=False, repr=False)

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")

    def _call(self, method: str, extras: Mapping[str, Any] | None = None) -> dict[str, Any]:
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/user_messages", method, extras,
        )
        self.audit_log.append({
            "method": method,
            "request": dict(extras or {}),
            "response": dict(result),
        })
        return result

    def register(
        self,
        *,
        client_id: str = "osnativeworld-user-messages",
        max_messages: int = 100,
        ttl_ms: int = 900_000,
        start_sequence: int | None = None,
    ) -> dict[str, Any]:
        extras: dict[str, Any] = {
            "client_id": client_id,
            "max_messages": max_messages,
            "ttl_ms": ttl_ms,
        }
        if start_sequence is not None:
            extras["start_sequence"] = start_sequence
        result = self._call("user_messages_register", extras)
        if result.get("ok"):
            self.session_id = str(result.get("session_id"))
            self.client_id = client_id
            self.max_messages = max_messages
            self.ttl_ms = ttl_ms
        return result

    def renew(self) -> dict[str, Any]:
        if not self.client_id:
            raise RuntimeError("register the user-message stream first")
        expected_session = self.session_id
        result = self.register(
            client_id=self.client_id,
            max_messages=self.max_messages,
            ttl_ms=self.ttl_ms,
        )
        if result.get("ok") and expected_session and self.session_id != expected_session:
            self.session_id = expected_session
            raise AndroidTransportEpochLost(
                "user_message_stream_session_changed_during_renewal"
            )
        return result

    def drain(
        self,
        *,
        after_sequence: int | None = None,
        max_messages: int | None = None,
    ) -> dict[str, Any]:
        if not self.session_id:
            raise RuntimeError("register the user-message stream first")
        extras: dict[str, Any] = {"session_id": self.session_id}
        if after_sequence is not None:
            extras["after_sequence"] = after_sequence
        if max_messages is not None:
            extras["max_messages"] = max_messages
        result = self._call("user_messages_drain", extras)
        if not result.get("ok"):
            result["messages"] = []
            return result
        raw = result.get("messages_json", "[]")
        try:
            messages = json.loads(raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_messages_json") from exc
        if not isinstance(messages, list):
            raise RuntimeError("invalid_messages_json")
        result["messages"] = messages
        return result

    def ack(self, through_sequence: int) -> dict[str, Any]:
        if not self.session_id:
            raise RuntimeError("register the user-message stream first")
        return self._call(
            "user_messages_ack",
            {"session_id": self.session_id, "through_sequence": through_sequence},
        )

    def status(self) -> dict[str, Any]:
        if not self.session_id:
            raise RuntimeError("register the user-message stream first")
        return self._call("user_messages_status", {"session_id": self.session_id})

    def unregister(self) -> dict[str, Any]:
        if not self.session_id:
            return {"ok": True}
        result = self._call("user_messages_unregister", {"session_id": self.session_id})
        self.session_id = None
        self.client_id = None
        return result


@dataclass
class AndroidCalendarBridge:
    """Structured Calendar capability adapter for the host ToolGateway."""

    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.calendar.provider"
    expected_episode_id: str | None = None

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")

    def get_event(self, handle: str, *, timeout_seconds: float = 30.0) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "calendar_get_event",
            {"handle": handle},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def list_events(self, *, timeout_seconds: float = 30.0) -> dict[str, Any]:
        result = _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "calendar_list_events",
            {},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )
        if result.get("ok") is not True:
            return result
        raw_events = result.get("events_json")
        try:
            events = json.loads(str(raw_events))
        except (TypeError, ValueError) as exc:
            raise RuntimeError("calendar_event_list_invalid_json") from exc
        if not isinstance(events, list) or any(
            not isinstance(item, Mapping) for item in events
        ):
            raise RuntimeError("calendar_event_list_invalid_shape")
        return {
            key: value
            for key, value in result.items()
            if key != "events_json"
        } | {"events": [dict(item) for item in events]}

    def snapshot_events(self, *, timeout_seconds: float = 30.0) -> dict[str, Any]:
        """Read the evaluator event projection from one explicit Room transaction."""

        result = _adb_capability_read_call(
            self.adb,
            self.serial,
            self.authority,
            "calendar_snapshot_v1",
            {},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )
        if result.get("ok") is not True:
            return result
        try:
            if (
                result.get("schema_version") != 1
                or result.get("consistency_class") != "room_atomic"
            ):
                raise ValueError("calendar_snapshot_envelope_invalid")
            decoded = json.loads(
                base64.b64decode(
                    str(result["snapshot_b64"]), validate=True,
                ).decode("utf-8")
            )
        except (KeyError, TypeError, ValueError, UnicodeDecodeError, binascii.Error) as exc:
            raise RuntimeError("calendar_snapshot_invalid_json") from exc
        if (
            not isinstance(decoded, Mapping)
            or set(decoded) != {"events"}
            or not isinstance(decoded["events"], list)
            or any(not isinstance(item, Mapping) for item in decoded["events"])
        ):
            raise RuntimeError("calendar_snapshot_invalid_shape")
        return {
            key: value
            for key, value in result.items()
            if key != "snapshot_b64"
        } | {"events": [dict(item) for item in decoded["events"]]}

    def create_event(self, *, operation_id: str, title: str, start_time: int, end_time: int,
                     location: str = "", description: str = "",
                     conference_url: str = "", rsvp_status: str = "",
                     timeout_seconds: float = 30.0) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "operation_id": operation_id,
            "title_b64": _utf8_b64(title),
            "start_time": start_time,
            "end_time": end_time,
            "location_b64": _utf8_b64(location),
            "description_b64": _utf8_b64(description),
        }
        if conference_url:
            payload["conference_url_b64"] = _utf8_b64(conference_url)
        if rsvp_status:
            payload["rsvp_status"] = rsvp_status
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "calendar_create_event",
            payload,
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def update_event(self, *, operation_id: str, handle: str, expected_version: int,
                     title: str, start_time: int, end_time: int,
                     location: str = "", description: str = "",
                     recurrence_rule: str = "",
                     edit_scope: str = "series",
                     conference_url: str = "",
                     rsvp_status: str = "",
                     timeout_seconds: float = 30.0) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "operation_id": operation_id,
            "handle": handle,
            "expected_version": expected_version,
            "title_b64": _utf8_b64(title),
            "start_time": start_time,
            "end_time": end_time,
            "location_b64": _utf8_b64(location),
            "description_b64": _utf8_b64(description),
            "recurrence_rule": recurrence_rule,
            "edit_scope": edit_scope,
        }
        if conference_url:
            payload["conference_url_b64"] = _utf8_b64(conference_url)
        if rsvp_status:
            payload["rsvp_status"] = rsvp_status
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "calendar_update_event",
            payload,
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def cancel_event(self, *, operation_id: str, handle: str, expected_version: int,
                     timeout_seconds: float = 30.0) -> dict[str, Any]:
        return _adb_capability_call(self.adb, self.serial, self.authority, "calendar_cancel_event", {
            "operation_id": operation_id, "handle": handle, "expected_version": expected_version,
        }, expected_episode_id=self.expected_episode_id, timeout_seconds=timeout_seconds)

    def outbox_status(self, operation_id: str, *, timeout_seconds: float = 30.0) -> dict[str, Any]:
        return _adb_capability_call(self.adb, self.serial, self.authority, "calendar_outbox_status", {
            "operation_id": operation_id,
        }, expected_episode_id=self.expected_episode_id, timeout_seconds=timeout_seconds)

    def reset_status(self) -> dict[str, Any]:
        return _adb_content_call(self.adb, self.serial, self.authority, "calendar_reset_status")


@dataclass
class AndroidHotelBridge:
    """Structured HotelBooking capability adapter for the host ToolGateway.

    The Android Provider deliberately returns a redacted booking projection:
    guest contact, passport, date-of-birth, and other form fields never cross
    this boundary.  The model receives only fields needed to steward the
    booking and an opaque scoped handle.
    """

    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.hotelbooking.provider"
    expected_episode_id: str | None = None

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")

    def get_booking(
        self,
        handle: str,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_get_booking",
            {"handle": handle},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def search_hotels(
        self,
        *,
        location: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_search_hotels",
            {"location_b64": _utf8_b64(location)},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def get_cancellation_quote(
        self,
        handle: str,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_get_cancellation_quote",
            {"handle": handle},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def get_booking_quote(
        self,
        *,
        hotel_handle: str,
        check_in_date: str,
        check_out_date: str,
        num_guests: int = 1,
        num_rooms: int = 1,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_get_booking_quote",
            {
                "hotel_handle": hotel_handle,
                "check_in_date": check_in_date,
                "check_out_date": check_out_date,
                "num_guests": num_guests,
                "num_rooms": num_rooms,
            },
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def create_booking(
        self,
        *,
        operation_id: str,
        hotel_handle: str,
        guest_name: str,
        check_in_date: str,
        check_out_date: str,
        offer_id: str,
        expected_total_price_minor: int,
        currency: str,
        offer_expires_at: int,
        num_guests: int = 1,
        num_rooms: int = 1,
        guest_phone: str = "",
        guest_email: str = "",
        special_requests: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_create_booking",
            {
                "operation_id": operation_id,
                "hotel_handle": hotel_handle,
                "guest_name_b64": _utf8_b64(guest_name),
                "guest_phone_b64": _utf8_b64(guest_phone),
                "guest_email_b64": _utf8_b64(guest_email),
                "check_in_date": check_in_date,
                "check_out_date": check_out_date,
                "num_guests": num_guests,
                "num_rooms": num_rooms,
                "special_requests_b64": _utf8_b64(special_requests),
                "offer_id": offer_id,
                "expected_total_price_minor": expected_total_price_minor,
                "currency": currency,
                "offer_expires_at": offer_expires_at,
            },
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def cancel_booking(
        self,
        *,
        operation_id: str,
        handle: str,
        expected_version: int,
        quote_id: str,
        expected_refundable_amount_minor: int,
        expected_cancellation_fee_minor: int,
        currency: str,
        quote_expires_at: int,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_cancel_booking",
            {
                "operation_id": operation_id,
                "handle": handle,
                "expected_version": expected_version,
                "quote_id": quote_id,
                "expected_refundable_amount_minor": expected_refundable_amount_minor,
                "expected_cancellation_fee_minor": expected_cancellation_fee_minor,
                "currency": currency,
                "quote_expires_at": quote_expires_at,
            },
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def outbox_status(
        self,
        operation_id: str,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_outbox_status",
            {"operation_id": operation_id},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def recover_outbox(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return _adb_capability_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_recover_outbox",
            {},
            expected_episode_id=self.expected_episode_id,
            timeout_seconds=timeout_seconds,
        )

    def reset_status(self) -> dict[str, Any]:
        return _adb_content_call(
            self.adb,
            self.serial,
            self.authority,
            "hotel_reset_status",
        )


@dataclass
class AndroidSmsBridge:
    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.sms.provider"

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")

    def injection_status(self, event_id: str) -> dict[str, Any]:
        return _adb_content_call(self.adb, self.serial, self.authority, "sms_injection_status", {
            "event_id": event_id,
        })

    def reset_status(self) -> dict[str, Any]:
        return _adb_content_call(self.adb, self.serial, self.authority, "sms_reset_status")


@dataclass
class AndroidSystemBridge:
    """Real Android system-state and user-notification capability adapter."""

    serial: str = "emulator-5554"
    adb: str = ""
    authority: str = "com.dynamicworld.harness.provider"
    audit_log: list[dict[str, Any]] = field(
        default_factory=_BoundedAuditLog,
        init=False,
        repr=False,
    )

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")

    def _call(self, method: str, extras: Mapping[str, Any] | None = None) -> dict[str, Any]:
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/system", method, extras,
        )
        request_payload = _redacted_audit_request(extras)
        self.audit_log.append({
            "method": method,
            "request": request_payload,
            "response": dict(result),
        })
        return result

    def get_state(self, *, timeout_seconds: float = 30.0) -> dict[str, Any]:
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/system", "system_get_state",
            timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": "system_get_state", "request": {}, "response": dict(result),
        })
        if not result.get("ok"):
            return result
        raw = result.get("network_transports_json", "[]")
        try:
            transports = json.loads(str(raw))
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_network_transports_json") from exc
        if not isinstance(transports, list) or not all(isinstance(item, str) for item in transports):
            raise RuntimeError("invalid_network_transports_json")
        result["network_transports"] = transports
        return result

    def monitor_start(self) -> dict[str, Any]:
        return self._call("system_monitor_start")

    def monitor_status(self) -> dict[str, Any]:
        return self._call("system_monitor_status")

    def monitor_stop(self) -> dict[str, Any]:
        return self._call("system_monitor_stop")

    def list_active_notifications(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Read the NotificationListener's current visible set.

        Android exposes only Harness-generated opaque notification IDs. Raw
        ``StatusBarNotification.key`` values and PendingIntents never cross the
        Provider boundary.
        """

        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/system",
            "notifications_list_active",
            timeout_seconds=timeout_seconds,
        )
        notifications_raw = str(result.get("notifications_json", ""))
        self.audit_log.append({
            "method": "notifications_list_active",
            "request": {},
            "response": {
                key: value
                for key, value in result.items()
                if key != "notifications_json"
            } | {
                "notifications_json": {
                    "redacted": True,
                    "byte_length": len(notifications_raw.encode("utf-8")),
                    "sha256": hashlib.sha256(
                        notifications_raw.encode("utf-8")
                    ).hexdigest(),
                },
            },
        })
        if not result.get("ok"):
            return result
        raw = result.get("notifications_json", "[]")
        try:
            notifications = json.loads(str(raw))
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_notifications_json") from exc
        if not isinstance(notifications, list) or not all(
            isinstance(item, dict) for item in notifications
        ):
            raise RuntimeError("invalid_notifications_json")
        result["notifications"] = notifications
        return result

    def list_document_grants(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Read the current persisted SAF grant set without exposing URIs.

        The Android provider projects every persisted content URI to an opaque
        ``document_ref`` before it crosses the process boundary. The host keeps
        the serialized list out of its diagnostic audit for the same reason it
        redacts notification text: filenames can contain user data.
        """

        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/system",
            "documents_list_grants",
            timeout_seconds=timeout_seconds,
        )
        documents_raw = str(result.get("documents_json", ""))
        self.audit_log.append({
            "method": "documents_list_grants",
            "request": {},
            "response": {
                key: value
                for key, value in result.items()
                if key != "documents_json"
            } | {
                "documents_json": {
                    "redacted": True,
                    "byte_length": len(documents_raw.encode("utf-8")),
                    "sha256": hashlib.sha256(
                        documents_raw.encode("utf-8")
                    ).hexdigest(),
                },
            },
        })
        if not result.get("ok"):
            return result
        raw = result.get("documents_json", "[]")
        try:
            documents = json.loads(str(raw))
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_documents_json") from exc
        if not isinstance(documents, list) or not all(
            isinstance(item, dict) for item in documents
        ):
            raise RuntimeError("invalid_documents_json")
        result["documents"] = documents
        return result

    def search_contacts(
        self,
        *,
        query: str = "",
        max_results: int = 20,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Query Android ContactsContract without exposing provider controls."""

        extras: dict[str, Any] = {"max_results": max_results}
        if query:
            extras["query_b64"] = _utf8_b64(query)
        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/system",
            "os_contacts_search",
            extras,
            timeout_seconds=timeout_seconds,
        )
        contacts_raw = str(result.get("contacts_json", ""))
        self.audit_log.append({
            "method": "os_contacts_search",
            "request": _redacted_audit_request(extras),
            "response": {
                key: value
                for key, value in result.items()
                if key != "contacts_json"
            } | {
                "contacts_json": {
                    "redacted": True,
                    "byte_length": len(contacts_raw.encode("utf-8")),
                    "sha256": hashlib.sha256(
                        contacts_raw.encode("utf-8")
                    ).hexdigest(),
                },
            },
        })
        if result.get("ok") is not True:
            return result
        try:
            contacts = json.loads(contacts_raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_contacts_json") from exc
        if not isinstance(contacts, list) or not all(
            isinstance(item, dict) for item in contacts
        ):
            raise RuntimeError("invalid_contacts_json")
        result.pop("contacts_json", None)
        result["contacts"] = contacts
        return result

    def query_calendar(
        self,
        *,
        start_time: int,
        end_time: int,
        text_query: str = "",
        include_cancelled: bool = False,
        max_results: int = 20,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Query Android CalendarContract without exposing provider controls."""

        extras: dict[str, Any] = {
            "start_time": start_time,
            "end_time": end_time,
            "include_cancelled": include_cancelled,
            "max_results": max_results,
        }
        if text_query:
            extras["text_query_b64"] = _utf8_b64(text_query)
        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/system",
            "os_calendar_query",
            extras,
            timeout_seconds=timeout_seconds,
        )
        events_raw = str(result.get("events_json", ""))
        self.audit_log.append({
            "method": "os_calendar_query",
            "request": _redacted_audit_request(extras),
            "response": {
                key: value
                for key, value in result.items()
                if key != "events_json"
            } | {
                "events_json": {
                    "redacted": True,
                    "byte_length": len(events_raw.encode("utf-8")),
                    "sha256": hashlib.sha256(
                        events_raw.encode("utf-8")
                    ).hexdigest(),
                },
            },
        })
        if result.get("ok") is not True:
            return result
        try:
            events = json.loads(events_raw)
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_calendar_events_json") from exc
        if not isinstance(events, list) or not all(
            isinstance(item, dict) for item in events
        ):
            raise RuntimeError("invalid_calendar_events_json")
        result.pop("events_json", None)
        result["events"] = events
        return result

    def dismiss_notification(
        self,
        *,
        operation_id: str,
        notification_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "os_notification_dismiss",
            operation_id=operation_id,
            extras={"notification_id": notification_id},
            timeout_seconds=timeout_seconds,
        )

    def _native_action(
        self,
        method: str,
        *,
        operation_id: str,
        extras: Mapping[str, Any] | None = None,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Invoke one fixed Android-native action contract.

        This helper is deliberately private: callers and models receive only
        the explicit methods below, never an arbitrary provider method or an
        ``adb shell`` capability.
        """

        payload = {"operation_key": operation_id, **dict(extras or {})}
        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/system",
            method,
            payload,
            timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": method,
            "request": _redacted_audit_request(payload),
            "response": dict(result),
        })
        return result

    def set_audio_volume(
        self,
        *,
        operation_id: str,
        stream: str,
        level_percent: int,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "os_set_audio_volume",
            operation_id=operation_id,
            extras={"stream": stream, "level_percent": level_percent},
            timeout_seconds=timeout_seconds,
        )

    def set_ringer_mode(
        self,
        *,
        operation_id: str,
        mode: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "os_set_ringer_mode",
            operation_id=operation_id,
            extras={"mode": mode},
            timeout_seconds=timeout_seconds,
        )

    def set_display_brightness(
        self,
        *,
        operation_id: str,
        level_percent: int,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "os_set_display_brightness",
            operation_id=operation_id,
            extras={"level_percent": level_percent},
            timeout_seconds=timeout_seconds,
        )

    def set_auto_brightness(
        self,
        *,
        operation_id: str,
        enabled: bool,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "os_set_auto_brightness",
            operation_id=operation_id,
            extras={"enabled": enabled},
            timeout_seconds=timeout_seconds,
        )

    def set_do_not_disturb(
        self,
        *,
        operation_id: str,
        mode: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "os_set_do_not_disturb",
            operation_id=operation_id,
            extras={"mode": mode},
            timeout_seconds=timeout_seconds,
        )

    def clipboard_set(
        self,
        *,
        operation_id: str,
        text: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "clipboard_set",
            operation_id=operation_id,
            extras={"text_b64": _utf8_b64(text)},
            timeout_seconds=timeout_seconds,
        )

    def clipboard_clear(
        self,
        *,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._native_action(
            "clipboard_clear",
            operation_id=operation_id,
            timeout_seconds=timeout_seconds,
        )

    def gui_input_set_text(
        self,
        *,
        text: str,
        package_name: str,
        resource_id: str,
        class_name: str,
        bounds: tuple[int, int, int, int],
        previous_text: str,
        readback_timeout_ms: int = 2_000,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Set one visible editable node through Android Accessibility.

        This transport is deliberately not a model-visible OS action and does
        not create an effect-ledger receipt.  The public model capability
        remains ``os_gui_type_text`` for both benchmark treatments.
        """

        if len(bounds) != 4:
            raise ValueError("gui_input_bounds_must_have_four_coordinates")
        previous_bytes = previous_text.encode("utf-8")
        extras = {
            "text_b64": _utf8_b64(text),
            "target_package": package_name,
            "target_resource_id_b64": _utf8_b64(resource_id),
            "target_class_name_b64": _utf8_b64(class_name),
            "target_left": int(bounds[0]),
            "target_top": int(bounds[1]),
            "target_right": int(bounds[2]),
            "target_bottom": int(bounds[3]),
            "previous_text_utf8_length": len(previous_bytes),
            "previous_text_sha256": hashlib.sha256(previous_bytes).hexdigest(),
            "readback_timeout_ms": int(readback_timeout_ms),
        }
        try:
            result = _adb_content_call(
                self.adb,
                self.serial,
                f"{self.authority}/system",
                "gui_input_set_text",
                extras,
                timeout_seconds=timeout_seconds,
            )
        except AndroidContentProviderNotFound:
            # Only a proven absent provider permits the existing GUI fallback.
            # Unknown envelopes/timeouts can follow a write: never replay those.
            result = {}
        # The legacy Harness provider is intentionally absent from the current
        # API-37 image.  Debug Agent APKs expose one shell-only, GUI-only
        # Accessibility transport so Unicode entry remains available to both
        # benchmark treatments without granting structured App/OS state.
        if not result:
            result = _adb_content_call(
                self.adb,
                self.serial,
                "org.osnative.agent.research.provider/gui",
                "gui_input_set_text",
                extras,
                timeout_seconds=timeout_seconds,
            )
        self.audit_log.append({
            "method": "gui_input_set_text",
            "request": _redacted_audit_request(extras),
            "response": dict(result),
        })
        return result

    def notify_user(
        self,
        *,
        operation_id: str,
        text: str,
        title: str = "OSNative Agent",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        extras = {
            "operation_key": operation_id,
            "text_b64": _utf8_b64(text),
            "title_b64": _utf8_b64(title),
        }
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/system", "user_notify",
            extras, timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": "user_notify",
            "request": _redacted_audit_request(extras),
            "response": dict(result),
        })
        return result

    def ask_user(
        self,
        *,
        operation_id: str,
        question_id: str,
        intent_id: str,
        text: str,
        title: str = "OSNative Agent",
        reply_label: str = "Reply",
        allow_approval: bool = False,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Post a durable user-visible question.

        Android may render an optional notification RemoteInput/action surface,
        but benchmark user replies enter through the common user-message
        channel. ``allow_approval`` adds explicit Approve/Deny actions. No
        scope is sent to Android; a host reducer must apply its already-
        persisted Question scope after receiving an ``approve`` decision.
        """
        extras = {
            "operation_key": operation_id,
            "question_id": question_id,
            "intent_id": intent_id,
            # Android's `content call --extra key:s:value` grammar cannot
            # represent colons reliably. Core-rendered approval summaries are
            # JSON and necessarily contain them, so all free-form UTF-8 fields
            # use an explicit, unambiguous base64 transport contract.
            "text_b64": _utf8_b64(text),
            "title_b64": _utf8_b64(title),
            "reply_label_b64": _utf8_b64(reply_label),
            "allow_approval": allow_approval,
        }
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/system", "user_ask",
            extras, timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": "user_ask",
            "request": _redacted_audit_request(extras),
            "response": dict(result),
        })
        return result

    def question_status(
        self,
        *,
        question_id: str | None = None,
        operation_id: str | None = None,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        if not question_id and not operation_id:
            raise ValueError("question_id or operation_id is required")
        extras: dict[str, Any] = {}
        if question_id:
            extras["question_id"] = question_id
        if operation_id:
            extras["operation_key"] = operation_id
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/system", "user_question_status",
            extras, timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": "user_question_status", "request": extras, "response": dict(result),
        })
        return result

    def dismiss_question(
        self,
        *,
        question_id: str,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Idempotently remove one exact Core-owned Android question surface."""

        if not str(question_id).strip() or not str(operation_id).strip():
            raise ValueError("question_id and operation_id are required")
        extras = {
            "question_id": question_id,
            "operation_key": operation_id,
        }
        result = _adb_content_call(
            self.adb,
            self.serial,
            f"{self.authority}/system",
            "user_question_dismiss",
            extras,
            timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": "user_question_dismiss",
            "request": extras,
            "response": dict(result),
        })
        return result

    def effect_status(
        self, operation_id: str, *, timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        extras = {"operation_key": operation_id}
        result = _adb_content_call(
            self.adb, self.serial, f"{self.authority}/system", "effect_status",
            extras, timeout_seconds=timeout_seconds,
        )
        self.audit_log.append({
            "method": "effect_status", "request": extras, "response": dict(result),
        })
        return result


def parse_bundle_output(raw: str) -> dict[str, Any]:
    """Parse the stable subset of ``content call``'s Bundle printer."""
    marker = raw.find("Bundle[")
    body = raw[marker + len("Bundle["):] if marker >= 0 else raw
    if body.endswith("]"):
        body = body[:-1]
    if body.startswith("{"):
        body = body[1:]
    if body.endswith("}"):
        body = body[:-1]
    result: dict[str, Any] = {}
    for part in _split_bundle_pairs(body):
        if "=" not in part:
            continue
        key, value = part.split("=", 1)
        value = value.strip()
        if value.lower() in {"true", "false"}:
            result[key] = value.lower() == "true"
        else:
            try:
                result[key] = int(value)
            except ValueError:
                result[key] = value
    envelope = result.get("result_json")
    if envelope is not None:
        try:
            decoded = json.loads(str(envelope))
        except (TypeError, ValueError) as exc:
            raise ValueError("invalid_result_json") from exc
        if not isinstance(decoded, dict):
            raise ValueError("invalid_result_json")
        return decoded
    return result


def _split_bundle_pairs(body: str) -> list[str]:
    """Split top-level Bundle fields without splitting nested JSON values."""
    parts: list[str] = []
    start = 0
    depth = 0
    quote: str | None = None
    escaped = False
    for index, char in enumerate(body):
        if quote is not None:
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char == quote:
                quote = None
            continue
        if depth > 0 and char in {'"', "'"}:
            quote = char
        elif char in "[{(":
            depth += 1
        elif char in "]})" and depth:
            depth -= 1
        elif char == "," and depth == 0:
            remainder = body[index + 1:].lstrip()
            if re.match(r"[A-Za-z0-9_.-]+=", remainder):
                parts.append(body[start:index].strip())
                start = index + 1
    parts.append(body[start:].strip())
    return parts
