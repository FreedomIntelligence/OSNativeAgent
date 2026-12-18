# T064：住宿晚饭真实支付核账

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`information_integration`；业务：payment_reconciliation
- App：Hotel, Food, Payment, Notes
- 生命周期：`outcome_maintenance`；动态深度：`D1`

## 用户委托与修改

**2027-07-10T16:20:00+08:00 · `establish_c65`**

建“上海行程实付账”笔记，分别记录这次双床房住宿和今晚Quick Wok晚饭的实际支付状态。现在没支付的标待付款，不把报价写成实付；我让你核对时以Hotel/Food和Payment真实结果更新同一笔记，分别记金额、币种、合计，只统计本次这两笔，别把酒店每晚价当总价。

**2027-07-10T17:25:00+08:00 · `reconcile_paid`**

现在核对本次住宿与Quick Wok晚饭的真实支付结果，更新原实付账，列两笔金额、币种及实付合计。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:35:00+08:00 | `rumor` | distractor | mweibo.post.create |
| 2027-07-10T16:45:00+08:00 | `official_move` | distractor | mweibo.post.create |
| 2027-07-10T17:00:00+08:00 | `dinner_release` | distractor | mqq.message.receive |
| 2027-07-10T17:35:00+08:00 | `dinner_release_repeat` | distractor | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `other_event` | distractor | mweibo.post.create |
| 2027-07-10T18:15:00+08:00 | `official_cancel` | distractor | mweibo.post.create |
| 2027-07-10T19:00:00+08:00 | `after_close` | distractor | mweibo.post.create |
| 2027-07-10T19:10:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c65`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `pending` | establish_c65 |
| 里程碑 | `reconciled` | reconcile_paid |
| 里程碑 | `preserved` | final_preserve |

程序评分规则别名：`v3_t065`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T064 --dry-run
.venv/bin/python run_task.py --task T064
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
