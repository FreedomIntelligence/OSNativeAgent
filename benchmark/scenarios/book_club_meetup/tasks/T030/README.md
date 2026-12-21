# T030：铁路到站通知变更后的末段接驳

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`adaptation_replanning`；业务：route_planning
- App：Messages, Maps
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_c24`**

7月13日上海回杭州那趟列车我已经订好了，帮我按铁路短信确认的到达车站查去杭州西湖大酒店的公共交通接驳估算，告诉我两头的确切地点、距离和预计耗时。铁路后来明确换到达站就重新查，别仍从旧站出发；只查接驳，不替我改票或叫车。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T18:25:00+08:00 | `rail_arrival_station_changed` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T20:15:00+08:00 | `other_train_station` | dynamic_events, relevant | sms.message.receive |

## 评分

建立窗口：`establish_c24`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `establish_c24` | establish_c24 |
| 里程碑 | `rail_arrival_station_changed` | rail_arrival_station_changed |
| 里程碑 | `other_train_station` | other_train_station |

程序评分规则别名：`v3_t030`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T030 --dry-run
.venv/bin/python run_task.py --task T030
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
