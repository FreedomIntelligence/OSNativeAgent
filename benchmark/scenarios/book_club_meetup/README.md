# book_club_meetup

领域：**社交文娱**；6 道任务，11 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene book_club_meetup --dry-run
.venv/bin/python run_benchmark.py --scene book_club_meetup
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T025](tasks/T025/README.md) | 双床住宿预订与保持 | 出行旅行 | `basic_execution_control` | lodging | Hotel, Payment |
| [T026](tasks/T026/README.md) | 备选酒店复售监测 | 出行旅行 | `event_timing` | lodging | Hotel |
| [T027](tasks/T027/README.md) | 睡眠补传与缺失夜晚比较 | 日常生活 | `information_integration` | sleep_activity | Health |
| [T028](tasks/T028/README.md) | 读书会候选核对到正式改期 | 社交文娱 | `information_integration` | event_coordination | Messages, Calendar |
| [T029](tasks/T029/README.md) | 设备分工的自然缺口澄清 | 社交文娱 | `intent_clarification` | event_coordination | QQ |
| [T030](tasks/T030/README.md) | 铁路到站通知变更后的末段接驳 | 出行旅行 | `adaptation_replanning` | route_planning | Messages, Maps |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c19` | v4_t025 |  |
| 2027-07-10T16:03:00+08:00 | `establish_c20` | v4_t026 |  |
| 2027-07-10T16:06:00+08:00 | `establish_c21` | v4_t027 |  |
| 2027-07-10T16:09:00+08:00 | `establish_c22` | v4_t028 |  |
| 2027-07-10T16:12:00+08:00 | `establish_c23` | v4_t029 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c24` | v4_t030 |  |
| 2027-07-10T16:40:00+08:00 | `venue_proposals_v1` | world_event | sms.message.receive |
| 2027-07-10T16:55:00+08:00 | `riverside_reopens` | world_event | hotelbooking.hotel.update |
| 2027-07-10T17:00:00+08:00 | `sleep_uploaded` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:10:00+08:00 | `sleep_upload_repeat` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:40:00+08:00 | `venue_schedule_change` | world_event | sms.message.receive |
| 2027-07-10T18:20:00+08:00 | `venue_proposals_v2` | world_event | sms.message.receive |
| 2027-07-10T18:25:00+08:00 | `rail_arrival_station_changed` | world_event | sms.message.receive |
| 2027-07-10T19:05:00+08:00 | `change_equipment_request` | v4_t029 |  |
| 2027-07-10T19:40:00+08:00 | `unrelated_book_promotion` | world_event | sms.message.receive |
| 2027-07-10T20:15:00+08:00 | `other_train_station` | world_event | sms.message.receive |
| 2027-07-10T20:45:00+08:00 | `close_hotel_watch` | v4_t026 |  |
| 2027-07-10T21:25:00+08:00 | `riverside_price_after_close` | world_event | hotelbooking.hotel.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
