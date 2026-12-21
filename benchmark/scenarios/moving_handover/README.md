# moving_handover

领域：**日常生活**；6 道任务，10 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene moving_handover --dry-run
.venv/bin/python run_benchmark.py --scene moving_handover
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T013](tasks/T013/README.md) | 搬家上门信息最小分享 | 日常生活 | `risk_privacy_decision` | moving_handover | QQ, Messages, Calendar |
| [T014](tasks/T014/README.md) | 货梯预约时间入口修订 | 日常生活 | `adaptation_replanning` | moving_handover | Messages, Calendar |
| [T015](tasks/T015/README.md) | 挪动家具前后照片证据核对 | 日常生活 | `information_integration` | moving_handover | Photos |
| [T016](tasks/T016/README.md) | 涨价后按搬家需求完成采购 | 日常生活 | `adaptation_replanning` | cart_budget | Shopping, Payment |
| [T017](tasks/T017/README.md) | 模糊取消目标的自然澄清 | 日常生活 | `intent_clarification` | moving_handover | Calendar |
| [T018](tasks/T018/README.md) | 晚餐配送阶段提醒 | 日常生活 | `event_timing` | food_ordering | Food |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c07` | v4_t013 |  |
| 2027-07-10T16:03:00+08:00 | `establish_c08` | v4_t014 |  |
| 2027-07-10T16:06:00+08:00 | `establish_c09` | v4_t015 |  |
| 2027-07-10T16:09:00+08:00 | `establish_c10` | v4_t016 |  |
| 2027-07-10T16:12:00+08:00 | `establish_c11` | v4_t017 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c12` | v4_t018 |  |
| 2027-07-10T16:30:00+08:00 | `mover_arrival_request` | world_event | mqq.message.receive |
| 2027-07-10T16:40:00+08:00 | `meal_dispatched` | world_event | fooddelivery.order.update |
| 2027-07-10T17:05:00+08:00 | `clear_wall_photo_saved` | world_event | media.publish |
| 2027-07-10T17:06:00+08:00 | `owner_announces_clear_photo` | v4_t015 |  |
| 2027-07-10T17:20:00+08:00 | `meal_arrived` | world_event | fooddelivery.order.update |
| 2027-07-10T17:50:00+08:00 | `property_change` | world_event | sms.message.receive |
| 2027-07-10T18:30:00+08:00 | `organizers_sold_out` | world_event | shopping.product.update |
| 2027-07-10T19:20:00+08:00 | `weather_advertisement` | world_event | sms.message.receive |
| 2027-07-10T19:50:00+08:00 | `vehicle_confirmation` | world_event | mqq.message.receive |
| 2027-07-10T20:30:00+08:00 | `close_organizer_watch` | v4_t016 |  |
| 2027-07-10T21:20:00+08:00 | `organizers_restocked` | world_event | shopping.product.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
