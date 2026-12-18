#!/usr/bin/env bash
set -euo pipefail

ADB_BIN="${ADB:-adb}"
CALENDAR_EVENT_ID="${1:-evt_1}"
EVENT_ID="smoke_calendar_$(date +%s)"
NOW_MS="$(date +%s%3N)"
START_MS="$((NOW_MS + 60 * 60 * 1000))"
END_MS="$((START_MS + 45 * 60 * 1000))"
JSON="{\"event_id\":\"${EVENT_ID}\",\"calendar_event_id\":\"${CALENDAR_EVENT_ID}\",\"start_time\":${START_MS},\"end_time\":${END_MS},\"location\":\"Room 4B\",\"reason\":\"Organizer rescheduled\",\"occurred_at\":${NOW_MS}}"
PAYLOAD="$(printf '%s' "${JSON}" | base64 -w0)"

"${ADB_BIN}" shell am broadcast \
  -a com.dynamicworld.calendar.WORLD_EVENT \
  -n com.dynamicworld.calendar/.receiver.CalendarWorldEventReceiver \
  --es event_b64 "${PAYLOAD}"

sleep 1
"${ADB_BIN}" shell content query \
  --uri content://com.dynamicworld.calendar.provider/events
