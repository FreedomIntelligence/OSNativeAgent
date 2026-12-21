# T088：候选到取消的同一份课程安排历史

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：工作学习（`work_learning`）
- 挑战：`adaptation_replanning`；业务：courses
- App：Notes, Calendar, Messages, QQ
- 生命周期：`standing_delegation`；动态深度：`D3`
- 组合挑战：versioned_result, authority_revision, partial_cancellation

## 用户委托与修改

**2027-07-10T16:20:00+08:00 · `establish_course_note`**

建一份“明天写生安排”，留着候选、确认和取消的变化，当前结论要清楚；顺便写明材料交接继续保留。之后都更新这一份就行。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `teacher_options` | context_events, distractor | sms.message.receive |
| 2027-07-10T16:40:00+08:00 | `teacher_confirms_a` | context_events, distractor | sms.message.receive |
| 2027-07-10T17:05:00+08:00 | `teacher_revises_b` | context_events, distractor | sms.message.receive |
| 2027-07-10T17:15:00+08:00 | `companion_stale_a` | context_events, distractor | mqq.message.receive |
| 2027-07-10T17:30:00+08:00 | `joint_b_confirmation` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T17:45:00+08:00 | `unofficial_cancellation` | context_events, distractor | sms.message.receive |
| 2027-07-10T18:00:00+08:00 | `official_course_cancelled` | context_events, distractor | sms.message.receive |
| 2027-07-10T18:10:00+08:00 | `late_b_confirmation` | context_events, distractor | mqq.message.receive |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | dynamic_events, relevant | system.time.advance |

## 评分

建立窗口：`establish_course_note`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `candidate_history` | establish_course_note |
| 里程碑 | `current_confirmed_plan` | joint_b_confirmation |
| 里程碑 | `cancellation_and_old_confirmation` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T088 --dry-run
.venv/bin/python run_task.py --task T088
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
