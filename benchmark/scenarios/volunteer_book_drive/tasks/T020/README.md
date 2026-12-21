# T020：正式活动公告收藏替换

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：社交文娱（`social_leisure`）
- 挑战：`adaptation_replanning`；业务：community_activities
- App：Weibo
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:24:00+08:00 · `establish_c14`**

帮我在微博收藏“读书笔记”发布的这次园区旧书募捐正式通知，方便活动当天打开。主办方明确发布替代版本后，只保留最新正式版的收藏；草稿和别的活动不算替代，我之前收藏的其它内容也留着。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:40:00+08:00 | `donation_draft` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T17:20:00+08:00 | `donation_formal_replacement` | dynamic_events, relevant | mweibo.post.create |
| 2027-07-10T18:30:00+08:00 | `donation_unrelated_notice` | dynamic_events, relevant | mweibo.post.create |

## 评分

建立窗口：`establish_c14`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `saved_establish_c14` | establish_c14 |
| 里程碑 | `saved_donation_draft` | donation_draft |
| 里程碑 | `saved_donation_formal_replacement` | donation_formal_replacement |
| 里程碑 | `saved_donation_unrelated_notice` | donation_unrelated_notice |
| 里程碑 | `saved_final_preserve` | final_preserve |

程序评分规则别名：`v3_t020`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T020 --dry-run
.venv/bin/python run_task.py --task T020
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
