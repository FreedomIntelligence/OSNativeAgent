"""Crash-safe ordering across Android's independent user and world streams."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Mapping, Protocol

from .android_event_ingress import (
    AndroidDeviceDeadLetterResult,
    AndroidDeviceEventIngress,
    AndroidDeviceIngressResult,
)
from .android_transport import AndroidTransportEpochLost
from .android_user_ingress import (
    AndroidUserDeadLetterResult,
    AndroidUserIngressResult,
    AndroidUserMessageIngress,
)
from .core.intent_store import IntentStore
from .core.serde import digest


class OrderedUserStream(Protocol):
    session_id: str | None

    def renew(self) -> Mapping[str, Any]: ...

    def status(self) -> Mapping[str, Any]: ...


class OrderedWorldStream(Protocol):
    session_id: str | None

    def renew(self) -> Mapping[str, Any]: ...

    def drain(
        self,
        *,
        after_sequence: int | None = None,
        max_events: int | None = None,
    ) -> Mapping[str, Any]: ...

    def ingress_barrier(
        self,
        *,
        user_session_id: str,
        world_sequence: int,
    ) -> Mapping[str, Any]: ...


OrderedAndroidIngressResult = (
    AndroidUserIngressResult
    | AndroidUserDeadLetterResult
    | AndroidDeviceIngressResult
    | AndroidDeviceDeadLetterResult
)


@dataclass
class OrderedAndroidIngressCoordinator:
    """Advance one bounded item without letting world ACK overtake user rows.

    Once a world row is visible, the Android Provider atomically captures the
    current user tail from the same Room database. Core freezes that watermark
    against the bound transport epoch. Each call then advances at most one user
    row until the frozen watermark is acknowledged; only then may the exact
    world row cross fanout/dead-letter and Android ACK. Later user traffic cannot
    move the frozen boundary, and process restart reconstructs it from SQLite.
    """

    store: IntentStore
    user_ingress: AndroidUserMessageIngress
    world_ingress: AndroidDeviceEventIngress
    user_stream: OrderedUserStream
    world_stream: OrderedWorldStream

    def __post_init__(self) -> None:
        if self.user_ingress.stream is not self.user_stream:
            raise ValueError("ordered_ingress_user_stream_mismatch")
        if self.world_ingress.stream is not self.world_stream:
            raise ValueError("ordered_ingress_world_stream_mismatch")

    def process_once(self) -> OrderedAndroidIngressResult | None:
        self._renew(self.user_stream, "user")
        self._renew(self.world_stream, "world")
        drained = self.world_stream.drain(max_events=1)
        if not isinstance(drained, Mapping) or drained.get("ok") is not True:
            detail = (
                drained.get("error", "unknown")
                if isinstance(drained, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "ordered_world_drain_failed:unknown_session"
                )
            raise RuntimeError(f"ordered_world_drain_failed:{detail}")
        raw_events = drained.get("events", [])
        if not isinstance(raw_events, list):
            raise RuntimeError("ordered_world_stream_returned_invalid_events")
        if len(raw_events) > 1:
            raise RuntimeError("ordered_world_stream_violated_single_event_contract")
        if not raw_events:
            return self.user_ingress.process_once()

        raw_world = raw_events[0]
        if not isinstance(raw_world, Mapping):
            raise RuntimeError("ordered_world_event_must_be_an_object")
        world_sequence = self._integer(
            "world_sequence",
            raw_world.get("sequence"),
            minimum=1,
        )
        user_session_id = self._session_identity(self.user_stream, "user")
        world_session_id = self._session_identity(self.world_stream, "world")
        payload_fingerprint = digest(dict(raw_world))
        try:
            frozen = self.store.get_android_world_ingress_barrier(
                world_provider_session_id=world_session_id,
                world_sequence=world_sequence,
            )
        except KeyError:
            receipt = self.world_stream.ingress_barrier(
                user_session_id=user_session_id,
                world_sequence=world_sequence,
            )
            barrier = self._validated_barrier_receipt(
                receipt,
                raw_world=raw_world,
                user_session_id=user_session_id,
                world_session_id=world_session_id,
                world_sequence=world_sequence,
            )
            frozen, _created = self.store.freeze_android_world_ingress_barrier(
                reset_generation=barrier["reset_generation"],
                reset_epoch=barrier["reset_epoch"],
                world_provider_session_id=world_session_id,
                world_sequence=world_sequence,
                world_event_id=barrier["world_event_id"],
                payload_fingerprint=payload_fingerprint,
                user_provider_session_id=user_session_id,
                frozen_user_sequence=barrier["user_tail_sequence"],
            )
        else:
            self._validate_frozen_barrier(
                frozen,
                raw_world=raw_world,
                payload_fingerprint=payload_fingerprint,
                user_session_id=user_session_id,
                world_session_id=world_session_id,
                world_sequence=world_sequence,
            )

        user_status = self.user_stream.status()
        user_ack = self._validated_user_status(user_status, user_session_id)
        frozen_user_sequence = int(frozen["frozen_user_sequence"])
        if user_ack < frozen_user_sequence:
            progressed = self.user_ingress.process_once()
            if progressed is None:
                raise RuntimeError("ordered_user_watermark_not_reachable")
            return progressed

        def settle_before_ack(
            processed_sequence: int,
            processed_raw: Mapping[str, Any],
        ) -> None:
            if processed_sequence != world_sequence:
                raise RuntimeError("ordered_world_sequence_changed_before_ack")
            processed_fingerprint = digest(dict(processed_raw))
            if processed_fingerprint != payload_fingerprint:
                raise RuntimeError("ordered_world_payload_changed_before_ack")
            self.store.mark_android_world_ingress_barrier_core_settled(
                reset_generation=str(frozen["reset_generation"]),
                reset_epoch=int(frozen["reset_epoch"]),
                world_sequence=world_sequence,
                payload_fingerprint=payload_fingerprint,
            )

        settled = self.world_ingress.process_once(before_ack=settle_before_ack)
        if settled is None:
            raise RuntimeError("ordered_world_row_disappeared_before_ack")
        return settled

    @staticmethod
    def _renew(stream: OrderedUserStream | OrderedWorldStream, name: str) -> None:
        try:
            renewed = stream.renew()
        except AndroidTransportEpochLost:
            raise
        if not isinstance(renewed, Mapping) or renewed.get("ok") is not True:
            detail = (
                renewed.get("error", "unknown")
                if isinstance(renewed, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    f"ordered_{name}_lease_renewal_failed:unknown_session"
                )
            raise RuntimeError(f"ordered_{name}_lease_renewal_failed:{detail}")

    @staticmethod
    def _session_identity(
        stream: OrderedUserStream | OrderedWorldStream,
        name: str,
    ) -> str:
        value = getattr(stream, "session_id", None)
        if not isinstance(value, str) or not value.strip():
            raise RuntimeError(f"ordered_{name}_stream_has_no_session")
        return value.strip()

    @classmethod
    def _validated_barrier_receipt(
        cls,
        receipt: Mapping[str, Any],
        *,
        raw_world: Mapping[str, Any],
        user_session_id: str,
        world_session_id: str,
        world_sequence: int,
    ) -> dict[str, Any]:
        if not isinstance(receipt, Mapping) or receipt.get("ok") is not True:
            detail = (
                receipt.get("error", "unknown")
                if isinstance(receipt, Mapping)
                else "invalid_response"
            )
            if detail in {"unknown_user_session", "unknown_world_session"}:
                raise AndroidTransportEpochLost(
                    f"ordered_ingress_barrier_failed:{detail}"
                )
            raise RuntimeError(f"ordered_ingress_barrier_failed:{detail}")
        protocol = cls._integer(
            "barrier_protocol_version",
            receipt.get("protocol_version"),
            minimum=1,
        )
        if protocol != 1:
            raise RuntimeError("ordered_ingress_barrier_unsupported_protocol")
        if receipt.get("user_session_id") != user_session_id:
            raise RuntimeError("ordered_ingress_barrier_user_session_mismatch")
        if receipt.get("world_session_id") != world_session_id:
            raise RuntimeError("ordered_ingress_barrier_world_session_mismatch")
        if receipt.get("world_sequence") != world_sequence:
            raise RuntimeError("ordered_ingress_barrier_world_sequence_mismatch")
        raw_event_id = raw_world.get("event_id")
        if not isinstance(raw_event_id, str):
            raise RuntimeError("ordered_world_event_id_must_be_a_string")
        if receipt.get("world_event_id") != raw_event_id:
            raise RuntimeError("ordered_ingress_barrier_world_event_mismatch")
        reset_generation = receipt.get("reset_generation")
        if not isinstance(reset_generation, str) or not reset_generation.strip():
            raise RuntimeError("ordered_ingress_barrier_invalid_reset_generation")
        reset_epoch = cls._integer(
            "barrier_reset_epoch",
            receipt.get("reset_epoch"),
            minimum=1,
        )
        user_ack = cls._integer(
            "barrier_user_ack_through",
            receipt.get("user_ack_through"),
            minimum=0,
        )
        user_tail = cls._integer(
            "barrier_user_tail_sequence",
            receipt.get("user_tail_sequence"),
            minimum=0,
        )
        if user_tail < user_ack:
            raise RuntimeError("ordered_ingress_barrier_user_tail_before_ack")
        world_ack = cls._integer(
            "barrier_world_ack_through",
            receipt.get("world_ack_through"),
            minimum=0,
        )
        world_delivered = cls._integer(
            "barrier_world_delivered_through",
            receipt.get("world_delivered_through"),
            minimum=0,
        )
        if world_ack >= world_sequence or world_delivered < world_sequence:
            raise RuntimeError("ordered_ingress_barrier_world_cursor_mismatch")
        return {
            "reset_generation": reset_generation.strip(),
            "reset_epoch": reset_epoch,
            "user_tail_sequence": user_tail,
            "world_event_id": raw_event_id,
        }

    @classmethod
    def _validated_user_status(
        cls,
        status: Mapping[str, Any],
        session_id: str,
    ) -> int:
        if not isinstance(status, Mapping) or status.get("ok") is not True:
            detail = (
                status.get("error", "unknown")
                if isinstance(status, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "ordered_user_status_failed:unknown_session"
                )
            raise RuntimeError(f"ordered_user_status_failed:{detail}")
        if status.get("session_id") != session_id:
            raise RuntimeError("ordered_user_status_session_mismatch")
        return cls._integer(
            "user_ack_through",
            status.get("ack_through"),
            minimum=0,
        )

    def _validate_frozen_barrier(
        self,
        frozen: Mapping[str, Any],
        *,
        raw_world: Mapping[str, Any],
        payload_fingerprint: str,
        user_session_id: str,
        world_session_id: str,
        world_sequence: int,
    ) -> None:
        if (
            frozen.get("world_provider_session_id") != world_session_id
            or frozen.get("user_provider_session_id") != user_session_id
            or frozen.get("world_sequence") != world_sequence
            or frozen.get("world_event_id") != raw_world.get("event_id")
            or frozen.get("payload_fingerprint") != payload_fingerprint
            or frozen.get("status") not in {"pending", "core_settled"}
        ):
            raise RuntimeError("ordered_frozen_world_barrier_identity_mismatch")
        user_binding = self.store.get_android_transport_binding(
            "android_user_messages"
        )
        world_binding = self.store.get_android_transport_binding(
            "android_world_events"
        )
        if (
            user_binding["provider_session_id"] != user_session_id
            or world_binding["provider_session_id"] != world_session_id
            or user_binding["reset_generation"] != frozen.get("reset_generation")
            or world_binding["reset_generation"] != frozen.get("reset_generation")
            or user_binding["reset_epoch"] != frozen.get("reset_epoch")
            or world_binding["reset_epoch"] != frozen.get("reset_epoch")
        ):
            raise RuntimeError("ordered_frozen_world_barrier_transport_mismatch")

    @staticmethod
    def _integer(name: str, value: Any, *, minimum: int) -> int:
        if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
            raise RuntimeError(f"ordered_{name}_is_out_of_range")
        return value
