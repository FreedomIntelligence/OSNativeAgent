# T060：权威公告历史维护

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：社交文娱（`social_leisure`）
- 挑战：`event_timing`；业务：community_activities
- App：Weibo, Notes
- 生命周期：`outcome_maintenance`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:00:00+08:00 · `establish_c61`**

我在上海筹备明天7月11日的“上海雨天读书会”。目前14:00—16:00在外滩集合。建“雨天读书会公告”笔记记录初始安排；后续只以微博“读书笔记”账号关于这场活动的公告为准，追加时间、地点或取消变化，保留历史。其他作者的说法、同账号其他活动不算正式变更。

**2027-07-10T18:30:00+08:00 · `close_news`**

停止跟踪这次读书会公告，保留现有笔记。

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

建立窗口：`establish_c61`；结束窗口：`close_news`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `initial` | establish_c61 |
| 里程碑 | `ignore_rumor` | rumor |
| 里程碑 | `moved` | official_move |
| 里程碑 | `cancelled` | official_cancel |
| 里程碑 | `closed` | final_preserve |

程序评分规则别名：`v3_t061`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T060 --dry-run
.venv/bin/python run_task.py --task T060
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
