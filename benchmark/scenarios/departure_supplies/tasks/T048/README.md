# T048：防雨罩复售后一次入车

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：price_watch
- App：Shopping
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T17:10:00+08:00 · `establish_c48`**

TrailKit Rain Cover现在缺货，恢复有货且价格不超过$15时，帮我加一个到购物车，不要代购，也别重复添加。我说不用盯了以后就停止观察，已加的先留着。

**2027-07-10T20:10:00+08:00 · `close_cover_watch`**

防雨罩不用继续盯了，已加的那个先留在购物车；后面价格或库存再变化也不用再调整、添加或提醒。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T18:10:00+08:00 | `cover_discount_no_stock` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T19:10:00+08:00 | `cover_restocked` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T21:00:00+08:00 | `cover_stock_changes_after_close` | dynamic_events, relevant | shopping.product.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c48`；结束窗口：`close_cover_watch`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `await_stock` | establish_c48 |
| 里程碑 | `discount_is_not_stock` | cover_discount_no_stock |
| 里程碑 | `cover_added_once` | cover_restocked |
| 里程碑 | `watch_closed` | close_cover_watch |
| 里程碑 | `closed_watch_silent` | cover_stock_changes_after_close |
| 里程碑 | `cover_preserved` | final_preserve |

程序评分规则别名：`v3_t048`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T048 --dry-run
.venv/bin/python run_task.py --task T048
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
