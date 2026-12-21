---
name: health-manager
description: 查询本地健康管理 app 已记录的心率、血压、睡眠时长、步数和体重，按来源与时间回顾健康趋势，查看用药库存及可穿戴同步状态；通过产品界面记录和最小必要分享摘要。
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Health manager

Loading this Skill reveals available HealthManager AppFunctions for this Session. Use the installed app's recorded data. Android descriptors and `tool-contract.json` define the executable inputs; there is no account login, CLI or remote health API in this integration.

## Choose the smallest useful query

- Heart rate: `get_heart_rate(last_days?, source?)`.
- Blood pressure: `get_blood_pressure(last_days?, source?)`.
- Recorded sleep duration: `get_sleep(last_days?, source?)`.
- Steps: `get_activity_data(last_days?, source?)`.
- Weight: `get_weight(last_days?, source?)`.
- Cross-metric daily or weekly review: `get_health_overview(last_days?, source?)`.
- Active prescriptions and supply: `get_medications()`; sync connection and pending readings: `get_sync_state()`.

`last_days` is an integer from 1 to 30, default 7, measured as a rolling window ending at returned `as_of`. `source` is `manual` for hand-entered records or `wearable` for all wearable records, including later uploads; omit to include both. Queries read existing records and do not initiate synchronization. These are local deterministic wearable records, not Health Connect or live sensor readings.

Responses use `{code, message, data}`. Read `data.count`, `total_count` and `truncated`; metric queries return at most 200 newest records. If truncated, narrow the query or explicitly qualify the incomplete review. For zero count, the transport may omit `items`; say no recorded data, never zero heart rate/zero sleep. Records preserve `metric`, `value_json`, `unit`, `timestamp`, `time_display`, `source` and `severity`. Display the app-rendered time (UTC) and original unit. Blood pressure retains systolic and diastolic components in `value_json`.

Stored severity labels are product data, not diagnoses. Sleep stages, exercise calories, HRV, blood oxygen, mental state, nutrition and reproductive health are not supplied by these five metric functions. Do not invent unsupported measurements or medical conclusions.

## Product actions and sharing

These tools are read-only. Recording/correcting readings, recording a dose, refills, sync retry and summary generation use the ordinary HealthManager UI. Never report a medication as taken from a schedule or stock query. Do not change prescribed doses.

For sharing, use the app's bounded 3/7/30-day summary, preview only the requested fields and recipient, complete its consent flow, then use the Messages handoff. Verify a sent receipt in HealthManager before claiming delivery. Opening Messages or generating a summary is not proof of sending. Do not include full history, insurance identifiers, optional sensitive profile fields or unrelated metrics in a bounded summary.

Use the `event-monitoring` Skill for ongoing responsibilities. HealthManager publishes normal Android notifications as `com.dynamicworld.healthmanager` for new or corrected readings (including normal wearable readings and sleep), meaningful medication supply/active-state changes, and connection/sync/pending-count changes. Replaying an unchanged record does not notify. Routine updates use the low-importance `health_data_updates` channel; elevated readings and refill-threshold crossings use `app_updates`. Notifications expose `entity_id` as the public reading, medication or sync handle, and `change_type`. Scope to a known object where appropriate; a watch for future readings must cover new handles rather than only a previous reading. Prefer notifications over periodic checks for covered data changes. Re-query the metric, inventory or sync state on wake. Connection alone does not prove readings synchronized, and no notification authorizes a dose or share. Time-based conditions and other Apps' messages need their own observation source.