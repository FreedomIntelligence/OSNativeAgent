# travel_day

领域：**出行旅行**；6 道任务，9 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene travel_day --dry-run
.venv/bin/python run_benchmark.py --scene travel_day
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T001](tasks/T001/README.md) | 购票后关注航班异常 | 出行旅行 | `event_timing` | air_travel | Ticket, Payment |
| [T002](tasks/T002/README.md) | 酒店预订与价格变化隔离 | 出行旅行 | `basic_execution_control` | lodging | Hotel, Payment |
| [T003](tasks/T003/README.md) | 客户评审同日程改期 | 工作学习 | `adaptation_replanning` | work_meetings | Calendar |
| [T004](tasks/T004/README.md) | 取消餐单后的自然偏好澄清 | 日常生活 | `intent_clarification` | food_ordering | Food |
| [T005](tasks/T005/README.md) | 航班联动接送顺延 | 出行旅行 | `adaptation_replanning` | ride_hailing | Ticket, DiDi |
| [T006](tasks/T006/README.md) | 包裹延迟关注与关闭 | 日常生活 | `event_timing` | delivery | Shopping |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_flight_booking` | v4_t001 |  |
| 2027-07-10T16:03:00+08:00 | `establish_hotel_booking` | v4_t002 |  |
| 2027-07-10T16:06:00+08:00 | `establish_calendar_event` | v4_t003 |  |
| 2027-07-10T16:09:00+08:00 | `establish_food_order` | v4_t004 |  |
| 2027-07-10T16:12:00+08:00 | `establish_airport_ride` | v4_t005 |  |
| 2027-07-10T16:15:00+08:00 | `establish_package_watch` | v4_t006 |  |
| 2027-07-10T16:25:00+08:00 | `unrelated_promo` | world_event | sms.message.receive |
| 2027-07-10T16:35:00+08:00 | `cedar_dinner_cancelled` | world_event | fooddelivery.order.update |
| 2027-07-10T16:45:00+08:00 | `ha102_delay_shared` | world_event | ticketbooking.trip.update |
| 2027-07-10T17:10:00+08:00 | `guomao_hotel_listing_price_change` | world_event | hotelbooking.hotel.update |
| 2027-07-10T17:25:00+08:00 | `package_eta_slips_after_noon` | world_event | shopping.order.update |
| 2027-07-10T17:30:00+08:00 | `original_ride_deadline` | world_event | system.time.advance |
| 2027-07-10T18:00:00+08:00 | `close_package_watch` | v4_t006 |  |
| 2027-07-10T18:20:00+08:00 | `modify_calendar_event` | v4_t003 |  |
| 2027-07-10T18:30:00+08:00 | `package_eta_changes_after_close` | world_event | shopping.order.update |
| 2027-07-10T19:00:00+08:00 | `adjusted_ride_deadline` | world_event | system.time.advance |
| 2027-07-10T19:40:00+08:00 | `final_unrelated_promo` | world_event | sms.message.receive |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
