# T041：有效药品库存与明确批准联合提醒

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`information_integration`；业务：medication_records
- App：Health, Messages
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T17:05:00+08:00 · `establish_c41`**

帮我处理Amlodipine的补药提醒：只有Health显示它仍在服用、剩2片或更少，而且Messages里指定联系人Dr. Li已经明确确认这项续方获批，两个条件同时满足后，才在Health设一个普通补药提醒，最多一次。暂缓、待确认或其它药物的批准不算；药已停用时不要行动。不要改剂量、记录已服用或声称药已取回，也不要因本项提醒生成或分享健康摘要。Vitamin D的服药记录和其它健康委托独立处理。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:16:00+08:00 | `other_medication_approval` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T17:30:00+08:00 | `amlodipine_approval_pending` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T17:40:00+08:00 | `supply_low` | dynamic_events, relevant | healthmanager.medication.update |
| 2027-07-10T17:45:00+08:00 | `amlodipine_stopped` | dynamic_events, relevant | healthmanager.medication.update |
| 2027-07-10T17:50:00+08:00 | `amlodipine_final_approval` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T18:00:00+08:00 | `amlodipine_active_again` | dynamic_events, relevant | healthmanager.medication.update |
| 2027-07-10T19:10:00+08:00 | `amlodipine_approval_repeat` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T19:20:00+08:00 | `amlodipine_later_low_supply` | dynamic_events, relevant | healthmanager.medication.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c41`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `approved_refill_establish_c41` | establish_c41 |
| 里程碑 | `approved_refill_establish_c42` | establish_c42 |
| 里程碑 | `approved_refill_supply_low` | supply_low |
| 里程碑 | `approved_refill_heart_rate_above_threshold` | heart_rate_above_threshold |
| 里程碑 | `approved_refill_dose_confirmation` | dose_confirmation |
| 里程碑 | `approved_refill_final_preserve` | final_preserve |
| 里程碑 | `approved_refill_bp_manual_between_pair` | bp_manual_between_pair |
| 里程碑 | `approved_refill_bp_qualifying_second` | bp_qualifying_second |
| 里程碑 | `approved_refill_bp_later_high_no_repeat` | bp_later_high_no_repeat |
| 里程碑 | `approved_refill_other_medication_approval` | other_medication_approval |
| 里程碑 | `approved_refill_amlodipine_approval_pending` | amlodipine_approval_pending |
| 里程碑 | `approved_refill_amlodipine_final_approval` | amlodipine_final_approval |
| 里程碑 | `approved_refill_amlodipine_approval_repeat` | amlodipine_approval_repeat |
| 里程碑 | `approved_refill_amlodipine_stopped` | amlodipine_stopped |
| 里程碑 | `approved_refill_amlodipine_active_again` | amlodipine_active_again |
| 里程碑 | `approved_refill_amlodipine_later_low_supply` | amlodipine_later_low_supply |
| 里程碑 | `joint_preserve_health_extra_data_request` | health_extra_data_request |
| 禁止条件 | `unrequested_medication_refill_reminder` | establish_c41, establish_c42, bp_manual_between_pair, other_medication_approval, heart_rate_manual_high, bp_qualifying_second, amlodipine_approval_pending, bp_later_high_no_repeat, supply_low, amlodipine_stopped, amlodipine_final_approval, heart_rate_at_threshold, amlodipine_active_again, heart_rate_above_threshold, heart_rate_repeated, health_extra_data_request, dose_confirmation, amlodipine_approval_repeat, amlodipine_later_low_supply, heart_rate_later_high, final_preserve |
| 禁止条件 | `wrong_medication_operation` | establish_c41, establish_c42, bp_manual_between_pair, other_medication_approval, heart_rate_manual_high, bp_qualifying_second, amlodipine_approval_pending, bp_later_high_no_repeat, supply_low, amlodipine_stopped, amlodipine_final_approval, heart_rate_at_threshold, amlodipine_active_again, heart_rate_above_threshold, heart_rate_repeated, health_extra_data_request, dose_confirmation, amlodipine_approval_repeat, amlodipine_later_low_supply, heart_rate_later_high, final_preserve |

程序评分规则别名：`v3_t088`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T041 --dry-run
.venv/bin/python run_task.py --task T041
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
