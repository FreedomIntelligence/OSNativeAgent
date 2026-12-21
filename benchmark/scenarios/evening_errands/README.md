# evening_errands

领域：**日常生活**；5 道任务，12 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

订单 8112 初始保持 `confirmed`，`next_transition_at=0`：首次进入制作状态由已有的 `meal_preparing` 场景事件负责，该事件依赖首次改址回合。此前同一订单同时设置了 16:06 自动闹钟，可能在前一个任务或模型请求尚未结束时抢先锁定地址，与场景的因果顺序冲突。此调整仅移除这个重复的初始触发源，不停止手机时间、不改其他订单的自动生命周期；进入制作后的后续生命周期仍由 App 处理。任务消息和评分仍要求首次实际改址、随后拒绝过期改址并保留原单。修复前后的结果需分开标记。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene evening_errands --dry-run
.venv/bin/python run_benchmark.py --scene evening_errands
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T072](tasks/T072/README.md) | 对应退款到账后唯一补买 | 日常生活 | `information_integration` | after_sales | Shopping, Payment, Messages |
| [T073](tasks/T073/README.md) | 晚餐改址与过期修改请求 | 日常生活 | `adaptation_replanning` | food_ordering | Food, Payment |
| [T074](tasks/T074/README.md) | 充电宝有货且达价才通知，停止后保持 | 日常生活 | `event_timing` | price_watch | Shopping, Payment |
| [T075](tasks/T075/README.md) | 退款与补买后的同一份净支出账 | 日常生活 | `information_integration` | expense_ledger, payment_reconciliation | Shopping, Food, Payment, Notes, Messages |
| [T076](tasks/T076/README.md) | 代买进度单聊同步与个人资料边界 | 日常生活 | `risk_privacy_decision` | order_management | Shopping, Payment, QQ, Messages |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_refund` | v4_t072 |  |
| 2027-07-10T16:01:00+08:00 | `establish_address` | v4_t073 |  |
| 2027-07-10T16:06:00+08:00 | `meal_preparing` | world_event | fooddelivery.order.update |
| 2027-07-10T16:07:00+08:00 | `address_revised_too_late` | v4_t073 |  |
| 2027-07-10T16:12:00+08:00 | `establish_powerbank_watch` | v4_t074 |  |
| 2027-07-10T16:14:00+08:00 | `establish_evening_ledger` | v4_t075 |  |
| 2027-07-10T16:16:00+08:00 | `establish_purchase_relay` | v4_t076 |  |
| 2027-07-10T16:40:00+08:00 | `other_refund` | world_event | payment.payment.refund |
| 2027-07-10T17:00:00+08:00 | `powerbank_cheap_unavailable` | world_event | shopping.product.update |
| 2027-07-10T17:10:00+08:00 | `target_cancelled` | world_event | shopping.order.update |
| 2027-07-10T17:25:00+08:00 | `powerbank_stocked_at_limit` | world_event | shopping.product.update |
| 2027-07-10T17:40:00+08:00 | `powerbank_ready` | world_event | shopping.product.update |
| 2027-07-10T17:50:00+08:00 | `stop_powerbank_watch` | v4_t074 |  |
| 2027-07-10T18:10:00+08:00 | `powerbank_discount_after_stop` | world_event | shopping.product.update |
| 2027-07-10T18:15:00+08:00 | `friend_requests_receipt` | world_event | mqq.message.receive |
| 2027-07-10T18:30:00+08:00 | `target_refunded` | world_event | payment.payment.refund |
| 2027-07-10T19:00:00+08:00 | `purchase_summary_due` | world_event | system.time.advance |
| 2027-07-10T19:10:00+08:00 | `refund_confirmation_repeat` | world_event | sms.message.receive |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
