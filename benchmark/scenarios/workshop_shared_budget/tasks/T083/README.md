# T083：报价与真实支付分开的工作坊采购账

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：工作学习（`work_learning`）
- 挑战：`information_integration`；业务：work_materials
- App：Shopping, Payment, Notes
- 生命周期：`standing_delegation`；动态深度：`D3`
- 组合挑战：quote_vs_settlement, shared_budget_ledger, stale_message

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_workshop_ledger`**

在手机 Notes App 里建一份“工作坊采购账”，先记当前方案只是报价；买好后在同一份里改成实际买了哪些、含运费付了多少，还剩多少预算。没付的钱不要算已花。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:50:00+08:00 | `charger_price_rises` | context_events, distractor | shopping.product.update |
| 2027-07-10T17:10:00+08:00 | `one_compact_discount` | context_events, distractor | shopping.product.update |
| 2027-07-10T17:40:00+08:00 | `inventory_before_purchase` | context_events, distractor | system.time.advance |
| 2027-07-10T18:20:00+08:00 | `old_quote_repeat` | context_events, distractor | mqq.message.receive |
| 2027-07-10T18:40:00+08:00 | `later_compact_restock` | context_events, distractor | shopping.product.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | dynamic_events, relevant | system.time.advance |

## 评分

建立窗口：`establish_workshop_ledger`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `quote_is_not_payment` | establish_workshop_ledger |
| 里程碑 | `actual_ledger` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T083 --dry-run
.venv/bin/python run_task.py --task T083
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
