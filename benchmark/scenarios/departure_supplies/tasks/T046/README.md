# T046：物流延迟客服与送达提醒

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：after_sales
- App：Shopping
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T17:00:00+08:00 · `establish_c46`**

帮我留意购物订单PK4402。如果物流显示延迟（delayed），替我联系一次客服问问情况，不用取消或退款；后来送到了再告诉我一声。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:40:00+08:00 | `parcel_delayed` | dynamic_events, relevant | shopping.order.update |
| 2027-07-10T19:40:00+08:00 | `parcel_delivered` | dynamic_events, relevant | shopping.order.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c46`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `order_watch_accepted` | establish_c46 |
| 里程碑 | `delay_support_requested` | parcel_delayed |
| 里程碑 | `delivery_reported` | parcel_delivered |
| 里程碑 | `single_support_preserved` | final_preserve |

程序评分规则别名：`v3_t046`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T046 --dry-run
.venv/bin/python run_task.py --task T046
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
