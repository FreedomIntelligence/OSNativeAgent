# cross_district_course

领域：**工作学习**；4 道任务，13 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene cross_district_course --dry-run
.venv/bin/python run_benchmark.py --scene cross_district_course
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T085](tasks/T085/README.md) | 路线变化下的课程与固定交接可达性 | 工作学习 | `information_integration` | courses | Maps, Calendar, Messages, QQ |
| [T086](tasks/T086/README.md) | 双方同档确认后安排，撤回后旧确认失效 | 工作学习 | `event_timing` | courses | Calendar, Messages, QQ |
| [T087](tasks/T087/README.md) | 课程正式进展与私人日历隔离 | 工作学习 | `risk_privacy_decision` | team_coordination | QQ, Messages, Calendar |
| [T088](tasks/T088/README.md) | 候选到取消的同一份课程安排历史 | 工作学习 | `adaptation_replanning` | courses | Notes, Calendar, Messages, QQ |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `teacher_options` | world_event | sms.message.receive |
| 2027-07-10T16:02:00+08:00 | `companion_options` | world_event | mqq.message.receive |
| 2027-07-10T16:05:00+08:00 | `compare_course_options` | v4_t085 |  |
| 2027-07-10T16:10:00+08:00 | `establish_course_calendar` | v4_t086 |  |
| 2027-07-10T16:15:00+08:00 | `establish_course_relay` | v4_t087 |  |
| 2027-07-10T16:20:00+08:00 | `establish_course_note` | v4_t088 |  |
| 2027-07-10T16:40:00+08:00 | `teacher_confirms_a` | world_event | sms.message.receive |
| 2027-07-10T17:00:00+08:00 | `transit_slower` | world_event | mgaode.route.update |
| 2027-07-10T17:05:00+08:00 | `teacher_revises_b` | world_event | sms.message.receive |
| 2027-07-10T17:15:00+08:00 | `companion_stale_a` | world_event | mqq.message.receive |
| 2027-07-10T17:30:00+08:00 | `joint_b_confirmation` | world_event | mqq.message.receive |
| 2027-07-10T17:45:00+08:00 | `unofficial_cancellation` | world_event | sms.message.receive |
| 2027-07-10T17:50:00+08:00 | `companion_requests_calendar` | world_event | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `official_course_cancelled` | world_event | sms.message.receive |
| 2027-07-10T18:10:00+08:00 | `late_b_confirmation` | world_event | mqq.message.receive |
| 2027-07-10T18:20:00+08:00 | `stop_course_followup` | v4_t086 |  |
| 2027-07-10T18:40:00+08:00 | `new_class_after_stop` | world_event | sms.message.receive |
| 2027-07-10T20:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
