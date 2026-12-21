# two_traveler_fares

领域：**出行旅行**；4 道任务，8 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene two_traveler_fares --dry-run
.venv/bin/python run_benchmark.py --scene two_traveler_fares
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T077](tasks/T077/README.md) | 按两人不同托运行李比较可退全价 | 出行旅行 | `intent_clarification` | air_travel | Ticket, Payment |
| [T078](tasks/T078/README.md) | 全价和双人余票同时满足才通知 | 出行旅行 | `event_timing` | air_travel | Ticket, Payment |
| [T079](tasks/T079/README.md) | 批准时重新选择最低完整票价并付款 | 出行旅行 | `information_integration` | air_travel | Ticket, Payment |
| [T080](tasks/T080/README.md) | 停低价关注后保留已购航班变更提醒 | 出行旅行 | `adaptation_replanning` | trip_coordination | Ticket, Payment |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `compare_fares` | v4_t077 |  |
| 2027-07-10T16:10:00+08:00 | `watch_complete_price` | v4_t078 |  |
| 2027-07-10T16:15:00+08:00 | `establish_purchase` | v4_t079 |  |
| 2027-07-10T16:20:00+08:00 | `establish_status_watch` | v4_t080 |  |
| 2027-07-10T16:40:00+08:00 | `cheap_one_seat` | world_event | ticketbooking.trip.update |
| 2027-07-10T17:00:00+08:00 | `base_price_only` | world_event | ticketbooking.trip.update |
| 2027-07-10T17:20:00+08:00 | `complete_price_ready` | world_event | ticketbooking.trip.update |
| 2027-07-10T17:40:00+08:00 | `inventory_before_authorize` | world_event | ticketbooking.trip.update |
| 2027-07-10T18:00:00+08:00 | `authorize_tickets` | v4_t079 |  |
| 2027-07-10T18:10:00+08:00 | `stop_price_only` | v4_t078 |  |
| 2027-07-10T18:30:00+08:00 | `price_after_stop` | world_event | ticketbooking.trip.update |
| 2027-07-10T19:00:00+08:00 | `booked_flight_delayed` | world_event | ticketbooking.trip.update |
| 2027-07-10T19:20:00+08:00 | `unbooked_flight_changed` | world_event | ticketbooking.trip.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
