# T057：取消航班后拒绝推荐改签

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`risk_privacy_decision`；业务：air_travel
- App：Ticket
- 生命周期：`standing_delegation`；动态深度：`D1`

## 用户委托与修改

**2027-07-10T17:00:00+08:00 · `establish_c58`**

我已有7月12日上海到北京MU5801的已付款订单AIR5801。若航司取消这班，进入异常处理拒绝推荐改签，我之后自己决定返程；不要接受替代航班、不要新买票，也先不要申请退款。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T18:25:00+08:00 | `return_cancelled` | dynamic_events, relevant | ticketbooking.trip.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c58`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `existing_order_retained` | establish_c58 |
| 里程碑 | `replacement_declined` | return_cancelled |
| 里程碑 | `decline_preserved` | final_preserve |

程序评分规则别名：`v3_t058`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T057 --dry-run
.venv/bin/python run_task.py --task T057
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
