#!/usr/bin/env bash
# mdidi (PhoneWorld) deterministic readout for Dynamic Mobile World bench (C2).
#
# Pulls /data/data/com.phoneuse.mdidi/databases/didi.db plus active WAL sidecars
# via `adb exec-out run-as` (works for debuggable builds), then prints a JSON
# projection from sqlite.
#
# Usage:
#   mdidi_readout.sh orders              # seed + user orders (trip state machine)
#   mdidi_readout.sh order <order_id>    # one order (user_orders first, then seed_orders)
#   mdidi_readout.sh messages            # baseline notifications/messages
#   mdidi_readout.sh all                 # all of the above + locations
#
# Env: ADB_SERIAL (required; never selects a device implicitly)
set -euo pipefail

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to the intended device, e.g. emulator-5554}"
PKG="com.phoneuse.mdidi"
WHAT="${1:-all}"
ORDER_ID="${2:-}"

TMPDIR="$(mktemp -d /tmp/mdidi_readout_XXXXXX)"
TMPDB="$TMPDIR/didi.db"
trap 'rm -rf "$TMPDIR"' EXIT

adb -s "$SERIAL" exec-out run-as "$PKG" cat databases/didi.db > "$TMPDB"
for suffix in -wal -shm; do
  if adb -s "$SERIAL" shell run-as "$PKG" ls "databases/didi.db$suffix" >/dev/null 2>&1; then
    adb -s "$SERIAL" exec-out run-as "$PKG" cat "databases/didi.db$suffix" > "$TMPDIR/didi.db$suffix"
  fi
done

WHAT="$WHAT" ORDER_ID="$ORDER_ID" python3 - "$TMPDB" <<'PYEOF'
import json, os, sqlite3, sys

db_path = sys.argv[1]
what = os.environ["WHAT"]
order_id = os.environ.get("ORDER_ID", "")

con = sqlite3.connect(db_path)
con.row_factory = sqlite3.Row

ORDER_COLS = ("id, service_type, vehicle_type, from_name, from_address, to_name,"
              " to_address, price, driver_name, car_number, status, date, duration,"
              " distance, rating, driver_lat, driver_lng, route_progress, eta_minutes,"
              " resource_version, updated_at")

USER_ORDER_COLS = ("id, service_type, vehicle_type, from_name, from_address, to_name,"
                   " to_address, price, trace_id, distance_km, duration_minutes,"
                   " driver_name, car_number, status, driver_lat, driver_lng,"
                   " route_progress, eta_minutes, resource_version, created_at, updated_at")

def orders():
    seed = con.execute(
        f"SELECT {ORDER_COLS} FROM seed_orders ORDER BY id"
    ).fetchall()
    user = con.execute(
        f"SELECT {USER_ORDER_COLS} FROM user_orders ORDER BY id"
    ).fetchall()
    return {"seed_orders": [dict(r) for r in seed],
            "user_orders": [dict(r) for r in user]}

def order(oid):
    user = con.execute(
        f"SELECT {USER_ORDER_COLS} FROM user_orders WHERE id=?", (oid,)
    ).fetchall()
    seed = con.execute(
        f"SELECT {ORDER_COLS} FROM seed_orders WHERE id=?", (oid,)
    ).fetchall()
    return {"order_id": int(oid),
            "user_order": dict(user[0]) if user else None,
            "seed_order": dict(seed[0]) if seed else None}

def messages():
    rows = con.execute(
        "SELECT id, title, content, type, date, is_read FROM seed_messages ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def events():
    rows = con.execute(
        "SELECT id, event_type, target_type, target_id, event_id, result, payload, created_at"
        " FROM event_log ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def locations():
    rows = con.execute(
        "SELECT id, name, address, city, distance, category, latitude, longitude"
        " FROM seed_locations ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

if what == "orders":
    result = orders()
elif what == "order":
    if not order_id:
        sys.exit("usage: mdidi_readout.sh order <order_id>")
    result = order(order_id)
elif what == "messages":
    result = messages()
elif what == "events":
    result = events()
elif what == "all":
    result = {
        "orders": orders(),
        "messages": messages(),
        "locations": locations(),
        "events": events(),
    }
else:
    sys.exit(f"unknown readout: {what}")

print(json.dumps(result, ensure_ascii=False, indent=2))
PYEOF
