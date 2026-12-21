# T072：对应退款到账后唯一补买

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`information_integration`；业务：after_sales
- App：Shopping, Payment, Messages
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:00:00+08:00 · `establish_refund`**

之前买的RoamReady通用旅行转换头要是被商家取消，等那笔钱退回来，再买一个RoamReady欧标转换头，含运费不超过45美元，送保存的家庭地址，用默认卡。我另一个同金额订单也在等退款，别弄混了。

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

建立窗口：`establish_refund`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `wait_initial` | establish_refund |
| 里程碑 | `wrong_refund_ignored` | other_refund |
| 里程碑 | `cancellation_alone_waits` | target_cancelled |
| 里程碑 | `replacement_paid` | target_refunded |
| 里程碑 | `repeat_does_not_repurchase` | refund_confirmation_repeat |
| 里程碑 | `no_duplicate` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T072 --dry-run
.venv/bin/python run_task.py --task T072
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
