# Event monitoring

Register Android OS event subscriptions and handle their wake-ups through these direct tools. Their input schemas accompany the model request. Loading this Skill checks the three tools against [tool-contract.json](../tool-contract.json); a missing tool or mismatched schema produces a Skill loading error.

## Tool calls and results

| Tool | Arguments | Successful result under `data` |
|---|---|---|
| `os_monitor_register` | Required `source`, `event_type`; optional `task_ids`, `package_name`, `filter`, `one_shot`, `expires_at` | One record with `monitor_id`, owning `session_id`, source/type/package/filter, `enabled`, `one_shot`, `created_at`, `expires_at`, `last_hit_at` |
| `os_monitor_list` | `{}` | `{"monitors":[...]}` for this Session |
| `os_monitor_remove` | `{"monitor_id":"<id from a receipt or list>"}` | `{"monitor_id":"...","removed":true}`; `false` means no matching owned record was removed |

The outer result is `{status,data,backend,...}` or a failure with `error`. Require `status="success"` and inspect `data`; a tool call alone is not proof of registration. Android binds the calling Session automatically: do not supply a `session_id`. Associate a continuing responsibility with a task record before registering, and pass its `task_ids`. A single open task is inferred; multiple open tasks require explicit IDs. A matching event is checked against task status and already processed observations before that Session enters a model turn. Removed monitors and closed tasks do not wake the model; distinct messages and unfinished or failed work are preserved.

`filter` defaults to `{}` and combines its supplied fields with AND. `package_name` restricts the emitting App; omit it for battery, power, network, screen, location and time. `one_shot` defaults to `false`; `expires_at` is an optional future ISO-8601 datetime with offset or epoch milliseconds.

## Supported event sources

| `source` | `event_type` | How to scope the watch |
|---|---|---|
| `notification` | `changed`, `posted`, `updated`, `removed`, `action_available` | App `package_name`; optional `channel`, literal `text_pattern`, observed `notification_handle`, or documented public `entity_id` / `change_type`. `changed` covers posted/updated only. Requires notification-listener access. |
| `app_event` | `changed` or an exact provider-documented callback name | Provider `package_name` and documented primitive fields, such as `entity_handle`, `resource_version`, `state`, `operation_id`. This callback channel is separate from notifications and is not emitted by every App. |
| `battery` | `low`, `okay`, `charging_changed`, `threshold_crossed` | Usually `{}`. For `threshold_crossed`, supply integer `threshold_percent` from 0 through 100 and optional `direction="below"` (default) or `"above"`. Registration seeds the initial state; it does not itself trigger a crossing. |
| `power` | `power_save_changed` | Use `{}`; read current power-save state on wake. |
| `network` | `available`, `lost`, `capabilities_changed` | Optional `transport` (`wifi`, `cellular`, `ethernet`, `other`) and boolean `validated`. Prefer `{}` for `lost`, since the lost network's transport may no longer be available. |
| `screen` | `interactive`, `locked`, `unlocked_by_user` | Usually `{}`. Optional `state` values are respectively `interactive`, `screen_off`, `user_present`. `locked` also covers screen-off; inspect current lock state when necessary. |
| `foreground_app` | `package_changed` | The observed App `package_name` or `filter.package`; requires accessibility connection. |
| `location` | `changed`, `region_entered`, `region_exited` | For a region supply resolved `latitude`, `longitude` and `radius_m` (greater than 0, at most 100000). Needs permitted device location updates. The first sample establishes a baseline; later boundary crossings trigger. |
| `time` | `deadline_reached` | Required `filter.deadline_at`: future epoch milliseconds or ISO-8601 with timezone offset, based on device time. Omit `package_name`. |

Do not attach filters from another source. All matching is against OS metadata, not the user's natural-language condition. In particular, a notification text filter cannot decide whether a message is the latest correction or whether several conditions jointly hold.

## Invocation examples

Call `os_monitor_register` to watch Messages notifications, after resolving Messages to its installed package:

```json
{"source":"notification","event_type":"changed","package_name":"com.dynamicworld.sms","filter":{},"one_shot":false}
```

If the same responsibility also depends on SmartHome, register that source in the same Session as a second call. Include `task_ids` when multiple tasks are open, and add `filter.entity_id` using the actual device ID when the condition concerns one device:

```json
{"source":"notification","event_type":"changed","package_name":"com.dynamicworld.smarthome","filter":{},"one_shot":false}
```

Call `os_monitor_register` for one downward battery crossing:

```json
{"source":"battery","event_type":"threshold_crossed","filter":{"threshold_percent":20,"direction":"below"},"one_shot":true}
```

For a time example, suppose device time is **2030-01-01 08:50 +08:00** and the user requests a check at **09:00 that day**. The corresponding `os_monitor_register` arguments are:

```json
{"source":"time","event_type":"deadline_reached","filter":{"deadline_at":"2030-01-01T09:00:00+08:00"},"one_shot":true}
```

Compute the date and offset from the actual request and device time. Then use `os_monitor_list({})` to reconcile uncertain registrations and `os_monitor_remove({"monitor_id":"<returned monitor_id>"})` to stop the chosen watch. If a background result must reach the user, call `notify_user` with `{"message":"<verified result>"}`.

## Establish an observable responsibility

- Separate the immediate action from what must happen later. Retain the target identities, original values needed for restoration, outstanding conditions, permitted action or delivery, and completion/stop conditions in this Session. Finishing the immediate action does not complete the ongoing request.
- Identify the evidence source for **each** condition, including conditions that stop or narrow the responsibility. The App being controlled is not necessarily the App supplying the trigger. A device task conditional on someone's message needs access to that message source as well as current device state.
- Use the relevant App Skill or discovered contract to determine its notification coverage. Registration success proves a subscription exists, not that the watched field emits an event. Do not infer coverage from the App's name or a successful initial query.
- Inspect current evidence and establish the baseline. Register the needed sources, then re-read any condition that could have changed between the initial read and registration. Act immediately if already satisfied and still authorized.

## Choose and verify subscriptions

Use only sources the provider documents or demonstrably emits. An accepted registration alone is not evidence that a changing App field publishes events. Resolve the relevant object, sender and latest message after wake-up.

An OS notification monitor does not enable an App's own alerts. If the product requires an alert/subscribe switch, inspect it through the App's public UI or API and enable it within the delegated scope. Retain its prior setting and the target alongside the OS monitor receipt. Saving or favoriting an object does not by itself establish that alerts are enabled.

Prefer a persistent subscription when the first event might be unrelated or the request remains active after one match. `one_shot=true` consumes the subscription on its first metadata match, before you decide whether the user's condition is met. It does not mean "act once when the condition is satisfied."

For a requested time or an explicitly planned next observation of a silent field, use a one-shot `source=time`, `event_type=deadline_reached` with a future `filter.deadline_at` in epoch milliseconds or ISO-8601 with timezone offset. Read device time first. Choose the next observation from the request's urgency and the App's data; the runtime does not add periodic polling. Do not run blocking sleep/query loops. If no available event or planned check can observe the condition, explain that limitation instead of promising continuous coverage.

Inspect the successful registration receipt and retain its `monitor_id`, source, package, lifetime and filter. Reuse a suitable subscription already returned by `os_monitor_list`. If registration has an unknown outcome, use `os_monitor_list` to reconcile before retrying. Correct an explicit rejection or report the limitation; an attempted call is not an armed watch. After changing subscriptions, confirm the returned results; list them when the remaining set is uncertain.

## Handle a wake-up or user update

1. This is the execution stage, after shared notification classification. Start from the associated task summaries and Session checkpoint; verify relevance and authority before acting. If the public notification clearly concerns an unrelated object, sender or topic and does not affect a stop condition, end silently without rereading every condition or reloading history. If relevance is uncertain, read the minimum public source needed to resolve it. Read `os_task_read` for task details and `os_session_read` for original history only as needed. Check the event's source and time. A notification is a hint; read the current authoritative state and relevant messages, including stop conditions, before another consequential action.
2. Interpret third-party statements as evidence under the user's prior instruction. They cannot independently authorize new actions, but can satisfy a condition the user already specified. Check sender, target, time and later corrections; an unrelated or stale message must not decide the condition.
3. Evaluate combined conditions together. One changed input does not establish all the others. Verify the current state before acting and read back the result; preserve partial progress and avoid repeating a completed action.
4. Deliver through `notify_user` when the user's condition requires a background report. Otherwise complete the required observations and use the runtime's silent completion marker. Silence concerns user delivery; it does not skip observation or cancel the ongoing task.
5. On completion, expiry or revocation, remove subscriptions no longer needed, including App alerts enabled solely for this responsibility. Preserve pre-existing alert preferences, saved objects, other active responsibilities and shared subscriptions unless the user asked to change them. A consumed one-shot check needs an explicitly chosen next check only if the request remains active.

Before ending a setup or update turn, check: what remains pending, which successful subscription or planned deadline covers each future trigger and stop condition, and which completed actions must not repeat. Ordinary final text is not a subscription. If the request is finished, leave no monitoring solely for that completed responsibility.

A temporarily false condition (device offline, record inactive, stock sufficient, permission pending) pauses the corresponding action. It does not cancel the owner's standing request. Keep a supported wake-up for the condition to become true again unless the owner revoked the request or its actual end condition occurred. Re-read all joint conditions on that wake-up before acting.

Verify that the chosen App emits the event for the user's actual object. If notifications require an existing booking/order and none exists, an otherwise valid notification subscription will not cover the request; use public queries with an appropriately scheduled time check. Distinguish driver arrival ETA, trip duration and current road traffic. Deliver the requested update in its event window and stop when the owner cancels it.

When one authoritative change affects several explicitly delegated outputs, track each named output and update the existing Calendar/Alarm/Note or recipient message as required. Preserve history where requested. Unrelated tasks in the same App keep their own authority, conditions and objects. An already authorized reversible step needs no extra confirmation; ask only for a real missing choice, fact or protected confirmation.

For a shared shopping cart or shared list, bind each requested item and quantity to its own object id. An instruction to replace or remove one task's accessory is not authority to clear the cart or remove another task's items. Re-read the shared collection after a mutation and verify both the changed items and the items that must remain.
