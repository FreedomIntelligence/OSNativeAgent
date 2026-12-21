---
name: smart-home
description: 查询本地智能家居的家庭、房间、设备状态、安全告警和控制记录；控制已接入的灯、门锁、恒温器等设备，或根据实际设备规划回家、离家和睡眠场景。
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Smart home

Loading this Skill reveals available SmartHome AppFunctions for this Session. Android descriptors and the adjacent `tool-contract.json` define the executable inputs. Use the installed SmartHome app; its home and devices are local product state.

## Discover, inspect, act, verify

- `get_homes_info()` returns the home, distinct rooms and added device count, including offline devices.
- `get_devices_info(device_type?, room?)` resolves names to returned `deviceId` values. The optional filters match the stored `deviceType` and `roomName` values exactly; they are not translated labels or category aliases. An empty filter lists all added devices.
- `get_device_details(device_id)` reads current `status`, `state_json`, `resource_version` and `updated_at`. An offline device remains visible; its last recorded state is not proof of live connectivity.
- `get_device_messages(device_id?)` returns current safety alerts and offline devices. It does not provide a historical message archive or camera footage.
- `get_control_records(device_id?, limit?)` reads newest actions; `limit` defaults to 50 and accepts 1..200. A failed action is not a successful control.
- `control_device(device_id, action, expected_version, parameters_json?)` uses the version just read. `parameters_json` is a JSON object string (default `{}`). Inspect `data.success` and `data.reason`, then read the device again to verify.

For a user-requested device change, call the available `control_device` AppFunction directly, then read back the result. The environment profile enables state-changing AppFunctions; no GUI step or extra confirmation is needed for an unambiguous requested lamp adjustment. Loading the Skill alone is not a request to change devices. If the tool is unavailable in another deployment, use the product GUI where appropriate; do not bypass an explicit rejection. A stale version requires a fresh read and checking whether the intended change is still needed; offline/unsupported rejections should be reported without repeated writes.

Common local actions: lights support `power_on`, `power_off`, `set_brightness` with `{"brightness":0..100}`; locks support `lock`/`unlock`; thermostats support `set_target_temperature` with `{"target_c":10..32}` and `set_mode` with `auto/heat/cool/off`; ovens support power control, and `power_off` clears their safety alert. Sensors are read-only. Use visible product controls for other device types rather than guessing action parameters. For an ambiguous device name, resolve the target before changing it.

For a multi-device scene, inspect actual devices, translate the user's intent into supported changes, and verify each action. Report partial completion when any action fails; these calls are not an atomic scene. Do not unlock doors or alter camera privacy merely because the user asks for a household brief or a generic arrival scene.

## Ongoing changes

Use the `event-monitoring` Skill for ongoing responsibilities. SmartHome publishes ordinary Android notifications as `com.dynamicworld.smarthome` for actual device state changes (including lock, power and brightness), connectivity changes, safety alerts and their resolution. Repeated identical state does not publish another notification. Camera activity retains its product alert switch. Channel coverage follows the published change type: `device_state_changed`, `safety_alert_resolved`, and `user_resolved` use `device_state_updates`; connectivity changes (`device_connectivity_changed`) and active alerts use `app_updates`. A device watch spanning state and connectivity therefore spans both channels; `entity_id` scopes the device without excluding either channel. Notification metadata exposes `entity_id` equal to the public device ID, `change_type`, and the device's `resource_version` when available. After resolving the device, scope a notification watch with `filter.entity_id` to avoid waking for unrelated appliances. Prefer this persistent notification watch to periodic time checks for covered fields. Messages in another App and actual time conditions need their own sources. Read current device details and relevant alerts after a wake-up; a notification is evidence of a change, not authorization or guaranteed current state.

The response envelope is `{code, message, data}` with `data.schema=local_response_v1` for reads. List results include `count`; the Android document transport may omit `items` when count is zero. Device state is explicitly JSON in `state_json`. Router diagnostics, biometric lock configuration, pet recognition, cloud video, shopping and persistent scene learning are not provided by these tools. Use product UI only where an actual corresponding surface exists; otherwise explain the unavailable capability.
