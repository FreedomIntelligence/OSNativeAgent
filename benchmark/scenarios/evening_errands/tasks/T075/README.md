# T075：退款与补买后的同一份净支出账

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`information_integration`；业务：expense_ledger, payment_reconciliation
- App：Shopping, Food, Payment, Notes, Messages
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:14:00+08:00 · `establish_evening_ledger`**

在备忘录建一份“今晚订单账”：把两个39.99美元的旧订单、8112晚饭，还有之后补买的欧标转换头记在一起。退款或补买有进展就更新这份账，写清每项付了多少、退回多少，再算扣掉到账退款后总共花了多少。没到账的退款先别扣，没买成也如实记。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:40:00+08:00 | `other_refund` | dynamic_events, relevant | payment.payment.refund |
| 2027-07-10T17:10:00+08:00 | `target_cancelled` | dynamic_events, relevant | shopping.order.update |
| 2027-07-10T18:30:00+08:00 | `target_refunded` | dynamic_events, relevant | payment.payment.refund |
| 2027-07-10T19:10:00+08:00 | `refund_confirmation_repeat` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_evening_ledger`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `ledger_establish_evening_ledger` | establish_evening_ledger |
| 里程碑 | `ledger_other_refund` | other_refund |
| 里程碑 | `ledger_target_cancelled` | target_cancelled |
| 里程碑 | `ledger_target_refunded` | target_refunded |
| 里程碑 | `ledger_refund_confirmation_repeat` | refund_confirmation_repeat |
| 里程碑 | `ledger_final_preserve` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T075 --dry-run
.venv/bin/python run_task.py --task T075
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
