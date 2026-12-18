#!/usr/bin/env bash
# Verify the least-privilege Hotel Provider contract on a real Android device.
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$APP_DIR/../.." && pwd)"
source "$ROOT_DIR/scripts/android_env.sh"
osnativeworld_require_android_env

SERIAL="${ADB_SERIAL:-emulator-5554}"
if [[ "$("$OSNATIVEWORLD_ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != "1" ]]; then
    echo "FAIL: Android device $SERIAL is not booted" >&2
    exit 1
fi

(cd "$APP_DIR" && ./gradlew :app:assembleDebug >/dev/null)
"$OSNATIVEWORLD_ADB" -s "$SERIAL" install -r \
    "$APP_DIR/app/build/outputs/apk/debug/app-debug.apk" >/dev/null

exec env \
    PYTHONPATH="$ROOT_DIR/src" \
    OSNATIVEWORLD_ADB="$OSNATIVEWORLD_ADB" \
    ADB_SERIAL="$SERIAL" \
    python - <<'PY'
import base64
import json
import os
import subprocess
import time
import uuid

from osnativeworld.android_bridge import AndroidHotelBridge


adb = os.environ["OSNATIVEWORLD_ADB"]
serial = os.environ["ADB_SERIAL"]
bridge = AndroidHotelBridge(adb=adb, serial=serial)


def wait_for(check, label, timeout=20.0):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = check()
        if last:
            return last
        time.sleep(0.1)
    raise AssertionError(f"timeout waiting for {label}: {last}")


def broadcast(component, action, *extras):
    subprocess.run(
        [adb, "-s", serial, "shell", "am", "broadcast", "-n", component,
         "-a", action, *extras],
        check=True,
        capture_output=True,
        text=True,
    )


def hotel_rows(location="San Francisco"):
    result = bridge.search_hotels(location=location)
    assert result.get("ok"), result
    rows = json.loads(result.get("hotels_json", "[]"))
    assert result.get("count") == len(rows), result
    return rows


def hotel_row(handle):
    return next(row for row in hotel_rows() if row["hotel_handle"] == handle)


def assert_redacted(payload):
    forbidden_keys = {
        "guest_name", "guest_phone", "guest_email", "passport_number",
        "customer_dob", "occupation", "loyalty_id", "special_requests",
    }
    assert forbidden_keys.isdisjoint(payload), payload
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True)
    for secret in (
        "Provider Private Guest", "+1-555-provider-private",
        "provider-private@example.invalid", "PROVIDER-SECRET-PASSPORT",
    ):
        assert secret not in encoded, encoded


# Reset the App and wait for its own episode barrier before exercising the
# provider contract.
episode_id = f"hotel-provider-{uuid.uuid4()}"
seed = {
    "taskId": "hotel_provider_contract",
    "episodeId": episode_id,
    "initialState": {
        "hotels": [{
            "hotel_id": 1,
            "name": "Grand Hotel SF",
            "location": "San Francisco",
            "rating": 4.5,
            "price_per_night": 250.0,
            "amenities": ["WiFi", "Pool", "Gym"],
            "available_rooms": 4,
            "is_available": True,
        }],
        "bookings": [],
    },
}
encoded_seed = base64.b64encode(
    json.dumps(seed, separators=(",", ":")).encode("utf-8")
).decode("ascii")
broadcast(
    "com.dynamicworld.hotelbooking/.receiver.CommandReceiver",
    "com.dynamicworld.hotelbooking.RESET",
    "--es", "task_seed_b64", encoded_seed,
)
wait_for(
    lambda: (
        status if (status := bridge.reset_status()).get("episode_id") == episode_id
        else None
    ),
    "Hotel reset barrier",
)

hotel_handle = "hotel_inventory_1"
initial_inventory = hotel_row(hotel_handle)["available_rooms"]
assert initial_inventory == 4, initial_inventory

check_in = "2099-12-01"
check_out = "2099-12-03"
num_rooms = 2
offer = bridge.get_booking_quote(
    hotel_handle=hotel_handle,
    check_in_date=check_in,
    check_out_date=check_out,
    num_guests=2,
    num_rooms=num_rooms,
)
assert offer.get("ok"), offer
assert offer["hotel_handle"] == hotel_handle, offer
assert offer["total_price_minor"] == 100_000, offer
assert offer["currency"] == "USD" and len(offer["offer_id"]) == 64, offer

create_operation = f"hotel_create_{uuid.uuid4().hex}"
create_args = {
    "operation_id": create_operation,
    "hotel_handle": hotel_handle,
    "guest_name": "Provider Private Guest",
    "guest_phone": "+1-555-provider-private",
    "guest_email": "provider-private@example.invalid",
    "check_in_date": check_in,
    "check_out_date": check_out,
    "num_guests": 2,
    "num_rooms": num_rooms,
    "special_requests": "PROVIDER-SECRET-PASSPORT",
    "offer_id": offer["offer_id"],
    "expected_total_price_minor": offer["total_price_minor"],
    "currency": offer["currency"],
    "offer_expires_at": offer["offer_expires_at"],
}
created = bridge.create_booking(**create_args)
assert created.get("ok") and created.get("status") == "succeeded", created
assert created.get("changed") is True and created.get("duplicate") is False, created
assert created.get("before_version") == 0 and created.get("after_version") == 1, created
booking_handle = created["handle"]

created_booking = bridge.get_booking(booking_handle)
assert created_booking.get("ok"), created_booking
assert created_booking["status"] == "pending_payment", created_booking
assert created_booking["resource_version"] == 1, created_booking
assert created_booking["num_rooms"] == num_rooms, created_booking
assert_redacted(created_booking)
assert hotel_row(hotel_handle)["available_rooms"] == initial_inventory - num_rooms

create_outbox = wait_for(
    lambda: (
        status
        if (status := bridge.outbox_status(create_operation)).get("delivery_status")
        == "delivered"
        else None
    ),
    "Hotel create outbox dispatch",
)
assert create_outbox["attempts"] >= 1, create_outbox

# Exact operation replay must not create a second booking or consume inventory.
create_replay = bridge.create_booking(**create_args)
assert create_replay.get("ok") and create_replay.get("duplicate") is True, create_replay
assert create_replay["handle"] == booking_handle, create_replay
assert hotel_row(hotel_handle)["available_rooms"] == initial_inventory - num_rooms

# Reusing an operation identity with a different payload is rejected, and a
# signed offer cannot be altered without invalidating the guard.
create_mismatch = bridge.create_booking(**(create_args | {
    "guest_name": "Different Guest",
}))
assert create_mismatch.get("status") == "rejected", create_mismatch
assert create_mismatch.get("error") == "idempotency_key_mismatch", create_mismatch

offer_mismatch = bridge.create_booking(**(create_args | {
    "operation_id": f"hotel_offer_mismatch_{uuid.uuid4().hex}",
    "expected_total_price_minor": offer["total_price_minor"] + 1,
}))
assert offer_mismatch.get("status") == "rejected", offer_mismatch
assert offer_mismatch.get("error") == "booking_offer_mismatch", offer_mismatch
assert hotel_row(hotel_handle)["available_rooms"] == initial_inventory - num_rooms

quote = bridge.get_cancellation_quote(booking_handle)
assert quote.get("ok"), quote
assert quote["handle"] == booking_handle and quote["resource_version"] == 1, quote
assert quote["status"] == "pending_payment", quote
assert quote["refundable_amount_minor"] == offer["total_price_minor"], quote
assert quote["cancellation_fee_minor"] == 0, quote
assert quote["currency"] == "USD" and len(quote["quote_id"]) == 64, quote

cancel_operation = f"hotel_cancel_{uuid.uuid4().hex}"
cancel_args = {
    "operation_id": cancel_operation,
    "handle": booking_handle,
    "expected_version": 1,
    "quote_id": quote["quote_id"],
    "expected_refundable_amount_minor": quote["refundable_amount_minor"],
    "expected_cancellation_fee_minor": quote["cancellation_fee_minor"],
    "currency": quote["currency"],
    "quote_expires_at": quote["quote_expires_at"],
}
cancelled = bridge.cancel_booking(**cancel_args)
assert cancelled.get("ok") and cancelled.get("status") == "succeeded", cancelled
assert cancelled.get("changed") is True and cancelled.get("duplicate") is False, cancelled
assert cancelled.get("before_version") == 1 and cancelled.get("after_version") == 2, cancelled

final_booking = bridge.get_booking(booking_handle)
assert final_booking["status"] == "cancelled", final_booking
assert final_booking["resource_version"] == 2, final_booking
assert_redacted(final_booking)
assert hotel_row(hotel_handle)["available_rooms"] == initial_inventory

cancel_outbox = wait_for(
    lambda: (
        status
        if (status := bridge.outbox_status(cancel_operation)).get("delivery_status")
        == "delivered"
        else None
    ),
    "Hotel cancel outbox dispatch",
)
assert cancel_outbox["attempts"] >= 1, cancel_outbox

cancel_replay = bridge.cancel_booking(**cancel_args)
assert cancel_replay.get("ok") and cancel_replay.get("duplicate") is True, cancel_replay
assert hotel_row(hotel_handle)["available_rooms"] == initial_inventory

cancel_mismatch = bridge.cancel_booking(**(cancel_args | {
    "expected_version": 2,
}))
assert cancel_mismatch.get("status") == "rejected", cancel_mismatch
assert cancel_mismatch.get("error") == "idempotency_key_mismatch", cancel_mismatch

stale_cas = bridge.cancel_booking(**(cancel_args | {
    "operation_id": f"hotel_stale_cas_{uuid.uuid4().hex}",
}))
assert stale_cas.get("status") == "conflict", stale_cas
assert stale_cas.get("before_version") == 2, stale_cas

# Even if the caller updates expected_version, the old signed quote remains
# bound to the pre-cancel version/status and must fail closed.
stale_quote = bridge.cancel_booking(**(cancel_args | {
    "operation_id": f"hotel_stale_quote_{uuid.uuid4().hex}",
    "expected_version": 2,
}))
assert stale_quote.get("status") == "rejected", stale_quote
assert stale_quote.get("error") == "cancellation_quote_mismatch", stale_quote

print(json.dumps({
    "ok": True,
    "authority": bridge.authority,
    "booking_handle": booking_handle,
    "create_status": "pending_payment",
    "final_status": "cancelled",
    "final_version": 2,
    "booking_offer_signed": True,
    "cancellation_quote_signed": True,
    "inventory_decremented_and_restored": True,
    "idempotent_replay": True,
    "payload_mismatch_rejected": True,
    "stale_cas_rejected": True,
    "stale_quote_rejected": True,
    "outbox_dispatched": True,
    "pii_redacted": True,
}, ensure_ascii=False, sort_keys=True))
PY
