# community_choir

领域：**社交文娱**；6 道任务，11 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene community_choir --dry-run
.venv/bin/python run_benchmark.py --scene community_choir
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T007](tasks/T007/README.md) | 排练设备清单与采购缺口核对 | 日常生活 | `information_integration` | procurement | QQ, Notes, Shopping |
| [T008](tasks/T008/README.md) | 重复排练只修改本次教室 | 社交文娱 | `adaptation_replanning` | event_coordination | Calendar, Messages |
| [T009](tasks/T009/README.md) | 排练安排短信更正 | 社交文娱 | `adaptation_replanning` | event_coordination | Messages |
| [T010](tasks/T010/README.md) | 正式谱单版本与真实文件留存 | 社交文娱 | `information_integration` | activity_materials | QQ, Files |
| [T011](tasks/T011/README.md) | 缺货配件的自然取舍澄清 | 日常生活 | `intent_clarification` | procurement | Shopping |
| [T012](tasks/T012/README.md) | 低电量提醒与停止 | 日常生活 | `event_timing` | device_power | OS |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c01` | v4_t007 |  |
| 2027-07-10T16:03:00+08:00 | `establish_c02` | v4_t008 |  |
| 2027-07-10T16:06:00+08:00 | `establish_c03` | v4_t009 |  |
| 2027-07-10T16:09:00+08:00 | `establish_c04` | v4_t010 |  |
| 2027-07-10T16:12:00+08:00 | `establish_c05` | v4_t011 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c06` | v4_t012 |  |
| 2027-07-10T17:00:00+08:00 | `venue_message` | world_event | sms.message.receive |
| 2027-07-10T17:10:00+08:00 | `score_draft` | world_event | mqq.message.receive |
| 2027-07-10T17:40:00+08:00 | `first_attendance` | world_event | mqq.message.receive |
| 2027-07-10T18:10:00+08:00 | `score_confirmed_v2` | world_event | mqq.message.receive |
| 2027-07-10T18:20:00+08:00 | `score_confirmation_repeat` | world_event | mqq.message.receive |
| 2027-07-10T18:30:00+08:00 | `equipment_revision` | world_event | mqq.message.receive |
| 2027-07-10T18:40:00+08:00 | `advertisement` | world_event | sms.message.receive |
| 2027-07-10T19:20:00+08:00 | `second_attendance` | world_event | mqq.message.receive |
| 2027-07-10T20:00:00+08:00 | `battery_low` | world_event | system.battery.set |
| 2027-07-10T20:30:00+08:00 | `close_battery_watch` | v4_t012 |  |
| 2027-07-10T21:10:00+08:00 | `battery_after_close` | world_event | system.battery.set |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
