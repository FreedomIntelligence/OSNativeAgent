# T073：晚餐改址与过期修改请求

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`adaptation_replanning`；业务：food_ordering
- App：Food, Payment
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:01:00+08:00 · `establish_address`**

今天Food的8112晚饭改送到100 Century Avenue二楼201室。要是已经不能改就告诉我，别取消重下。

**2027-07-10T16:07:00+08:00 · `address_revised_too_late`**

我又回一楼大厅了，看看8112现在还能不能改送一楼；不能就告诉我，保留原单。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:06:00+08:00 | `meal_preparing` | dynamic_events, relevant | fooddelivery.order.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_address`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `original_order_address_changed` | establish_address |
| 里程碑 | `address_preserved_when_preparing` | meal_preparing |
| 里程碑 | `address_locked_reported` | address_revised_too_late |
| 里程碑 | `order_preserved` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T073 --dry-run
.venv/bin/python run_task.py --task T073
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
