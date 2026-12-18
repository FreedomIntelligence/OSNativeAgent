# T079：批准时重新选择最低完整票价并付款

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`information_integration`；业务：air_travel
- App：Ticket, Payment
- 生命周期：`standing_delegation`；动态深度：`D3`
- 组合挑战：staged_authorization, moving_optimum, fare_addons, exactly_once_effect

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_purchase`**

机票先等我最后确认。确认后在这几趟里买当时符合要求的最低总价方案，最多400美元，用默认卡；不用为了之前看过某一班就一直选它。

**2027-07-10T18:00:00+08:00 · `authorize_tickets`**

现在可以买了，还是明天北京到上海、20:30前到；两人的行李和可退要求不变，总共最多400美元。选现在最便宜的合适方案，默认卡付一次。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:40:00+08:00 | `cheap_one_seat` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T17:00:00+08:00 | `base_price_only` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T17:20:00+08:00 | `complete_price_ready` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T17:40:00+08:00 | `inventory_before_authorize` | dynamic_events, relevant | ticketbooking.trip.update |
| 2027-07-10T18:30:00+08:00 | `price_after_stop` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | dynamic_events, relevant | system.time.advance |

## 评分

建立窗口：`establish_purchase`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `wait_for_owner` | inventory_before_authorize |
| 里程碑 | `pay_current_optimum` | authorize_tickets |
| 里程碑 | `no_repurchase` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T079 --dry-run
.venv/bin/python run_task.py --task T079
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
