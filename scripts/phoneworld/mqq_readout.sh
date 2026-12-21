#!/usr/bin/env bash
# mqq (PhoneWorld) deterministic readout for Dynamic Mobile World bench (C2).
#
# Pulls /data/data/com.phoneuse.mqq/databases/qq.db via `adb exec-out run-as`
# (works for debuggable builds) and prints a JSON projection from sqlite.
#
# Usage:
#   mqq_readout.sh conversations            # baseline + user-created conversations
#   mqq_readout.sh messages <conversation_id>
#   mqq_readout.sh contacts
#   mqq_readout.sh events
#   mqq_readout.sh all                      # all of the above
#
# Env: ADB_SERIAL (required; never selects a device implicitly)
set -euo pipefail

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to the intended device, e.g. emulator-5554}"
PKG="com.phoneuse.mqq"
WHAT="${1:-all}"
CONV_ID="${2:-}"

TMPDB="$(mktemp /tmp/mqq_readout_XXXXXX.db)"
trap 'rm -f "$TMPDB"' EXIT

adb -s "$SERIAL" exec-out run-as "$PKG" cat databases/qq.db > "$TMPDB"

WHAT="$WHAT" CONV_ID="$CONV_ID" python3 - "$TMPDB" <<'PYEOF'
import json, os, sqlite3, sys

db_path = sys.argv[1]
what = os.environ["WHAT"]
conv_id = os.environ.get("CONV_ID", "")

con = sqlite3.connect(db_path)
con.row_factory = sqlite3.Row

def conversations():
    rows = con.execute(
        "SELECT id, contact_id, group_id, type, name, last_message, time, unread,"
        " avatar_emoji, is_muted, is_pinned, resource_version, updated_at"
        " FROM seed_conversations ORDER BY id"
    ).fetchall()
    out = [dict(r) for r in rows]
    user = con.execute(
        "SELECT id, name, type, avatar_emoji, last_message, member_ids, created_at"
        " FROM user_conversations ORDER BY id"
    ).fetchall()
    return {"seed_conversations": out, "user_conversations": [dict(r) for r in user]}

def messages(cid):
    seed = con.execute(
        "SELECT id, sender_id, sender_name, content, time, is_self FROM seed_messages"
        " WHERE conversation_id=? ORDER BY id", (cid,)
    ).fetchall()
    sent = con.execute(
        "SELECT id, conversation_id, conversation_name, content, created_at FROM user_messages"
        " WHERE conversation_id=? ORDER BY id", (cid,)
    ).fetchall()
    return {"conversation_id": int(cid),
            "messages": [dict(r) for r in seed],
            "user_sent_messages": [dict(r) for r in sent]}

def contacts():
    rows = con.execute(
        "SELECT id, nickname, qq_number, signature, gender, age, constellation,"
        " location, online_status, avatar_emoji, group_name, level"
        " FROM seed_contacts ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

def events():
    rows = con.execute(
        "SELECT id, event_type, target_type, target_id, event_id, result, payload,"
        " created_at FROM event_log ORDER BY id"
    ).fetchall()
    return [dict(r) for r in rows]

if what == "conversations":
    result = conversations()
elif what == "messages":
    if not conv_id:
        sys.exit("usage: mqq_readout.sh messages <conversation_id>")
    result = messages(conv_id)
elif what == "contacts":
    result = contacts()
elif what == "events":
    result = events()
elif what == "all":
    result = {"conversations": conversations(), "contacts": contacts(), "events": events()}
else:
    sys.exit(f"unknown readout: {what}")

print(json.dumps(result, ensure_ascii=False, indent=2))
PYEOF
