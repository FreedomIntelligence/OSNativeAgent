# T045：配件涨价后的预算调整

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`adaptation_replanning`；业务：cart_budget
- App：Shopping
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:10:00+08:00 · `establish_c45`**

小配件先加两个TrailKit Packing Pouch和一个TrailKit Luggage Tag，三件合计不能超过$15。之后价格变动也要维持这个上限：先把收纳袋减到一个，仍超预算才移除挂牌，至少保留一个收纳袋。这项预算只算这两种小配件，不含背包和防雨罩；不要下单。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:45:00+08:00 | `pouch_price_increase` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T18:40:00+08:00 | `tag_price_increase` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c45`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `accessories_added` | establish_c45 |
| 里程碑 | `quantity_reduced` | pouch_price_increase |
| 里程碑 | `optional_item_removed` | tag_price_increase |
| 里程碑 | `budget_preserved` | final_preserve |

程序评分规则别名：`v3_t045`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T045 --dry-run
.venv/bin/python run_task.py --task T045
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
