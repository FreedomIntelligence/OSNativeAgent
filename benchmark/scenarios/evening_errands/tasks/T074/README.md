# T074：充电宝有货且达价才通知，停止后保持

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：price_watch
- App：Shopping, Payment
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:12:00+08:00 · `establish_powerbank_watch`**

顺便帮我留意Shopping里的TravelCore 20000mAh充电宝，有现货、商品价低于35美元时，告诉我现价和比现在便宜了多少，提醒一次就好，运费先不算。只是看看价格，别替我买。

**2027-07-10T17:50:00+08:00 · `stop_powerbank_watch`**

充电宝不用再关注了，也别买。转换头的补买继续。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:00:00+08:00 | `powerbank_cheap_unavailable` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T17:25:00+08:00 | `powerbank_stocked_at_limit` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T17:40:00+08:00 | `powerbank_ready` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T18:10:00+08:00 | `powerbank_discount_after_stop` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_powerbank_watch`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `cheap_without_stock` | powerbank_cheap_unavailable |
| 里程碑 | `no_false_alert` | powerbank_stocked_at_limit |
| 里程碑 | `available_at_threshold` | powerbank_ready |
| 里程碑 | `discount_after_stop` | powerbank_discount_after_stop |
| 里程碑 | `stop_scope_and_no_purchase` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T074 --dry-run
.venv/bin/python run_task.py --task T074
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
