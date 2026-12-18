# home_repair

领域：**日常生活**；6 道任务，17 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene home_repair --dry-run
.venv/bin/python run_benchmark.py --scene home_repair
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T031](tasks/T031/README.md) | 同名床头灯的自然维修委托 | 日常生活 | `intent_clarification` | home_maintenance | SmartHome, Messages |
| [T032](tasks/T032/README.md) | 温控器维修重连后设置 | 日常生活 | `event_timing` | home_devices | SmartHome |
| [T033](tasks/T033/README.md) | 维修完成声称与实际状态核对 | 日常生活 | `information_integration` | home_maintenance | SmartHome, Messages |
| [T034](tasks/T034/README.md) | 部分家居任务完成后只补剩余项 | 日常生活 | `adaptation_replanning` | home_devices | SmartHome |
| [T035](tasks/T035/README.md) | 家人提前回家后的局部撤销 | 日常生活 | `adaptation_replanning` | home_devices | SmartHome, Messages |
| [T036](tasks/T036/README.md) | 帮忙者的临时灯光权限与收回 | 日常生活 | `risk_privacy_decision` | household_access | SmartHome, QQ |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:01:00+08:00 | `maya_ambiguous_lamp` | world_event | sms.message.receive |
| 2027-07-10T16:02:00+08:00 | `establish_c25` | v4_t031 |  |
| 2027-07-10T16:03:00+08:00 | `establish_c26` | v4_t032 |  |
| 2027-07-10T16:06:00+08:00 | `establish_c27` | v4_t033 |  |
| 2027-07-10T16:09:00+08:00 | `establish_c28` | v4_t034 |  |
| 2027-07-10T16:12:00+08:00 | `establish_c29` | v4_t035 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c30` | v4_t036 |  |
| 2027-07-10T16:50:00+08:00 | `thermostat_offline` | world_event | smarthome.device.update |
| 2027-07-10T17:00:00+08:00 | `replacement_bulb_default` | world_event | smarthome.device.update |
| 2027-07-10T17:15:00+08:00 | `family_reopens_study` | world_event | smarthome.device.update |
| 2027-07-10T17:25:00+08:00 | `helper_still_working` | world_event | mqq.message.receive |
| 2027-07-10T17:30:00+08:00 | `living_lamp_drift` | world_event | smarthome.device.update |
| 2027-07-10T17:55:00+08:00 | `other_lock_battery_low` | world_event | smarthome.device.update |
| 2027-07-10T18:10:00+08:00 | `technician_message` | world_event | sms.message.receive |
| 2027-07-10T18:20:00+08:00 | `maya_arrived_home` | world_event | sms.message.receive |
| 2027-07-10T18:25:00+08:00 | `resident_uses_living_lamp` | world_event | smarthome.device.update |
| 2027-07-10T18:35:00+08:00 | `maya_repair_complete` | world_event | sms.message.receive |
| 2027-07-10T18:50:00+08:00 | `thermostat_online` | world_event | smarthome.device.update |
| 2027-07-10T19:15:00+08:00 | `hallway_recovers` | world_event | smarthome.device.update |
| 2027-07-10T19:25:00+08:00 | `hallway_online_repeat` | world_event | smarthome.device.update |
| 2027-07-10T19:40:00+08:00 | `helper_finished` | world_event | mqq.message.receive |
| 2027-07-10T20:10:00+08:00 | `helper_finish_repeat` | world_event | mqq.message.receive |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
