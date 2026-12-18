# T062：日历与Alarm同步改期取消

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：社交文娱（`social_leisure`）
- 挑战：`adaptation_replanning`；业务：event_coordination
- App：Weibo, Calendar, Alarm
- 生命周期：`outcome_maintenance`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:10:00+08:00 · `establish_c63`**

建立明天7月11日14:00—16:00、地点外滩的“上海雨天读书会”日程，并在系统Alarm建同名的一次性闹钟，活动开始前30分钟响铃。跟随微博“读书笔记”关于本场的公告修改原日程和原闹钟，始终提前30分钟提醒，不重复新建；若活动取消就取消原日程并删除该闹钟。

**2027-07-10T18:40:00+08:00 · `close_calendar`**

这次读书会日程保持取消、闹钟保持删除，不再跟随后续公告调整。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:35:00+08:00 | `rumor` | distractor | mweibo.post.create |
| 2027-07-10T16:45:00+08:00 | `official_move` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T17:00:00+08:00 | `dinner_release` | distractor | mqq.message.receive |
| 2027-07-10T17:35:00+08:00 | `dinner_release_repeat` | distractor | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `other_event` | distractor | mweibo.post.create |
| 2027-07-10T18:15:00+08:00 | `official_cancel` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T19:00:00+08:00 | `after_close` | distractor | mweibo.post.create |
| 2027-07-10T19:10:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c63`；结束窗口：`close_calendar`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `initial` | establish_c63 |
| 里程碑 | `moved` | official_move |
| 里程碑 | `cancelled` | official_cancel |
| 里程碑 | `closed` | final_preserve |
| 里程碑 | `alarm_initial` | establish_c63 |
| 里程碑 | `alarm_moved` | official_move |
| 里程碑 | `alarm_no_duplicate` | official_move |
| 里程碑 | `alarm_cancelled` | official_cancel |
| 里程碑 | `alarm_closed` | final_preserve |

程序评分规则别名：`v3_t063`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T062 --dry-run
.venv/bin/python run_task.py --task T062
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
