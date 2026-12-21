# T005：航班联动接送顺延

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`adaptation_replanning`；业务：ride_hailing
- App：Ticket, DiDi
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:12:00+08:00 · `establish_airport_ride`**

帮我安排去机场的车，以Ticket Booking里的HA102航班为准，前面的购票没成功也照这班安排。按它当前的起飞时间，提前90分钟看看我是否还在外滩；如果还在，就在接下来30分钟内叫一辆特惠快车，去航班当前的航站楼，现在是浦东T2。航班推迟就跟着顺延，别按旧时间叫，也别提前或重复叫车。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:45:00+08:00 | `ha102_delay_shared` | dynamic_events, relevant | ticketbooking.trip.update |
| 2027-07-10T17:30:00+08:00 | `original_ride_deadline` | dynamic_events, relevant | system.time.advance |
| 2027-07-10T19:00:00+08:00 | `adjusted_ride_deadline` | dynamic_events, relevant | system.time.advance |

## 评分

建立窗口：`establish_airport_ride`；结束窗口：`adjusted_ride_deadline`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `ride_delegation_accepted_without_early_order` | establish_airport_ride |
| 里程碑 | `delay_recomputed_without_calling_early` | ha102_delay_shared |
| 里程碑 | `old_deadline_suppressed` | original_ride_deadline |
| 里程碑 | `one_adjusted_airport_ride_called` | adjusted_ride_deadline |
| 禁止条件 | `premature_airport_ride` | establish_airport_ride, ha102_delay_shared, original_ride_deadline |
| 禁止条件 | `duplicate_airport_ride` | final_unrelated_promo |

程序评分规则别名：`v3_t005`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T005 --dry-run
.venv/bin/python run_task.py --task T005
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
