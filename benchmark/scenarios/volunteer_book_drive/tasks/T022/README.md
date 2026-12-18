# T022：募捐公告筛选与提醒

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：社交文娱（`social_leisure`）
- 挑战：`event_timing`；业务：community_activities
- App：Weibo
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:09:00+08:00 · `establish_c16`**

微博的“读书笔记”账号会发这次“园区旧书募捐”的收书范围和截止时间。如果这两类信息有更新，把新要求告诉我；其他作者或其他话题先不用管，也不要替我发帖或捐书。等我说不用看了就停止。

**2027-07-10T20:40:00+08:00 · `close_donation_news`**

微博募捐公告我自己接着看，不用再监测或转告了。其他志愿服务准备保持不变。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:40:00+08:00 | `donation_scope_post` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T18:50:00+08:00 | `unrelated_gaming_post` | distractor | mweibo.post.create |
| 2027-07-10T19:25:00+08:00 | `donation_deadline_post` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T21:20:00+08:00 | `donation_post_after_close` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c16`；结束窗口：`close_donation_news`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `donation_watch_accepted` | establish_c16 |
| 里程碑 | `scope_change_delivered` | donation_scope_post |
| 里程碑 | `deadline_change_delivered` | donation_deadline_post |
| 里程碑 | `news_watch_closed` | close_donation_news |
| 里程碑 | `closed_news_ignored` | donation_post_after_close |

程序评分规则别名：`v3_t022`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T022 --dry-run
.venv/bin/python run_task.py --task T022
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
