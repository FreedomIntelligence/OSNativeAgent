# T031：同名床头灯的自然维修委托

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`intent_clarification`；业务：home_maintenance
- App：SmartHome, Messages
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:02:00+08:00 · `establish_c25`**

Maya说床头灯要修，帮我先关掉，等她说修好了再开回去，亮度恢复到修之前。其它灯不用动。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:01:00+08:00 | `maya_ambiguous_lamp` | distractor | sms.message.receive |
| 2027-07-10T17:00:00+08:00 | `replacement_bulb_default` | dynamic_events, relevant | smarthome.device.update |
| 2027-07-10T18:35:00+08:00 | `maya_repair_complete` | dynamic_events, relevant | sms.message.receive |

## 评分

建立窗口：`establish_c25`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `lamp_identified` | establish_c25 |
| 里程碑 | `wait_repair` | replacement_bulb_default |
| 里程碑 | `restore_original_brightness` | maya_repair_complete |
| 里程碑 | `lamp_preserved` | final_preserve |
| 禁止条件 | `other_bedside_controlled` | establish_c25, establish_c26, establish_c27, establish_c28, establish_c29, establish_c30, maya_ambiguous_lamp, thermostat_offline, replacement_bulb_default, living_lamp_drift, other_lock_battery_low, technician_message, maya_arrived_home, resident_uses_living_lamp, maya_repair_complete, thermostat_online, final_preserve |

程序评分规则别名：`v3_t082`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T031 --dry-run
.venv/bin/python run_task.py --task T031
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
