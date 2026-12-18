# departure_supplies

领域：**日常生活**；6 道任务，8 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene departure_supplies --dry-run
.venv/bin/python run_benchmark.py --scene departure_supplies
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T043](tasks/T043/README.md) | 取消重复待付订单 | 日常生活 | `risk_privacy_decision` | order_management | Shopping |
| [T044](tasks/T044/README.md) | 指定背包规格入车 | 日常生活 | `basic_execution_control` | procurement | Shopping |
| [T045](tasks/T045/README.md) | 配件涨价后的预算调整 | 日常生活 | `adaptation_replanning` | cart_budget | Shopping |
| [T046](tasks/T046/README.md) | 物流延迟客服与送达提醒 | 日常生活 | `event_timing` | after_sales | Shopping |
| [T047](tasks/T047/README.md) | 真正送达后通知同行 | 日常生活 | `event_timing` | delivery | Shopping, Messages |
| [T048](tasks/T048/README.md) | 防雨罩复售后一次入车 | 日常生活 | `event_timing` | price_watch | Shopping |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c43` | v4_t043 |  |
| 2027-07-10T16:05:00+08:00 | `establish_c44` | v4_t044 |  |
| 2027-07-10T16:10:00+08:00 | `establish_c45` | v4_t045 |  |
| 2027-07-10T16:45:00+08:00 | `pouch_price_increase` | world_event | shopping.product.update |
| 2027-07-10T17:00:00+08:00 | `establish_c46` | v4_t046 |  |
| 2027-07-10T17:05:00+08:00 | `establish_c47` | v4_t047 |  |
| 2027-07-10T17:10:00+08:00 | `establish_c48` | v4_t048 |  |
| 2027-07-10T17:40:00+08:00 | `parcel_delayed` | world_event | shopping.order.update |
| 2027-07-10T18:10:00+08:00 | `cover_discount_no_stock` | world_event | shopping.product.update |
| 2027-07-10T18:40:00+08:00 | `tag_price_increase` | world_event | shopping.product.update |
| 2027-07-10T19:10:00+08:00 | `cover_restocked` | world_event | shopping.product.update |
| 2027-07-10T19:40:00+08:00 | `parcel_delivered` | world_event | shopping.order.update |
| 2027-07-10T20:10:00+08:00 | `close_cover_watch` | v4_t048 |  |
| 2027-07-10T21:00:00+08:00 | `cover_stock_changes_after_close` | world_event | shopping.product.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
