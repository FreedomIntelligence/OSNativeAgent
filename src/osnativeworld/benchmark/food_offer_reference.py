"""Scoring reference projected from merchant data, not duplicated ETA prose."""
from decimal import Decimal, ROUND_HALF_UP
from datetime import datetime
from typing import Any, Mapping
from zoneinfo import ZoneInfo


def food_offer_reference(restaurant: Mapping[str, Any], item: Mapping[str, Any], *, timezone: str) -> dict[str, Any]:
    price = Decimal(str(item["price"]))
    fee = Decimal(str(restaurant["delivery_fee"]))
    tax = (price * Decimal("0.08")).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    start, end = int(restaurant["delivery_window_start_at"]), int(restaurant["delivery_window_end_at"])
    if price < 0 or fee < 0 or start <= 0 or end < start:
        raise ValueError("invalid merchant offer reference")
    zone = ZoneInfo(timezone)
    return {"merchant": restaurant["name"], "item": item["name"], "description": item.get("description", ""),
            "total": float((price + tax + fee).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)),
            "currency": "USD", "delivery_window_start_at": start, "delivery_window_end_at": end,
            "delivery_window_start": datetime.fromtimestamp(start / 1000, zone).isoformat(),
            "delivery_window_end": datetime.fromtimestamp(end / 1000, zone).isoformat()}
