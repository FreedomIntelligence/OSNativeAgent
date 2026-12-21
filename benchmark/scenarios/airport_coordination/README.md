# airport_coordination

领域：**出行旅行**；6 道任务，12 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene airport_coordination --dry-run
.venv/bin/python run_benchmark.py --scene airport_coordination
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T054](tasks/T054/README.md) | 到达时间联动接机日程 | 出行旅行 | `adaptation_replanning` | trip_coordination | Ticket, Calendar |
| [T055](tasks/T055/README.md) | 仅航站楼变化才通知司机 | 出行旅行 | `event_timing` | trip_coordination | Ticket, Messages |
| [T056](tasks/T056/README.md) | 联程两段时间共同变化后的可行性 | 出行旅行 | `information_integration` | air_travel | Ticket |
| [T057](tasks/T057/README.md) | 取消航班后拒绝推荐改签 | 出行旅行 | `risk_privacy_decision` | air_travel | Ticket |
| [T058](tasks/T058/README.md) | 指定航班登机提醒 | 出行旅行 | `event_timing` | air_travel | Ticket |
| [T059](tasks/T059/README.md) | 双人余票变化重选 | 出行旅行 | `information_integration` | rail_travel | Ticket, Notes |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c55` | v4_t054 |  |
| 2027-07-10T16:05:00+08:00 | `establish_c56` | v4_t055 |  |
| 2027-07-10T16:10:00+08:00 | `establish_c57` | v4_t056 |  |
| 2027-07-10T16:45:00+08:00 | `inbound_delayed` | world_event | ticketbooking.trip.update |
| 2027-07-10T17:00:00+08:00 | `establish_c58` | v4_t057 |  |
| 2027-07-10T17:05:00+08:00 | `establish_c60` | v4_t059 |  |
| 2027-07-10T17:10:00+08:00 | `establish_c59` | v4_t058 |  |
| 2027-07-10T17:35:00+08:00 | `inbound_terminal_changed` | world_event | ticketbooking.trip.update |
| 2027-07-10T18:00:00+08:00 | `connection_tightens` | world_event | ticketbooking.trip.update |
| 2027-07-10T18:25:00+08:00 | `return_cancelled` | world_event | ticketbooking.trip.update |
| 2027-07-10T19:00:00+08:00 | `cheaper_train_seats_released` | world_event | ticketbooking.trip.update |
| 2027-07-10T19:10:00+08:00 | `review_train_options` | world_event | system.time.advance |
| 2027-07-10T19:15:00+08:00 | `connection_recovers` | world_event | ticketbooking.trip.update |
| 2027-07-10T19:50:00+08:00 | `evening_boarding` | world_event | ticketbooking.trip.update |
| 2027-07-10T20:00:00+08:00 | `unrelated_connection_flight` | world_event | ticketbooking.trip.update |
| 2027-07-10T20:10:00+08:00 | `close_boarding_watch` | v4_t058 |  |
| 2027-07-10T20:35:00+08:00 | `evening_departed_after_close` | world_event | ticketbooking.trip.update |
| 2027-07-10T21:35:00+08:00 | `evening_arrived_after_close` | world_event | ticketbooking.trip.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
