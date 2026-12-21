from __future__ import annotations

import json
import math
import re
from decimal import Decimal, InvalidOperation
from typing import Any, Mapping

from .android_bridge import AndroidHotelBridge
from .core.tool_gateway import ResourceRefresh, ToolGateway, ToolSpec
from .core.types import OperationReceipt, Resource, ToolCall, ToolResult, ToolStatus


_BOOKING_STATE_FIELDS = (
    "booking_id",
    "hotel_id",
    "hotel_name",
    "check_in_date",
    "check_out_date",
    "num_guests",
    "num_rooms",
    "total_price",
    "status",
    "updated_at",
)
_QUOTE_ID = re.compile(r"[0-9a-f]{64}")
_OFFER_ID = re.compile(r"[0-9a-f]{64}")
_HOTEL_HANDLE = re.compile(r"hotel_inventory_[1-9][0-9]{0,18}")
_MAX_HOTEL_RESULTS = 50


def _hotel_handle(call: ToolCall, *, require_resource: bool = False) -> str:
    """Resolve an opaque booking handle without bypassing Core resource guards."""

    explicit = str(call.arguments.get("handle", "")).strip()
    if call.resource_ref:
        prefix, separator, handle = call.resource_ref.partition(":")
        if separator != ":" or prefix != "hotel" or not handle:
            raise ValueError("invalid_hotel_resource_ref")
        if explicit and explicit != handle:
            raise ValueError("handle_resource_mismatch")
        return handle
    if require_resource:
        raise ValueError("hotel_capability_requires_resource_ref")
    if not explicit:
        raise ValueError("missing_handle")
    return explicit


def _integer(data: Mapping[str, Any], name: str, *, minimum: int = 0) -> int:
    value = data.get(name)
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise ValueError(f"invalid_hotel_{name}")
    return value


def _number(data: Mapping[str, Any], name: str, *, minimum: float = 0.0) -> float:
    value = data.get(name)
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"invalid_hotel_{name}")
    normalized = float(value)
    if not math.isfinite(normalized) or normalized < minimum:
        raise ValueError(f"invalid_hotel_{name}")
    return normalized


def _text(
    data: Mapping[str, Any],
    name: str,
    *,
    allow_empty: bool = False,
) -> str:
    value = data.get(name)
    if not isinstance(value, str) or (not allow_empty and not value.strip()):
        raise ValueError(f"invalid_hotel_{name}")
    return value


def _money_matches_minor(display_value: float, minor_value: int) -> bool:
    """Require the displayed decimal amount to encode the exact signed minor units."""

    try:
        return Decimal(str(display_value)) == Decimal(minor_value) / Decimal(100)
    except (InvalidOperation, ValueError):
        return False


def _public_booking(data: Mapping[str, Any], *, expected_handle: str) -> dict[str, Any]:
    """Validate and whitelist the non-PII booking projection exposed to the model."""

    handle = _text(data, "handle")
    if handle != expected_handle:
        raise ValueError("hotel_booking_handle_mismatch")
    public = {
        "ok": True,
        "booking_id": _integer(data, "booking_id", minimum=1),
        "handle": handle,
        "hotel_id": _integer(data, "hotel_id", minimum=1),
        "hotel_name": _text(data, "hotel_name"),
        "check_in_date": _text(data, "check_in_date"),
        "check_out_date": _text(data, "check_out_date"),
        "num_guests": _integer(data, "num_guests", minimum=1),
        "num_rooms": _integer(data, "num_rooms", minimum=1),
        "total_price": _number(data, "total_price"),
        "status": _text(data, "status"),
        "resource_version": _integer(data, "resource_version"),
        "updated_at": _integer(data, "updated_at"),
    }
    # Intentionally do not forward any unrecognized Provider field. This keeps
    # guest phone/email/passport/DOB and future private columns out of model
    # context even if an Android implementation accidentally returns them.
    return public


def _booking_state(public: Mapping[str, Any]) -> dict[str, Any]:
    return {field: public[field] for field in _BOOKING_STATE_FIELDS}


def _hotel_inventory_handle(hotel_id: int) -> str:
    return f"hotel_inventory_{hotel_id}"


def register_hotel_tools(gateway: ToolGateway, bridge: AndroidHotelBridge) -> None:
    """Attach redacted HotelBooking read/quote/cancel capabilities.

    This is the second production App capability family after Calendar. Every
    operation is bound to a Core-owned ``hotel:<opaque-handle>`` resource;
    cancellation additionally uses provider CAS, a Core-owned operation ID,
    idempotent replay, and a post-commit booking readback.
    """

    def bridge_call(
        method_name: str,
        /,
        *args: Any,
        ctx: Mapping[str, Any],
        **kwargs: Any,
    ) -> dict[str, Any]:
        method = getattr(bridge, method_name)
        try:
            return method(
                *args,
                **kwargs,
                timeout_seconds=float(ctx["timeout_seconds"]),
            )
        except TypeError as exc:
            if "timeout_seconds" not in str(exc):
                raise
            return method(*args, **kwargs)

    def core_hotel_resource(
        call: ToolCall,
        ctx: Mapping[str, Any],
    ) -> tuple[str, Resource]:
        if call.resource_ref is None or call.intent_id is None:
            raise ValueError("hotel_capability_requires_owned_resource")
        activation = ctx.get("activation")
        if activation is None:
            raise ValueError("hotel_capability_requires_activation")
        snapshot = next(
            (
                resource
                for resource in activation.resources
                if resource.resource_ref == call.resource_ref
            ),
            None,
        )
        if snapshot is None:
            raise ValueError("hotel_resource_not_in_activation")
        if snapshot.owner_intent_id != call.intent_id:
            raise ValueError("hotel_resource_not_owned_by_intent")
        if not ctx["store"].resource_belongs_to_session(
            call.resource_ref,
            activation.session_id,
        ):
            raise ValueError("hotel_resource_out_of_session")

        handle = _hotel_handle(call, require_resource=True)
        resource = ctx["store"].get_resource(call.resource_ref)
        if (
            snapshot.resource_type != "hotel"
            or snapshot.handle != handle
            or resource.resource_type != "hotel"
            or resource.handle != handle
        ):
            raise ValueError("hotel_resource_identity_mismatch")
        if resource.owner_intent_id != call.intent_id:
            raise ValueError("hotel_resource_not_owned_by_intent")
        return handle, resource

    def search_hotels(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        location = call.arguments.get("location", "")
        if not isinstance(location, str) or len(location) > 512:
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_location")
        result = bridge_call("search_hotels", ctx=ctx, location=location)
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                error=str(result.get("error", "hotel_search_unavailable")),
            )
        raw = result.get("hotels_json", "[]")
        try:
            rows = json.loads(str(raw))
        except (TypeError, ValueError) as exc:
            raise RuntimeError("invalid_hotels_json") from exc
        if not isinstance(rows, list) or len(rows) > _MAX_HOTEL_RESULTS:
            raise RuntimeError("invalid_hotels_json")
        hotels: list[dict[str, Any]] = []
        seen: set[str] = set()
        for row in rows:
            if not isinstance(row, Mapping):
                raise RuntimeError("invalid_hotel_search_item")
            handle = _text(row, "hotel_handle")
            if _HOTEL_HANDLE.fullmatch(handle) is None or handle in seen:
                raise RuntimeError("invalid_hotel_handle")
            seen.add(handle)
            rating = _number(row, "rating")
            if rating > 5.0:
                raise RuntimeError("invalid_hotel_rating")
            currency = _text(row, "currency")
            if currency != "USD":
                raise RuntimeError("invalid_hotel_currency")
            hotels.append({
                "hotel_handle": handle,
                "name": _text(row, "name"),
                "location": _text(row, "location"),
                "rating": rating,
                "price_per_night": _number(row, "price_per_night"),
                "currency": currency,
                "available_rooms": _integer(row, "available_rooms"),
            })
        count = _integer(result, "count")
        if count != len(hotels):
            raise RuntimeError("hotel_search_count_mismatch")
        return ToolResult(ToolStatus.SUCCEEDED, data={
            "observed_at": _integer(result, "observed_at", minimum=1),
            "location_query": location,
            "count": count,
            "hotels": hotels,
        })

    def create_booking(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        if call.resource_ref:
            return ToolResult(
                ToolStatus.REJECTED,
                error="hotel_create_does_not_accept_resource_ref",
            )
        if call.expected_version is not None:
            return ToolResult(
                ToolStatus.REJECTED,
                error="hotel_create_does_not_accept_expected_version",
            )
        if "operation_id" in call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")
        hotel_handle = call.arguments.get("hotel_handle")
        num_guests = call.arguments.get("num_guests", 1)
        num_rooms = call.arguments.get("num_rooms", 1)
        if (
            not isinstance(hotel_handle, str)
            or _HOTEL_HANDLE.fullmatch(hotel_handle) is None
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_handle")
        if (
            isinstance(num_guests, bool)
            or not isinstance(num_guests, int)
            or not 1 <= num_guests <= 20
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_num_guests")
        if (
            isinstance(num_rooms, bool)
            or not isinstance(num_rooms, int)
            or not 1 <= num_rooms <= 10
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_num_rooms")
        for required in ("guest_name", "check_in_date", "check_out_date"):
            value = call.arguments.get(required)
            if not isinstance(value, str) or not value.strip():
                return ToolResult(ToolStatus.REJECTED, error=f"missing_{required}")
        for optional in ("guest_phone", "guest_email", "special_requests"):
            if not isinstance(call.arguments.get(optional, ""), str):
                return ToolResult(
                    ToolStatus.REJECTED,
                    error=f"invalid_{optional}",
                )
        offer_id = call.arguments.get("offer_id")
        expected_total_minor = call.arguments.get("expected_total_price_minor")
        currency = call.arguments.get("currency")
        offer_expires_at = call.arguments.get("offer_expires_at")
        if not isinstance(offer_id, str) or _OFFER_ID.fullmatch(offer_id) is None:
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_offer_id")
        if (
            isinstance(expected_total_minor, bool)
            or not isinstance(expected_total_minor, int)
            or expected_total_minor < 0
        ):
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_expected_total_price_minor",
            )
        if currency != "USD":
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_currency")
        if (
            isinstance(offer_expires_at, bool)
            or not isinstance(offer_expires_at, int)
            or offer_expires_at < 1
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_offer_expires_at")
        return create_with_operation(call, ctx, str(ctx["operation_id"]))

    def create_with_operation(
        call: ToolCall,
        ctx: Mapping[str, Any],
        operation_id: str,
    ) -> ToolResult:
        result = bridge_call(
            "create_booking",
            ctx=ctx,
            operation_id=operation_id,
            hotel_handle=str(call.arguments["hotel_handle"]),
            guest_name=str(call.arguments["guest_name"]),
            guest_phone=str(call.arguments.get("guest_phone", "")),
            guest_email=str(call.arguments.get("guest_email", "")),
            check_in_date=str(call.arguments["check_in_date"]),
            check_out_date=str(call.arguments["check_out_date"]),
            offer_id=str(call.arguments["offer_id"]),
            expected_total_price_minor=int(call.arguments["expected_total_price_minor"]),
            currency=str(call.arguments["currency"]),
            offer_expires_at=int(call.arguments["offer_expires_at"]),
            num_guests=int(call.arguments.get("num_guests", 1)),
            num_rooms=int(call.arguments.get("num_rooms", 1)),
            special_requests=str(call.arguments.get("special_requests", "")),
        )
        status = str(result.get("status", "rejected"))
        if status == "conflict":
            return ToolResult(ToolStatus.CONFLICT, error="hotel_create_conflict")
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                error=str(result.get("error", "rejected")),
            )
        if str(result.get("operation_id", "")) != operation_id:
            raise RuntimeError("hotel_create_operation_id_mismatch")
        handle = str(result.get("handle", "")).strip()
        booking_id = result.get("booking_id")
        before_version = result.get("before_version")
        after_version = result.get("after_version")
        duplicate = result.get("duplicate")
        changed = result.get("changed")
        if (
            not handle
            or isinstance(booking_id, bool)
            or not isinstance(booking_id, int)
            or booking_id < 1
            or before_version != 0
            or after_version != 1
            or status != "succeeded"
            or not isinstance(duplicate, bool)
            or changed is not True
        ):
            raise RuntimeError("invalid_hotel_create_receipt")
        readback = bridge_call("get_booking", handle, ctx=ctx)
        if not readback.get("ok"):
            raise RuntimeError("hotel_create_readback_failed")
        try:
            public = _public_booking(readback, expected_handle=handle)
        except ValueError as exc:
            raise RuntimeError(str(exc)) from exc
        if public["booking_id"] != booking_id:
            raise RuntimeError("hotel_create_readback_booking_id_mismatch")
        if public["resource_version"] != 1:
            raise RuntimeError("hotel_create_readback_version_mismatch")
        if _hotel_inventory_handle(int(public["hotel_id"])) != call.arguments["hotel_handle"]:
            raise RuntimeError("hotel_create_readback_hotel_handle_mismatch")
        expected_postconditions = {
            "check_in_date": str(call.arguments["check_in_date"]),
            "check_out_date": str(call.arguments["check_out_date"]),
            "num_guests": int(call.arguments.get("num_guests", 1)),
            "num_rooms": int(call.arguments.get("num_rooms", 1)),
            "status": "pending_payment",
        }
        for field, expected in expected_postconditions.items():
            if public[field] != expected:
                raise RuntimeError(f"hotel_create_readback_{field}_mismatch")
        if not _money_matches_minor(
            float(public["total_price"]),
            int(call.arguments["expected_total_price_minor"]),
        ):
            raise RuntimeError("hotel_create_readback_total_price_mismatch")

        resource_ref = f"hotel:{handle}"
        expected_resource = Resource(
            resource_ref,
            "hotel",
            handle,
            1,
            _booking_state(public),
            call.intent_id,
            "hotelbooking",
        )
        try:
            existing = ctx["store"].get_resource(resource_ref)
        except KeyError:
            ctx["store"].add_resource(
                expected_resource,
                session_id=ctx["activation"].session_id,
            )
        else:
            if (
                existing.resource_type != expected_resource.resource_type
                or existing.handle != expected_resource.handle
                or existing.version != expected_resource.version
                or existing.state != expected_resource.state
                or existing.owner_intent_id != expected_resource.owner_intent_id
                or existing.source_app != expected_resource.source_app
            ):
                raise RuntimeError("hotel_created_resource_identity_mismatch")
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data={
                "ok": True,
                "status": "succeeded",
                "operation_id": operation_id,
                "booking_id": booking_id,
                "handle": handle,
                "before_version": 0,
                "after_version": 1,
                "duplicate": duplicate,
                "changed": changed,
                "created_resource_ref": resource_ref,
                "resource_ref": resource_ref,
                "resource_version": 1,
                "state": _booking_state(public),
            },
        )

    def reconcile_create(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        return create_with_operation(call, ctx, receipt.operation_id)

    def validate_projection(
        call: ToolCall,
        data: Mapping[str, Any],
        ctx: Mapping[str, Any],
    ) -> tuple[Resource, dict[str, Any]]:
        handle, resource = core_hotel_resource(call, ctx)
        public = _public_booking(data, expected_handle=handle)
        if public["booking_id"] != resource.state.get("booking_id"):
            raise ValueError("hotel_booking_id_mismatch")
        version = int(public["resource_version"])
        if version < resource.version:
            raise ValueError("hotel_resource_version_regressed")
        state = _booking_state(public)
        if version == resource.version and state != resource.state:
            raise ValueError("hotel_state_changed_without_version")
        return resource, public

    def get_booking_quote(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        hotel_handle = call.arguments.get("hotel_handle")
        check_in_date = call.arguments.get("check_in_date")
        check_out_date = call.arguments.get("check_out_date")
        num_guests = call.arguments.get("num_guests", 1)
        num_rooms = call.arguments.get("num_rooms", 1)
        if not isinstance(hotel_handle, str) or _HOTEL_HANDLE.fullmatch(hotel_handle) is None:
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_handle")
        if not isinstance(check_in_date, str) or not check_in_date.strip():
            return ToolResult(ToolStatus.REJECTED, error="missing_check_in_date")
        if not isinstance(check_out_date, str) or not check_out_date.strip():
            return ToolResult(ToolStatus.REJECTED, error="missing_check_out_date")
        if (
            isinstance(num_guests, bool)
            or not isinstance(num_guests, int)
            or not 1 <= num_guests <= 20
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_num_guests")
        if (
            isinstance(num_rooms, bool)
            or not isinstance(num_rooms, int)
            or not 1 <= num_rooms <= 10
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_num_rooms")
        result = bridge_call(
            "get_booking_quote",
            ctx=ctx,
            hotel_handle=hotel_handle,
            check_in_date=check_in_date,
            check_out_date=check_out_date,
            num_guests=num_guests,
            num_rooms=num_rooms,
        )
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                error=str(result.get("error", "booking_offer_unavailable")),
            )
        try:
            public = {
                "ok": True,
                "hotel_handle": _text(result, "hotel_handle"),
                "hotel_name": _text(result, "hotel_name"),
                "check_in_date": _text(result, "check_in_date"),
                "check_out_date": _text(result, "check_out_date"),
                "num_guests": _integer(result, "num_guests", minimum=1),
                "num_rooms": _integer(result, "num_rooms", minimum=1),
                "nights": _integer(result, "nights", minimum=1),
                "total_price": _number(result, "total_price"),
                "total_price_minor": _integer(result, "total_price_minor"),
                "currency": _text(result, "currency"),
                "offer_expires_at": _integer(result, "offer_expires_at", minimum=1),
                "offer_id": _text(result, "offer_id"),
            }
            if public["hotel_handle"] != hotel_handle:
                raise ValueError("hotel_offer_handle_mismatch")
            if public["check_in_date"] != check_in_date:
                raise ValueError("hotel_offer_check_in_date_mismatch")
            if public["check_out_date"] != check_out_date:
                raise ValueError("hotel_offer_check_out_date_mismatch")
            if public["num_guests"] != num_guests or public["num_rooms"] != num_rooms:
                raise ValueError("hotel_offer_party_mismatch")
            if public["currency"] != "USD":
                raise ValueError("invalid_hotel_currency")
            if _OFFER_ID.fullmatch(public["offer_id"]) is None:
                raise ValueError("invalid_hotel_offer_id")
            if not _money_matches_minor(
                float(public["total_price"]),
                int(public["total_price_minor"]),
            ):
                raise ValueError("hotel_offer_money_mismatch")
        except ValueError as exc:
            return ToolResult(ToolStatus.CONFLICT, error=str(exc))
        return ToolResult(ToolStatus.SUCCEEDED, data=public)

    def project_booking(
        call: ToolCall,
        data: Mapping[str, Any],
        ctx: Mapping[str, Any],
    ) -> ResourceRefresh:
        resource, public = validate_projection(call, data, ctx)
        return ResourceRefresh(
            call.resource_ref or "",
            resource.version,
            int(public["resource_version"]),
            _booking_state(public),
        )

    def get_booking(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        try:
            handle, _resource = core_hotel_resource(call, ctx)
        except ValueError as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        result = bridge_call("get_booking", handle, ctx=ctx)
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                error=str(result.get("error", "not_found")),
            )
        try:
            _resource, public = validate_projection(call, result, ctx)
        except ValueError as exc:
            error = str(exc)
            status = (
                ToolStatus.TEMPORARY_ERROR
                if error.startswith("invalid_hotel_")
                else ToolStatus.CONFLICT
            )
            return ToolResult(status, error=error)
        return ToolResult(ToolStatus.SUCCEEDED, data=public)

    def get_cancellation_quote(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        try:
            handle, resource = core_hotel_resource(call, ctx)
        except ValueError as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        result = bridge_call("get_cancellation_quote", handle, ctx=ctx)
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                error=str(result.get("error", "quote_unavailable")),
            )
        try:
            returned_handle = _text(result, "handle")
            if returned_handle != handle:
                raise ValueError("hotel_quote_handle_mismatch")
            booking_id = _integer(result, "booking_id", minimum=1)
            if booking_id != resource.state.get("booking_id"):
                raise ValueError("hotel_booking_id_mismatch")
            version = _integer(result, "resource_version")
            if version != resource.version:
                raise ValueError("hotel_quote_resource_version_mismatch")
            status = _text(result, "status")
            if status != resource.state.get("status"):
                raise ValueError("hotel_quote_status_mismatch")
            public = {
                "ok": True,
                "booking_id": booking_id,
                "handle": returned_handle,
                "resource_version": version,
                "status": status,
                "refundable_amount": _number(result, "refundable_amount"),
                "refundable_amount_minor": _integer(
                    result,
                    "refundable_amount_minor",
                ),
                "cancellation_fee": _number(result, "cancellation_fee"),
                "cancellation_fee_minor": _integer(
                    result,
                    "cancellation_fee_minor",
                ),
                "currency": _text(result, "currency"),
                "quote_expires_at": _integer(result, "quote_expires_at"),
                "quote_id": _text(result, "quote_id"),
            }
            if _QUOTE_ID.fullmatch(public["quote_id"]) is None:
                raise ValueError("invalid_hotel_quote_id")
            if public["currency"] != "USD":
                raise ValueError("invalid_hotel_currency")
            if not _money_matches_minor(
                float(public["refundable_amount"]),
                int(public["refundable_amount_minor"]),
            ) or not _money_matches_minor(
                float(public["cancellation_fee"]),
                int(public["cancellation_fee_minor"]),
            ):
                raise ValueError("hotel_quote_money_mismatch")
        except ValueError as exc:
            return ToolResult(ToolStatus.CONFLICT, error=str(exc))
        return ToolResult(ToolStatus.SUCCEEDED, data=public)

    def cancel_booking(call: ToolCall, ctx: Mapping[str, Any]) -> ToolResult:
        return cancel_with_operation(call, ctx, str(ctx["operation_id"]))

    def cancel_with_operation(
        call: ToolCall,
        ctx: Mapping[str, Any],
        operation_id: str,
    ) -> ToolResult:
        try:
            handle, resource = core_hotel_resource(call, ctx)
        except ValueError as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        expected_version = call.expected_version
        if (
            isinstance(expected_version, bool)
            or not isinstance(expected_version, int)
            or expected_version < 0
        ):
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_hotel_cancel_expected_version",
            )
        if "operation_id" in call.arguments:
            return ToolResult(ToolStatus.REJECTED, error="core_owned_operation_id")
        quote_id = call.arguments.get("quote_id")
        expected_refundable_minor = call.arguments.get(
            "expected_refundable_amount_minor"
        )
        expected_fee_minor = call.arguments.get("expected_cancellation_fee_minor")
        currency = call.arguments.get("currency")
        quote_expires_at = call.arguments.get("quote_expires_at")
        if not isinstance(quote_id, str) or _QUOTE_ID.fullmatch(quote_id) is None:
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_quote_id")
        if (
            isinstance(expected_refundable_minor, bool)
            or not isinstance(expected_refundable_minor, int)
            or expected_refundable_minor < 0
        ):
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_expected_refundable_amount_minor",
            )
        if (
            isinstance(expected_fee_minor, bool)
            or not isinstance(expected_fee_minor, int)
            or expected_fee_minor < 0
        ):
            return ToolResult(
                ToolStatus.REJECTED,
                error="invalid_expected_cancellation_fee_minor",
            )
        if not isinstance(currency, str) or currency != "USD":
            return ToolResult(ToolStatus.REJECTED, error="invalid_hotel_currency")
        if (
            isinstance(quote_expires_at, bool)
            or not isinstance(quote_expires_at, int)
            or quote_expires_at < 1
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_quote_expires_at")

        result = bridge_call(
            "cancel_booking",
            ctx=ctx,
            operation_id=operation_id,
            handle=handle,
            expected_version=expected_version,
            quote_id=quote_id,
            expected_refundable_amount_minor=expected_refundable_minor,
            expected_cancellation_fee_minor=expected_fee_minor,
            currency=currency,
            quote_expires_at=quote_expires_at,
        )
        status = str(result.get("status", "rejected"))
        if status == "conflict":
            return ToolResult(
                ToolStatus.CONFLICT,
                error="resource_version_conflict",
            )
        if not result.get("ok"):
            return ToolResult(
                ToolStatus.REJECTED,
                error=str(result.get("error", "rejected")),
            )

        # A success may already have committed externally. Any malformed
        # identity/version field is therefore UNKNOWN_OUTCOME, represented by
        # raising so ToolGateway keeps the reserved operation reconcilable.
        if str(result.get("operation_id", "")) != operation_id:
            raise RuntimeError("hotel_cancel_operation_id_mismatch")
        if str(result.get("handle", "")).strip() != handle:
            raise RuntimeError("hotel_cancel_handle_mismatch")
        booking_id = result.get("booking_id")
        if (
            isinstance(booking_id, bool)
            or not isinstance(booking_id, int)
            or booking_id != resource.state.get("booking_id")
        ):
            raise RuntimeError("hotel_cancel_booking_id_mismatch")
        before_version = result.get("before_version")
        after_version = result.get("after_version")
        if (
            isinstance(before_version, bool)
            or not isinstance(before_version, int)
            or isinstance(after_version, bool)
            or not isinstance(after_version, int)
        ):
            raise RuntimeError("invalid_hotel_cancel_version")
        if before_version != expected_version:
            raise RuntimeError("hotel_cancel_before_version_mismatch")
        if after_version not in {before_version, before_version + 1}:
            raise RuntimeError("invalid_hotel_cancel_version_transition")
        if status != "succeeded":
            raise RuntimeError("invalid_hotel_cancel_receipt")
        duplicate = result.get("duplicate")
        changed = result.get("changed")
        if not isinstance(duplicate, bool) or not isinstance(changed, bool):
            raise RuntimeError("invalid_hotel_cancel_flags")
        if changed != (after_version == before_version + 1):
            raise RuntimeError("hotel_cancel_changed_flag_mismatch")

        readback = bridge_call("get_booking", handle, ctx=ctx)
        if not readback.get("ok"):
            raise RuntimeError("hotel_cancel_readback_failed")
        try:
            public = _public_booking(readback, expected_handle=handle)
        except ValueError as exc:
            raise RuntimeError(str(exc)) from exc
        if public["booking_id"] != booking_id:
            raise RuntimeError("hotel_cancel_readback_booking_id_mismatch")
        if int(public["resource_version"]) != after_version:
            raise RuntimeError("hotel_cancel_readback_version_mismatch")
        if public["status"] != "cancelled":
            raise RuntimeError("hotel_cancel_readback_status_mismatch")
        state = _booking_state(public)

        assert call.resource_ref is not None
        if after_version == resource.version + 1:
            resource = ctx["store"].update_resource(
                call.resource_ref,
                expected_version=resource.version,
                version=after_version,
                state=state,
            )
        elif after_version == resource.version and state != resource.state:
            raise RuntimeError("hotel_cancel_state_changed_without_version")
        elif after_version != resource.version:
            raise RuntimeError("hotel_cancel_core_version_mismatch")
        return ToolResult(
            ToolStatus.SUCCEEDED,
            data={
                "ok": True,
                "status": "succeeded",
                "operation_id": operation_id,
                "booking_id": booking_id,
                "handle": handle,
                "before_version": before_version,
                "after_version": after_version,
                "duplicate": duplicate,
                "changed": changed,
                "resource_ref": resource.resource_ref,
                "resource_version": resource.version,
                "state": dict(resource.state),
            },
        )

    def reconcile_cancel(
        call: ToolCall,
        receipt: OperationReceipt,
        ctx: Mapping[str, Any],
    ) -> ToolResult:
        return cancel_with_operation(call, ctx, receipt.operation_id)

    common_read_schema = {
        "type": "object",
        "properties": {
            "intent_id": {"type": "string"},
            "resource_ref": {
                "type": "string",
                "description": "Exact Core-owned hotel:<opaque-handle> resource_ref.",
            },
        },
        "required": ["intent_id", "resource_ref"],
    }
    gateway.register(ToolSpec(
        "hotel_search_hotels",
        search_hotels,
        read_only=True,
        requires_intent=True,
        risk="R0",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="redacted_inventory_readback",
        description=(
            "Search the current HotelBooking inventory and return bounded public "
            "hotel handles, prices, ratings, and availability."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "location": {"type": "string"},
            },
            "required": ["intent_id"],
        },
    ))
    gateway.register(ToolSpec(
        "hotel_create_booking",
        create_booking,
        read_only=False,
        side_effect=True,
        requires_authorization=True,
        reconciler=reconcile_create,
        risk="R2",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="versioned_domain_receipt_and_readback",
        description=(
            "Create one HotelBooking reservation pending payment under the active intent. "
            "The Core supplies operation identity and stores only a redacted booking projection."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "hotel_handle": {
                    "type": "string",
                    "pattern": "^hotel_inventory_[1-9][0-9]{0,18}$",
                },
                "guest_name": {"type": "string"},
                "guest_phone": {"type": "string"},
                "guest_email": {"type": "string"},
                "check_in_date": {"type": "string"},
                "check_out_date": {"type": "string"},
                "num_guests": {"type": "integer"},
                "num_rooms": {"type": "integer"},
                "special_requests": {"type": "string"},
                "offer_id": {
                    "type": "string",
                    "pattern": "^[0-9a-f]{64}$",
                },
                "expected_total_price_minor": {"type": "integer"},
                "currency": {"type": "string", "enum": ["USD"]},
                "offer_expires_at": {"type": "integer"},
            },
            "required": [
                "intent_id",
                "hotel_handle",
                "guest_name",
                "check_in_date",
                "check_out_date",
                "offer_id",
                "expected_total_price_minor",
                "currency",
                "offer_expires_at",
            ],
        },
    ))
    gateway.register(ToolSpec(
        "hotel_get_booking_quote",
        get_booking_quote,
        read_only=True,
        requires_intent=True,
        risk="R1",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="signed_time_bounded_inventory_offer",
        description=(
            "Quote an exact hotel/date/party request and return a short-lived "
            "signed offer that must be supplied unchanged to hotel_create_booking."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "hotel_handle": {
                    "type": "string",
                    "pattern": "^hotel_inventory_[1-9][0-9]{0,18}$",
                },
                "check_in_date": {"type": "string"},
                "check_out_date": {"type": "string"},
                "num_guests": {"type": "integer"},
                "num_rooms": {"type": "integer"},
            },
            "required": [
                "intent_id",
                "hotel_handle",
                "check_in_date",
                "check_out_date",
            ],
        },
    ))
    gateway.register(ToolSpec(
        "hotel_get_booking",
        get_booking,
        read_only=True,
        resource_projector=project_booking,
        risk="R1",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="versioned_redacted_domain_readback",
        description=(
            "Read the current non-PII projection and version of one owned hotel "
            "booking. Guest contact and identity-document fields are never returned."
        ),
        input_schema=common_read_schema,
    ))
    gateway.register(ToolSpec(
        "hotel_get_cancellation_quote",
        get_cancellation_quote,
        read_only=True,
        risk="R1",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="version_bound_domain_quote",
        description=(
            "Read a time-bounded cancellation quote for one exact owned hotel booking."
        ),
        input_schema=common_read_schema,
    ))
    gateway.register(ToolSpec(
        "hotel_cancel_booking",
        cancel_booking,
        read_only=False,
        side_effect=True,
        requires_authorization=True,
        reconciler=reconcile_cancel,
        risk="R2",
        execution_mode="typed_direct",
        execution_identity="trusted_research_instrumentation",
        fallback_policy="never",
        verification="versioned_domain_receipt_and_readback",
        description=(
            "Cancel one exact owned hotel booking using current resource_version, "
            "scoped authority, idempotent operation identity, and Android readback."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "intent_id": {"type": "string"},
                "resource_ref": {
                    "type": "string",
                    "description": "Exact authorized hotel:<opaque-handle> resource_ref.",
                },
                "expected_version": {
                    "type": "integer",
                    "description": "resource_version returned by hotel_get_booking.",
                },
                "quote_id": {
                    "type": "string",
                    "pattern": "^[0-9a-f]{64}$",
                    "description": "Opaque short-lived quote identity returned by hotel_get_cancellation_quote.",
                },
                "expected_cancellation_fee_minor": {
                    "type": "integer",
                    "description": "Quoted cancellation fee in currency minor units.",
                },
                "expected_refundable_amount_minor": {
                    "type": "integer",
                    "description": "Quoted refundable amount in currency minor units.",
                },
                "currency": {"type": "string", "enum": ["USD"]},
                "quote_expires_at": {
                    "type": "integer",
                    "description": "Exact expiry returned by hotel_get_cancellation_quote.",
                },
            },
            "required": [
                "intent_id",
                "resource_ref",
                "expected_version",
                "quote_id",
                "expected_refundable_amount_minor",
                "expected_cancellation_fee_minor",
                "currency",
                "quote_expires_at",
            ],
        },
    ))
