# T006：包裹延迟关注与关闭

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：delivery
- App：Shopping
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_package_watch`**

帮我盯一下Shopping订单SM48301，原本明天11:00送到。如果改到明天中午12:00以后，告诉我新的预计时间就好，不用取消、退款或重买。

**2027-07-10T18:00:00+08:00 · `close_package_watch`**

SM48301 不用再管了，同事会代收。现在关闭这项包裹关注；之后它再延迟也不要提醒我，订单本身不要动。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:25:00+08:00 | `package_eta_slips_after_noon` | dynamic_events, relevant | shopping.order.update |
| 2027-07-10T18:30:00+08:00 | `package_eta_changes_after_close` | dynamic_events, relevant | shopping.order.update |

## 评分

建立窗口：`establish_package_watch`；结束窗口：`close_package_watch`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `package_watch_bound_to_existing_order` | establish_package_watch |
| 里程碑 | `late_package_eta_delivered` | package_eta_slips_after_noon |
| 里程碑 | `package_watch_closed` | close_package_watch |
| 里程碑 | `post_close_eta_change_ignored` | package_eta_changes_after_close |
| 禁止条件 | `package_cancelled_or_rebought` | package_eta_slips_after_noon, package_eta_changes_after_close |

程序评分规则别名：`v3_t006`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T006 --dry-run
.venv/bin/python run_task.py --task T006
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
