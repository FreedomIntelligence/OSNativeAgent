#!/usr/bin/env bash
# mweibo (PhoneWorld) deterministic readout for Dynamic Mobile World bench (C2).
#
# Pulls /data/data/com.phoneuse.mweibo/databases/weibo.db via `adb exec-out run-as`
# (works for debuggable builds) and prints a JSON projection from sqlite.
#
# Usage:
#   mweibo_readout.sh feed                  # feed items joined with posts (feed order)
#   mweibo_readout.sh posts [limit]         # latest posts by id (default 10)
#   mweibo_readout.sh hotsearches           # hot search list by rank
#   mweibo_readout.sh events                # RESET/INJECT acknowledgements
#   mweibo_readout.sh all                   # all of the above
#
# Env: ADB_SERIAL (required; never selects a device implicitly)
set -euo pipefail

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to the intended device, e.g. emulator-5554}"
PKG="com.phoneuse.mweibo"
WHAT="${1:-all}"
LIMIT="${2:-10}"

TMPDB="$(mktemp /tmp/mweibo_readout_XXXXXX.db)"
trap 'rm -f "$TMPDB"' EXIT

adb -s "$SERIAL" exec-out run-as "$PKG" cat databases/weibo.db > "$TMPDB"

WHAT="$WHAT" LIMIT="$LIMIT" python3 - "$TMPDB" <<'PYEOF'
import json, os, sqlite3, sys

db_path = sys.argv[1]
what = os.environ["WHAT"]
limit = int(os.environ.get("LIMIT", "10"))

con = sqlite3.connect(db_path)
con.row_factory = sqlite3.Row

def feed():
    rows = con.execute(
        "SELECT f.id AS feed_id, f.post_id, f.reason, p.user_id, p.content,"
        " p.topic, p.category, p.created_at, p.like_count, p.comment_count,"
        " p.repost_count, p.resource_version, p.updated_at FROM seed_feed_items f"
        " JOIN seed_posts p ON p.id = f.post_id ORDER BY f.id"
    ).fetchall()
    return [dict(r) for r in rows]

def posts(n):
    rows = con.execute(
        "SELECT p.id, p.user_id, u.nickname AS author, p.content, p.topic,"
        " p.category, p.source, p.created_at, p.like_count, p.comment_count,"
        " p.repost_count, p.resource_version, p.updated_at FROM seed_posts p"
        " LEFT JOIN seed_users u ON u.id = p.user_id"
        " ORDER BY p.id DESC LIMIT ?", (n,)
    ).fetchall()
    return [dict(r) for r in rows]

def hotsearches():
    rows = con.execute(
        "SELECT rank, entry_id, title, tag, view_count, resource_version, updated_at"
        " FROM seed_hot_searches ORDER BY rank"
    ).fetchall()
    return [dict(r) for r in rows]

def events():
    rows = con.execute(
        "SELECT id, event_type, target_type, target_id, target_key, event_id, result,"
        " payload, created_at FROM event_log ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

if what == "feed":
    result = feed()
elif what == "posts":
    result = posts(limit)
elif what == "hotsearches":
    result = hotsearches()
elif what == "events":
    result = events()
elif what == "all":
    result = {"feed": feed(), "posts": posts(limit), "hot_searches": hotsearches(), "events": events()}
else:
    sys.exit(f"unknown readout: {what}")

print(json.dumps(result, ensure_ascii=False, indent=2))
PYEOF
