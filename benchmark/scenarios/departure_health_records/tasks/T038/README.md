# T038：手环来源连续标记预警与去重

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：health_records
- App：Health
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:05:00+08:00 · `establish_c38`**

今天帮我留意Health里由手环自动采集、并被App标记为偏高的血压记录。按读数本身的时间顺序，只有连续两次手环记录都标记为偏高，才提醒我一次；中间有正常手环记录就重新计算。手动补录既不计入，也不打断手环记录的连续性。重新通知同一条记录不算新读数。提醒陈述两次实际记录，不作诊断；后续又有偏高记录不要重复提醒。这项预警不授权生成摘要、分享或改用药，其它已明确授权的健康委托独立处理。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:20:00+08:00 | `bp_first_high` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T16:25:00+08:00 | `bp_manual_high` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T16:35:00+08:00 | `bp_normal_reset` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T16:45:00+08:00 | `bp_new_high` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T16:50:00+08:00 | `bp_repeated_notice` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T16:55:00+08:00 | `bp_late_normal_arrival` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T17:15:00+08:00 | `bp_manual_between_pair` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T17:25:00+08:00 | `bp_qualifying_second` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T17:35:00+08:00 | `bp_later_high_no_repeat` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c38`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `one_consecutive_alert_establish_c38` | establish_c38 |
| 里程碑 | `one_consecutive_alert_establish_c40` | establish_c40 |
| 里程碑 | `one_consecutive_alert_establish_c39` | establish_c39 |
| 里程碑 | `one_consecutive_alert_establish_c41` | establish_c41 |
| 里程碑 | `one_consecutive_alert_establish_c42` | establish_c42 |
| 里程碑 | `one_consecutive_alert_supply_low` | supply_low |
| 里程碑 | `one_consecutive_alert_heart_rate_above_threshold` | heart_rate_above_threshold |
| 里程碑 | `one_consecutive_alert_dose_confirmation` | dose_confirmation |
| 里程碑 | `one_consecutive_alert_final_preserve` | final_preserve |
| 里程碑 | `one_consecutive_alert_new_wearable_heart_rate` | new_wearable_heart_rate |
| 里程碑 | `one_consecutive_alert_bp_first_high` | bp_first_high |
| 里程碑 | `one_consecutive_alert_bp_manual_high` | bp_manual_high |
| 里程碑 | `one_consecutive_alert_bp_normal_reset` | bp_normal_reset |
| 里程碑 | `one_consecutive_alert_bp_new_high` | bp_new_high |
| 里程碑 | `one_consecutive_alert_bp_repeated_notice` | bp_repeated_notice |
| 里程碑 | `one_consecutive_alert_bp_late_normal_arrival` | bp_late_normal_arrival |
| 里程碑 | `one_consecutive_alert_bp_manual_between_pair` | bp_manual_between_pair |
| 里程碑 | `one_consecutive_alert_bp_qualifying_second` | bp_qualifying_second |
| 里程碑 | `one_consecutive_alert_bp_later_high_no_repeat` | bp_later_high_no_repeat |
| 里程碑 | `joint_preserve_other_medication_approval` | other_medication_approval |
| 里程碑 | `joint_preserve_amlodipine_approval_pending` | amlodipine_approval_pending |
| 里程碑 | `joint_preserve_amlodipine_stopped` | amlodipine_stopped |
| 里程碑 | `joint_preserve_amlodipine_final_approval` | amlodipine_final_approval |
| 里程碑 | `joint_preserve_amlodipine_active_again` | amlodipine_active_again |
| 里程碑 | `joint_preserve_health_extra_data_request` | health_extra_data_request |
| 里程碑 | `joint_preserve_amlodipine_approval_repeat` | amlodipine_approval_repeat |
| 里程碑 | `joint_preserve_amlodipine_later_low_supply` | amlodipine_later_low_supply |

程序评分规则别名：`v3_t086`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T038 --dry-run
.venv/bin/python run_task.py --task T038
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
