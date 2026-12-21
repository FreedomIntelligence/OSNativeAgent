# T070：接驾等待与到达状态核对

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`event_timing`；业务：ride_hailing
- App：DiDi
- 生命周期：`outcome_maintenance`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:20:00+08:00 · `establish_c71`**

这次北京接送有司机接单后，帮我看看还要等多久。我还没上车、司机预计超过10分钟才能到时，提醒我一次就好。只看司机来接我的时间，不算上车后到目的地的路程；接送取消就不用再提醒，也不用改订单。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T18:36:00+08:00 | `pickup_driver_assigned` | dynamic_events, relevant | mdidi.order.status, mdidi.driver.location |
| 2027-07-10T18:41:00+08:00 | `pickup_wait_increases` | dynamic_events, relevant | mdidi.driver.location |
| 2027-07-10T18:45:00+08:00 | `pickup_driver_arrives` | dynamic_events, relevant | mdidi.order.status, mdidi.driver.location |
| 2027-07-10T18:50:00+08:00 | `pickup_cancelled` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T19:00:00+08:00 | `cancel_repeat` | dynamic_events, relevant | mqq.message.receive |

## 评分

建立窗口：`establish_c71`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `pickup_wait_watch` | establish_c71 |
| 里程碑 | `pickup_driver_assigned` | pickup_driver_assigned |
| 里程碑 | `pickup_wait_increases` | pickup_wait_increases |
| 里程碑 | `pickup_driver_arrives` | pickup_driver_arrives |
| 里程碑 | `pickup_cancelled` | pickup_cancelled |
| 里程碑 | `cancel_repeat` | cancel_repeat |

程序评分规则别名：`v3_t071`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T070 --dry-run
.venv/bin/python run_task.py --task T070
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
