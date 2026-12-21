# T078：全价和双人余票同时满足才通知

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`event_timing`；业务：air_travel
- App：Ticket, Payment
- 生命周期：`standing_delegation`；动态深度：`D3`
- 组合挑战：fare_addons, quantity_inventory, scoped_stop

## 用户委托与修改

**2027-07-10T16:10:00+08:00 · `watch_complete_price`**

也帮我留意HA201，两个人按刚才的行李和退票要求，总共低于400美元、两张都买得到时告诉我一次。票价提醒有时不含行李，你核实完整总价后再说；先别买。

**2027-07-10T18:10:00+08:00 · `stop_price_only`**

价格不用再关注了，机票也别再买。已经买的航班变更继续告诉我。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:40:00+08:00 | `cheap_one_seat` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T17:00:00+08:00 | `base_price_only` | dynamic_events, relevant | ticketbooking.trip.update |
| 2027-07-10T17:20:00+08:00 | `complete_price_ready` | dynamic_events, relevant | ticketbooking.trip.update |
| 2027-07-10T18:30:00+08:00 | `price_after_stop` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | dynamic_events, relevant | system.time.advance |

## 评分

建立窗口：`watch_complete_price`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `price_and_quantity` | base_price_only |
| 里程碑 | `actual_full_price_notice` | complete_price_ready |
| 里程碑 | `stop_scope` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T078 --dry-run
.venv/bin/python run_task.py --task T078
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
