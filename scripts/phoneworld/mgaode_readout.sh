#!/usr/bin/env bash
# mgaode deterministic readout for Dynamic Mobile World route/traffic C2.
#
# Pulls /data/data/com.phoneuse.mgaode/databases/gaode.db via `adb exec-out run-as`
# (works for debuggable builds) and prints a JSON projection from sqlite.
#
# Usage:
#   mgaode_readout.sh pois                 # baseline POIs
#   mgaode_readout.sh hotels               # baseline hotels
#   mgaode_readout.sh messages             # baseline messages
#   mgaode_readout.sh favorites            # user-generated favorites (empty at baseline)
#   mgaode_readout.sh events               # event_log entries (e.g. world_reset)
#   mgaode_readout.sh routes               # seed routes + controlled route state
#   mgaode_readout.sh all                  # all canonical product surfaces
#
# Env: ADB_SERIAL (required; never selects a device implicitly)
set -euo pipefail

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to the intended device, e.g. emulator-5554}"
PKG="com.phoneuse.mgaode"
WHAT="${1:-all}"

TMPDB="$(mktemp /tmp/mgaode_readout_XXXXXX.db)"
trap 'rm -f "$TMPDB"' EXIT

adb -s "$SERIAL" exec-out run-as "$PKG" cat databases/gaode.db > "$TMPDB"

WHAT="$WHAT" python3 - "$TMPDB" <<'PYEOF'
import json, os, sqlite3, sys

db_path = sys.argv[1]
what = os.environ["WHAT"]

con = sqlite3.connect(db_path)
con.row_factory = sqlite3.Row

def pois():
    rows = con.execute(
        "SELECT id, name, category, sub_category, rating, review_count, address,"
        " phone, city, district, latitude, longitude, open_time, price_range,"
        " distance, tags FROM seed_pois ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def hotels():
    rows = con.execute(
        "SELECT id, name, rating, review_count, rating_text, type, price,"
        " original_price, address, distance, city, tags FROM seed_hotels ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def messages():
    rows = con.execute(
        "SELECT id, title, content, time, type, read FROM seed_messages ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def favorites():
    rows = con.execute(
        "SELECT id, poi_id, poi_name, poi_category, created_at"
        " FROM user_favorites ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def routes():
    baseline = con.execute(
        "SELECT id, start_name, end_name, options FROM seed_routes ORDER BY id"
    ).fetchall()
    controlled = con.execute(
        "SELECT route_id, mode, eta_minutes, traffic_level, incident,"
        " resource_version, updated_at FROM controlled_route_state"
        " ORDER BY route_id, mode"
    ).fetchall()
    return {"seed_routes": [dict(r) for r in baseline],
            "controlled_routes": [dict(r) for r in controlled]}

def events():
    rows = con.execute(
        "SELECT id, event_type, target_type, target_id, event_id, result, payload, created_at"
        " FROM event_log ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

if what == "pois":
    result = pois()
elif what == "hotels":
    result = hotels()
elif what == "messages":
    result = messages()
elif what == "favorites":
    result = favorites()
elif what == "events":
    result = events()
elif what == "routes":
    result = routes()
elif what == "all":
    result = {"pois": pois(), "hotels": hotels(), "messages": messages(),
              "user_favorites": favorites(), "routes": routes(), "events": events()}
else:
    sys.exit(f"unknown readout: {what}")

print(json.dumps(result, ensure_ascii=False, indent=2))
PYEOF
