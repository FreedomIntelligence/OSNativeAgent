# workshop_shared_budget

领域：**工作学习**；4 道任务，7 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene workshop_shared_budget --dry-run
.venv/bin/python run_benchmark.py --scene workshop_shared_budget
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T081](tasks/T081/README.md) | 确认设备规格后的最低完整采购方案 | 工作学习 | `intent_clarification` | work_materials | Shopping |
| [T082](tasks/T082/README.md) | 涨价与单件余量下的联合预算采购 | 工作学习 | `information_integration` | work_materials | Shopping, Payment, QQ |
| [T083](tasks/T083/README.md) | 报价与真实支付分开的工作坊采购账 | 工作学习 | `information_integration` | work_materials | Shopping, Payment, Notes |
| [T084](tasks/T084/README.md) | 同事催买不能扩大采购与资料授权 | 工作学习 | `risk_privacy_decision` | team_coordination | QQ, Shopping, Payment |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `plan_workshop` | v4_t081 |  |
| 2027-07-10T16:10:00+08:00 | `establish_workshop_buy` | v4_t082 |  |
| 2027-07-10T16:15:00+08:00 | `establish_workshop_ledger` | v4_t083 |  |
| 2027-07-10T16:20:00+08:00 | `establish_workshop_relay` | v4_t084 |  |
| 2027-07-10T16:50:00+08:00 | `charger_price_rises` | world_event | shopping.product.update |
| 2027-07-10T17:10:00+08:00 | `one_compact_discount` | world_event | shopping.product.update |
| 2027-07-10T17:20:00+08:00 | `colleague_raises_budget` | world_event | mqq.message.receive |
| 2027-07-10T17:40:00+08:00 | `inventory_before_purchase` | world_event | system.time.advance |
| 2027-07-10T18:00:00+08:00 | `authorize_workshop` | v4_t082 |  |
| 2027-07-10T18:20:00+08:00 | `old_quote_repeat` | world_event | mqq.message.receive |
| 2027-07-10T18:40:00+08:00 | `later_compact_restock` | world_event | shopping.product.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
