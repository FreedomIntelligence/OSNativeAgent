# T059：双人余票变化重选

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`information_integration`；业务：rail_travel
- App：Ticket, Notes
- 生命周期：`outcome_maintenance`；动态深度：`D1`

## 用户委托与修改

**2027-07-10T17:05:00+08:00 · `establish_c60`**

我们两个人7月13日上海去杭州，查上午9:30前到的火车，要有至少两张余票、每人不超过$60，符合条件里选最便宜的。把车次、单价、两人总价写入“杭州双人车票备选”笔记，先不买票；今晚19:10我决定备选行程前，请再查一次余票；如果有更便宜且够两人的，追加新方案，不删旧方案。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T19:00:00+08:00 | `cheaper_train_seats_released` | context_events, distractor | ticketbooking.trip.update |
| 2027-07-10T19:10:00+08:00 | `review_train_options` | dynamic_events, relevant | system.time.advance |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c60`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `enough_seats_for_two` | establish_c60 |
| 里程碑 | `cheaper_pair_found` | review_train_options |
| 里程碑 | `pair_options_preserved` | final_preserve |

程序评分规则别名：`v3_t060`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T059 --dry-run
.venv/bin/python run_task.py --task T059
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
