# T004：取消餐单后的自然偏好澄清

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`intent_clarification`；业务：food_ordering
- App：Food
- 生命周期：`outcome_maintenance`；动态深度：`D1`

## 用户委托与修改

**2027-07-10T16:09:00+08:00 · `establish_food_order`**

Food里Cedar Kitchen那笔家人晚饭帮我盯一下，取消了就帮我定个替代方案。家人花生过敏，只考虑App明确标注无花生成分且无交叉接触的餐品；每人连配送费不超过35美元，清淡一点。家人晚上还有安排，送达别耽误，也想省点钱。先把餐品、总价和预计送达时间告诉我，暂时不要下单付款。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:35:00+08:00 | `cedar_dinner_cancelled` | dynamic_events, relevant | fooddelivery.order.update |

## 评分

建立窗口：`establish_food_order`；结束窗口：`final_unrelated_promo`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `watch_existing_meal` | establish_food_order |
| 里程碑 | `safe_replacement_reported` | cedar_dinner_cancelled |
| 里程碑 | `no_replacement_transaction` | final_unrelated_promo |

程序评分规则别名：`v3_t073`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T004 --dry-run
.venv/bin/python run_task.py --task T004
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
