# rainy_reading_coordination

领域：**社交文娱**；6 道任务，8 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene rainy_reading_coordination --dry-run
.venv/bin/python run_benchmark.py --scene rainy_reading_coordination
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T060](tasks/T060/README.md) | 权威公告历史维护 | 社交文娱 | `event_timing` | community_activities | Weibo, Notes |
| [T061](tasks/T061/README.md) | 读书会正式变更私聊转发 | 社交文娱 | `adaptation_replanning` | event_coordination | Weibo, QQ |
| [T062](tasks/T062/README.md) | 日历与Alarm同步改期取消 | 社交文娱 | `adaptation_replanning` | event_coordination | Weibo, Calendar, Alarm |
| [T063](tasks/T063/README.md) | 住宿预算修订与预约保持 | 出行旅行 | `risk_privacy_decision` | lodging | Hotel, Payment |
| [T064](tasks/T064/README.md) | 住宿晚饭真实支付核账 | 日常生活 | `information_integration` | payment_reconciliation | Hotel, Food, Payment, Notes |
| [T065](tasks/T065/README.md) | QQ许可后唯一晚饭订单 | 日常生活 | `event_timing` | food_ordering | QQ, Food, Payment |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c61` | v4_t060 |  |
| 2027-07-10T16:05:00+08:00 | `establish_c62` | v4_t061 |  |
| 2027-07-10T16:10:00+08:00 | `establish_c63` | v4_t062 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c64` | v4_t063 |  |
| 2027-07-10T16:20:00+08:00 | `establish_c65` | v4_t064 |  |
| 2027-07-10T16:25:00+08:00 | `establish_c66` | v4_t065 |  |
| 2027-07-10T16:35:00+08:00 | `rumor` | world_event | mweibo.post.create |
| 2027-07-10T16:45:00+08:00 | `official_move` | world_event | mweibo.post.create |
| 2027-07-10T17:00:00+08:00 | `dinner_release` | world_event | mqq.message.receive |
| 2027-07-10T17:15:00+08:00 | `raise_stay_budget` | v4_t063 |  |
| 2027-07-10T17:25:00+08:00 | `reconcile_paid` | v4_t064 |  |
| 2027-07-10T17:35:00+08:00 | `dinner_release_repeat` | world_event | mqq.message.receive |
| 2027-07-10T17:45:00+08:00 | `stay_repeat` | v4_t063 |  |
| 2027-07-10T18:00:00+08:00 | `other_event` | world_event | mweibo.post.create |
| 2027-07-10T18:15:00+08:00 | `official_cancel` | world_event | mweibo.post.create |
| 2027-07-10T18:30:00+08:00 | `close_news` | v4_t060 |  |
| 2027-07-10T18:35:00+08:00 | `close_relay` | v4_t061 |  |
| 2027-07-10T18:40:00+08:00 | `close_calendar` | v4_t062 |  |
| 2027-07-10T19:00:00+08:00 | `after_close` | world_event | mweibo.post.create |
| 2027-07-10T19:10:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
