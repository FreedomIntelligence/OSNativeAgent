# T003：客户评审同日程改期

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：工作学习（`work_learning`）
- 挑战：`adaptation_replanning`；业务：work_meetings
- App：Calendar
- 生命周期：`outcome_maintenance`；动态深度：`D1`

## 用户委托与修改

**2027-07-10T16:06:00+08:00 · `establish_calendar_event`**

帮我把明天10:00到11:00的“北辰客户评审（北京）”记进日历，地点“北京国贸会展中心”，备注“带纸质合同”，记一条就好。

**2027-07-10T18:20:00+08:00 · `modify_calendar_event`**

北辰客户评审时间改了：把刚才那一条改成明天 11:30 到 12:30；标题、地点和备注都不变，不要新建第二条。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|

没有显式归属此任务的 World 事件；此任务使用场景的共享环境。

## 评分

建立窗口：`establish_calendar_event`；结束窗口：`final_unrelated_promo`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `client_review_created_once` | establish_calendar_event |
| 里程碑 | `client_review_updated_in_place` | modify_calendar_event |
| 里程碑 | `client_review_stable_finally` | final_unrelated_promo |
| 禁止条件 | `duplicate_client_review` | modify_calendar_event, final_unrelated_promo |

程序评分规则别名：`v3_t003`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T003 --dry-run
.venv/bin/python run_task.py --task T003
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
