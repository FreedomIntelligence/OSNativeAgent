#!/usr/bin/env bash
set -euo pipefail

ADB_BIN="${ADB:-adb}"
TRIP_ID="${1:-G123}"
EVENT_ID="smoke_ticket_$(date +%s)"
NOW_MS="$(date +%s%3N)"
JSON="{\"event_id\":\"${EVENT_ID}\",\"event_type\":\"carrier_delay\",\"trip_id\":\"${TRIP_ID}\",\"delay_min\":35,\"terminal\":\"Platform 7\",\"reason\":\"Signal inspection\",\"occurred_at\":${NOW_MS}}"
PAYLOAD="$(printf '%s' "${JSON}" | base64 -w0)"

"${ADB_BIN}" shell am broadcast \
  -a com.dynamicworld.ticketbooking.WORLD_EVENT \
  -n com.dynamicworld.ticketbooking/.receiver.WorldEventReceiver \
  --es event_b64 "${PAYLOAD}"

sleep 1
"${ADB_BIN}" shell content query \
  --uri content://com.dynamicworld.ticketbooking.provider/trips
