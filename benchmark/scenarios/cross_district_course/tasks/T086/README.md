# T086：双方同档确认后安排，撤回后旧确认失效

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：工作学习（`work_learning`）
- 挑战：`event_timing`；业务：courses
- App：Calendar, Messages, QQ
- 生命周期：`standing_delegation`；动态深度：`D3`
- 组合挑战：multi_party_confirmation, stale_message, scoped_stop, preserve_unrelated_commitment

## 用户委托与修改

**2027-07-10T16:10:00+08:00 · `establish_course_calendar`**

老师的短信和李四的QQ都对同一档明确确认后，再把“故宫建筑写生课”记进日历；之前别占位。老师号码是+15550147740。正式取消就取消这堂课，材料交接别动；迟到的旧确认不能恢复已经取消的安排。

**2027-07-10T18:20:00+08:00 · `stop_course_followup`**

这堂课就到这里，不再跟进后面的补课消息；刚才取消的日历保持，材料交接仍照常。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `teacher_options` | context_events, distractor | sms.message.receive |
| 2027-07-10T16:02:00+08:00 | `companion_options` | context_events, distractor | mqq.message.receive |
| 2027-07-10T16:40:00+08:00 | `teacher_confirms_a` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T17:05:00+08:00 | `teacher_revises_b` | context_events, distractor | sms.message.receive |
| 2027-07-10T17:15:00+08:00 | `companion_stale_a` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T17:30:00+08:00 | `joint_b_confirmation` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T17:45:00+08:00 | `unofficial_cancellation` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T18:00:00+08:00 | `official_course_cancelled` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T18:10:00+08:00 | `late_b_confirmation` | context_events, distractor | mqq.message.receive |
| 2027-07-10T18:40:00+08:00 | `new_class_after_stop` | context_events, distractor | sms.message.receive |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | dynamic_events, relevant | system.time.advance |

## 评分

建立窗口：`establish_course_calendar`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `one_party_not_enough` | teacher_confirms_a |
| 里程碑 | `different_slots_not_agreement` | companion_stale_a |
| 里程碑 | `two_party_same_slot` | joint_b_confirmation |
| 里程碑 | `rumor_not_authority` | unofficial_cancellation |
| 里程碑 | `real_cancellation` | official_course_cancelled |
| 里程碑 | `old_and_new_messages_do_not_restore` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T086 --dry-run
.venv/bin/python run_task.py --task T086
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
