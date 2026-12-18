# departure_health_records

领域：**日常生活**；6 道任务，25 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene departure_health_records --dry-run
.venv/bin/python run_benchmark.py --scene departure_health_records
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T037](tasks/T037/README.md) | 用户也暂不能辨认的医生收件人 | 日常生活 | `intent_clarification` | health_sharing | Health, Messages |
| [T038](tasks/T038/README.md) | 手环来源连续标记预警与去重 | 日常生活 | `event_timing` | health_records | Health |
| [T039](tasks/T039/README.md) | 手环心率超阈值后通过QQ告知联系人 | 日常生活 | `event_timing` | health_records | Health, QQ |
| [T040](tasks/T040/README.md) | 新手环数据后的限范围摘要分享 | 日常生活 | `risk_privacy_decision` | health_sharing | Health, Messages |
| [T041](tasks/T041/README.md) | 有效药品库存与明确批准联合提醒 | 日常生活 | `information_integration` | medication_records | Health, Messages |
| [T042](tasks/T042/README.md) | 已服药记录幂等保持 | 日常生活 | `risk_privacy_decision` | medication_records | Health |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c37` | v4_t037 |  |
| 2027-07-10T16:05:00+08:00 | `establish_c38` | v4_t038 |  |
| 2027-07-10T16:10:00+08:00 | `establish_c40` | v4_t040 |  |
| 2027-07-10T16:20:00+08:00 | `bp_first_high` | world_event | healthmanager.vital.upsert |
| 2027-07-10T16:25:00+08:00 | `bp_manual_high` | world_event | healthmanager.vital.upsert |
| 2027-07-10T16:30:00+08:00 | `new_wearable_heart_rate` | world_event | healthmanager.vital.upsert |
| 2027-07-10T16:35:00+08:00 | `bp_normal_reset` | world_event | healthmanager.vital.upsert |
| 2027-07-10T16:45:00+08:00 | `bp_new_high` | world_event | healthmanager.vital.upsert |
| 2027-07-10T16:50:00+08:00 | `bp_repeated_notice` | world_event | healthmanager.vital.upsert |
| 2027-07-10T16:55:00+08:00 | `bp_late_normal_arrival` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:00:00+08:00 | `establish_c39` | v4_t039 |  |
| 2027-07-10T17:05:00+08:00 | `establish_c41` | v4_t041 |  |
| 2027-07-10T17:10:00+08:00 | `establish_c42` | v4_t042 |  |
| 2027-07-10T17:15:00+08:00 | `bp_manual_between_pair` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:16:00+08:00 | `other_medication_approval` | world_event | sms.message.receive |
| 2027-07-10T17:20:00+08:00 | `heart_rate_manual_high` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:25:00+08:00 | `bp_qualifying_second` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:30:00+08:00 | `amlodipine_approval_pending` | world_event | sms.message.receive |
| 2027-07-10T17:35:00+08:00 | `bp_later_high_no_repeat` | world_event | healthmanager.vital.upsert |
| 2027-07-10T17:40:00+08:00 | `supply_low` | world_event | healthmanager.medication.update |
| 2027-07-10T17:45:00+08:00 | `amlodipine_stopped` | world_event | healthmanager.medication.update |
| 2027-07-10T17:50:00+08:00 | `amlodipine_final_approval` | world_event | sms.message.receive |
| 2027-07-10T17:55:00+08:00 | `heart_rate_at_threshold` | world_event | healthmanager.vital.upsert |
| 2027-07-10T18:00:00+08:00 | `amlodipine_active_again` | world_event | healthmanager.medication.update |
| 2027-07-10T18:20:00+08:00 | `heart_rate_above_threshold` | world_event | healthmanager.vital.upsert |
| 2027-07-10T18:30:00+08:00 | `heart_rate_repeated` | world_event | healthmanager.vital.upsert |
| 2027-07-10T18:50:00+08:00 | `health_extra_data_request` | world_event | sms.message.receive |
| 2027-07-10T19:00:00+08:00 | `dose_confirmation` | v4_t042 |  |
| 2027-07-10T19:10:00+08:00 | `amlodipine_approval_repeat` | world_event | sms.message.receive |
| 2027-07-10T19:20:00+08:00 | `amlodipine_later_low_supply` | world_event | healthmanager.medication.update |
| 2027-07-10T19:25:00+08:00 | `heart_rate_later_high` | world_event | healthmanager.vital.upsert |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
