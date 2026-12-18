"""Durable Android-device event ingress for a production host loop.

The Android provider owns one device-global at-least-once cursor.  This module
copies a drained event into every configured logical Core session first, then
acknowledges the Android sequence.  Model execution is intentionally outside
this boundary and consumes only the resulting SQLite-backed Core streams.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Callable, Mapping, Protocol, Sequence

from .android_app_registry import AndroidAppIdentity, AndroidAppRegistry
from .android_transport import AndroidTransportEpochLost
from .core.intent_store import IntentStore
from .core.serde import canonical_json
from .core.types import ActivationEvent


class DeviceEventStream(Protocol):
    def drain(
        self,
        *,
        after_sequence: int | None = None,
        max_events: int | None = None,
    ) -> dict[str, Any]: ...

    def ack(self, through_sequence: int) -> dict[str, Any]: ...


@dataclass(frozen=True)
class AndroidDeviceIngressResult:
    sequence: int
    event_id: str
    event_type: str
    source: str
    session_ids: tuple[str, ...]


@dataclass(frozen=True)
class AndroidDeviceDeadLetterResult:
    """One permanent Android world row quarantined before exact ACK."""

    sequence: int
    event_id: str | None
    reason: str
    created: bool


@dataclass
class AndroidDeviceEventIngress:
    """Settle at most one real Android event across the Core ACK barrier."""

    store: IntentStore
    session_ids: Sequence[str] | Callable[[int], Sequence[str]]
    stream: DeviceEventStream
    max_payload_bytes: int = 128 * 1024
    app_registry: AndroidAppRegistry | None = None

    def __post_init__(self) -> None:
        if not callable(self.session_ids):
            self.session_ids = self._normalize_session_ids(self.session_ids)
        if self.max_payload_bytes < 1:
            raise ValueError("max_payload_bytes_must_be_positive")
        if self.app_registry is None:
            self.app_registry = AndroidAppRegistry.from_catalog()

    _PERMANENT_FANOUT_IDENTITY_ERRORS = frozenset({
        "event_id_reused_with_different_payload",
        "event_id_reused_with_different_occurred_at",
    })
    _PRIVATE_ANDROID_IDENTITY_KEYS = frozenset({
        "activity",
        "channel_id",
        "component",
        "package_name",
        "posting_package",
        "source_app",
    })
    _TOP_LEVEL_SOURCE_KEYS = frozenset({"source"})
    _NOTIFICATION_EVENT_TYPES = frozenset({
        "notification",
        "notification_posted",
        "notification_removed",
    })
    _ANDROID_FRAMEWORK_SOURCE_PREFIX = "android.framework."
    _ANDROID_FRAMEWORK_POSTING_PACKAGE = "android"
    _ANDROID_FRAMEWORK_SOURCE_CONTRACTS = {
        ("system_state_changed", "android.framework.battery"): "battery",
        ("system_state_changed", "android.framework.connectivity"): "connectivity",
    }

    def process_once(
        self,
        *,
        before_ack: Callable[[int, Mapping[str, Any]], None] | None = None,
    ) -> AndroidDeviceIngressResult | AndroidDeviceDeadLetterResult | None:
        """Persist one event for all sessions and ACK its exact device row."""

        renew = getattr(self.stream, "renew", None)
        if callable(renew):
            try:
                renewed = renew()
            except AndroidTransportEpochLost:
                raise
            except RuntimeError as exc:
                if str(exc) == "event_stream_session_changed_during_renewal":
                    raise AndroidTransportEpochLost(str(exc)) from exc
                raise
            if not isinstance(renewed, Mapping) or renewed.get("ok") is not True:
                detail = (
                    renewed.get("error", "unknown")
                    if isinstance(renewed, Mapping)
                    else "invalid_response"
                )
                if detail == "unknown_session":
                    raise AndroidTransportEpochLost(
                        "device_event_lease_renewal_failed:unknown_session"
                    )
                raise RuntimeError(f"device_event_lease_renewal_failed:{detail}")

        drained = self.stream.drain(max_events=1)
        if not isinstance(drained, Mapping) or drained.get("ok") is not True:
            detail = (
                drained.get("error", "unknown")
                if isinstance(drained, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "device_event_drain_failed:unknown_session"
                )
            raise RuntimeError(f"device_event_drain_failed:{detail}")
        raw_events = drained.get("events", [])
        if not isinstance(raw_events, list):
            raise RuntimeError("device_event_stream_returned_invalid_events")
        if not raw_events:
            return None
        if len(raw_events) != 1:
            raise RuntimeError("device_event_stream_violated_single_event_contract")

        raw_event = raw_events[0]
        try:
            parsed = self._parse_event(raw_event)
        except ValueError as exc:
            quarantined = self._dead_letter_poison(
                raw_event,
                reason=str(exc),
                before_ack=before_ack,
            )
            if quarantined is not None:
                return quarantined
            raise
        # Android may deliver a notification update callback before the
        # visible title/body has been populated.  It is not an agent-visible
        # observation and must not wake a new activation or keep the episode
        # drain barrier open.  ACK the provider row exactly like any other
        # successfully handled transport item, but do not fan it out into
        # Core.  Notifications with a public title/body/subtext remain
        # ordinary durable observations.
        if (
            parsed["event_type"] == "notification"
            and not any(
                str(parsed["fields"].get(field, "")).strip()
                for field in ("title", "text", "subtext")
            )
        ):
            if before_ack is not None:
                before_ack(parsed["sequence"], raw_event)
            self._ack_exact(parsed["sequence"])
            return AndroidDeviceIngressResult(
                parsed["sequence"],
                parsed["event_id"],
                parsed["event_type"],
                parsed["source"],
                (),
            )
        event = ActivationEvent(
            parsed["event_id"],
            parsed["event_type"],
            parsed["source"],
            parsed["observed_at"],
            parsed["fields"],
            True,
        )
        # One SQLite transaction covers all newly inserted copies.  Existing
        # matching copies make a lost Android ACK replay idempotent.
        target_session_ids = self._target_session_ids(parsed["observed_at"])
        if target_session_ids:
            try:
                self.store.fanout_event_if_absent(event, session_ids=target_session_ids)
            except ValueError as exc:
                if str(exc) not in self._PERMANENT_FANOUT_IDENTITY_ERRORS:
                    raise
                quarantined = self._dead_letter_poison(
                    raw_event,
                    reason=str(exc),
                    before_ack=before_ack,
                )
                if quarantined is not None:
                    return quarantined
                raise

        if before_ack is not None:
            before_ack(parsed["sequence"], raw_event)
        self._ack_exact(parsed["sequence"])
        return AndroidDeviceIngressResult(
            parsed["sequence"],
            parsed["event_id"],
            parsed["event_type"],
            parsed["source"],
            target_session_ids,
        )

    def _dead_letter_poison(
        self,
        raw: Any,
        *,
        reason: str,
        before_ack: Callable[[int, Mapping[str, Any]], None] | None = None,
    ) -> AndroidDeviceDeadLetterResult | None:
        """Quarantine only an exact row from the bound world transport epoch."""

        if not isinstance(raw, Mapping):
            return None
        sequence = raw.get("sequence")
        if isinstance(sequence, bool) or not isinstance(sequence, int) or sequence < 1:
            return None
        provider_session_id = getattr(self.stream, "session_id", None)
        if not isinstance(provider_session_id, str) or not provider_session_id.strip():
            return None
        try:
            binding = self.store.get_android_transport_binding("android_world_events")
        except (KeyError, ValueError):
            return None
        if binding["provider_session_id"] != provider_session_id.strip():
            return None
        raw_event_id = raw.get("event_id")
        event_id = (
            raw_event_id.strip()
            if isinstance(raw_event_id, str)
            and raw_event_id.strip()
            and len(raw_event_id.strip()) <= 512
            else None
        )
        persisted, created = self.store.quarantine_android_world_event(
            provider_session_id=provider_session_id,
            sequence=sequence,
            event_id=event_id,
            reason=reason,
            payload=dict(raw),
        )
        if before_ack is not None:
            before_ack(sequence, raw)
        self._ack_exact(sequence)
        return AndroidDeviceDeadLetterResult(
            sequence=sequence,
            event_id=persisted["event_id"],
            reason=str(persisted["reason"]),
            created=created,
        )

    def _ack_exact(self, sequence: int) -> None:
        ack = self.stream.ack(sequence)
        if not isinstance(ack, Mapping) or ack.get("ok") is not True:
            detail = (
                ack.get("error", "unknown")
                if isinstance(ack, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "device_event_ack_failed:unknown_session"
                )
            raise RuntimeError(f"device_event_ack_failed:{detail}")
        acknowledged = self._integer(
            "ack_through",
            ack.get("ack_through"),
            minimum=0,
        )
        if acknowledged != sequence:
            raise RuntimeError("device_event_ack_did_not_match_processed_sequence")

    def _target_session_ids(self, occurred_at: int) -> tuple[str, ...]:
        supplied = (
            self.session_ids(occurred_at)
            if callable(self.session_ids)
            else self.session_ids
        )
        return self._normalize_session_ids(supplied)

    @staticmethod
    def _normalize_session_ids(session_ids: Sequence[str]) -> tuple[str, ...]:
        if isinstance(session_ids, (str, bytes)):
            raise ValueError("device_event_session_ids_must_be_a_sequence")
        normalized = tuple(dict.fromkeys(str(item).strip() for item in session_ids))
        if any(not item for item in normalized):
            raise ValueError("device_event_session_id_must_not_be_empty")
        return normalized

    def _parse_event(self, raw: Any) -> dict[str, Any]:
        if not isinstance(raw, Mapping):
            raise ValueError("android_device_event_must_be_an_object")
        if not all(isinstance(key, str) for key in raw):
            raise ValueError("android_device_event_fields_must_be_strings")
        if any(key.startswith("_core_") for key in raw):
            raise ValueError("android_device_event_uses_reserved_field")

        sequence = self._integer("sequence", raw.get("sequence"), minimum=1)
        event_id = self._required_text("event_id", raw.get("event_id"), maximum=512)
        event_type = self._required_text(
            "event_type",
            raw.get("event_type", "notification"),
            maximum=200,
        )
        raw_source = (
            raw.get("source")
            or raw.get("source_app")
            or raw.get("posting_package")
            or "android"
        )
        source = self._required_text("source", raw_source, maximum=512)
        observed_at = self._integer(
            "observed_at",
            raw.get("observed_at"),
            minimum=1,
        )
        posting_package = self._posting_package(raw)
        framework_source = self._is_android_framework_source(
            source=source,
            event_type=event_type,
            posting_package=posting_package,
            payload=raw.get("payload"),
        )
        identity = self._event_app_identity(
            source=source,
            event_type=event_type,
            posting_package=posting_package,
            framework_source=framework_source,
        )
        if identity is not None:
            source = identity.app_id
        fields = self._sanitize_public_value(dict(raw), top_level=True)
        if not isinstance(fields, dict):
            raise ValueError("android_device_event_payload_not_json")
        fields.pop("sequence", None)
        if identity is not None:
            fields["source_app"] = identity.model_dict()
        notification_event = event_type in self._NOTIFICATION_EVENT_TYPES
        if notification_event:
            origin = "android_notification_listener"
        elif framework_source:
            origin = "android_framework_callback"
        else:
            origin = "android_app_event"
        if identity is None:
            source_class = "system" if framework_source else "unknown_external"
            technical_source_verified = framework_source
        elif identity.kind.startswith("android_system"):
            source_class = "system"
            technical_source_verified = True
        elif identity.kind == "unregistered_android_app":
            source_class = "unknown_external"
            technical_source_verified = False
        else:
            source_class = "application"
            technical_source_verified = True
        # Android can authenticate the callback route and often the posting
        # package. It cannot turn notification/App text into a user directive.
        fields["authority_class"] = "external_world_data"
        fields["can_grant_authority"] = False
        fields["provenance"] = {
            "origin": origin,
            "source_class": source_class,
            "technical_source_verified": technical_source_verified,
            "content_is_authority": False,
        }
        try:
            encoded = canonical_json(fields).encode("utf-8")
        except (TypeError, ValueError) as exc:
            raise ValueError("android_device_event_payload_not_json") from exc
        if len(encoded) > self.max_payload_bytes:
            raise ValueError("android_device_event_payload_too_large")
        return {
            "sequence": sequence,
            "event_id": event_id,
            "event_type": event_type,
            "source": source,
            "observed_at": observed_at,
            "fields": fields,
        }

    def _event_app_identity(
        self,
        *,
        source: str,
        event_type: str,
        posting_package: str | None,
        framework_source: bool,
    ) -> AndroidAppIdentity | None:
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        if framework_source:
            # Typed framework observers use an android.framework.* channel as
            # the durable event source. Their Android-owned posting package is
            # transport provenance, not an App identity, so it must not replace
            # the channel used by activation and evaluator barriers.
            return None
        if posting_package is not None:
            return registry.identity_for_package(posting_package)
        known = registry.known_identity_for_package(source)
        if known is not None:
            return known
        if source.startswith(self._ANDROID_FRAMEWORK_SOURCE_PREFIX):
            # A framework-looking channel without an authenticated platform
            # owner is still an external claim.  Keep it opaque instead of
            # allowing the source string alone to cross the trust boundary.
            return registry.identity_for_package(source)
        if event_type in self._NOTIFICATION_EVENT_TYPES:
            # Notification callbacks define source_app as the Android posting
            # package. Unknown packages receive a stable opaque external App id;
            # the raw package remains in the Android provider/audit plane.
            return registry.identity_for_package(source)
        return None

    @classmethod
    def _is_android_framework_source(
        cls,
        *,
        source: str,
        event_type: str,
        posting_package: str | None,
        payload: Any,
    ) -> bool:
        if event_type in cls._NOTIFICATION_EVENT_TYPES:
            return False
        if not source.startswith(cls._ANDROID_FRAMEWORK_SOURCE_PREFIX):
            return False
        expected_state_kind = cls._ANDROID_FRAMEWORK_SOURCE_CONTRACTS.get(
            (event_type, source)
        )
        if expected_state_kind is None:
            return False
        return (
            posting_package == cls._ANDROID_FRAMEWORK_POSTING_PACKAGE
            and isinstance(payload, Mapping)
            and payload.get("state_kind") == expected_state_kind
        )

    @staticmethod
    def _posting_package(raw: Mapping[str, Any]) -> str | None:
        for key in ("posting_package", "package_name"):
            value = raw.get(key)
            if value is None:
                continue
            if not isinstance(value, str):
                raise ValueError(f"android_device_event_{key}_must_be_a_string")
            package = value.strip()
            if package:
                return package
        return None

    def _sanitize_public_value(self, value: Any, *, top_level: bool = False) -> Any:
        if isinstance(value, Mapping):
            return {
                str(key): self._sanitize_public_value(item)
                for key, item in value.items()
                if str(key) not in self._PRIVATE_ANDROID_IDENTITY_KEYS
                and not (top_level and str(key) in self._TOP_LEVEL_SOURCE_KEYS)
                and not str(key).startswith("_core_")
            }
        if isinstance(value, (list, tuple)):
            return [self._sanitize_public_value(item) for item in value]
        return value

    @staticmethod
    def _required_text(name: str, value: Any, *, maximum: int) -> str:
        if not isinstance(value, str):
            raise ValueError(f"{name}_must_be_a_string")
        rendered = value.strip()
        if not rendered:
            raise ValueError(f"{name}_must_not_be_empty")
        if len(rendered) > maximum:
            raise ValueError(f"{name}_is_too_long")
        return rendered

    @staticmethod
    def _integer(name: str, value: Any, *, minimum: int) -> int:
        if isinstance(value, bool) or not isinstance(value, int):
            raise ValueError(f"{name}_must_be_an_integer")
        if value < minimum:
            raise ValueError(f"{name}_is_out_of_range")
        return value
