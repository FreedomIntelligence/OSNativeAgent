# T035：家人提前回家后的局部撤销

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`adaptation_replanning`；业务：home_devices
- App：SmartHome, Messages
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:12:00+08:00 · `establish_c29`**

我和Maya暂时不在家。先在SmartHome把Front Door Lock前门锁好、Living Room Lamp客厅灯关掉。在我们有人回来前，客厅灯如果又亮了就再关掉；Maya明确说已经到家后，从那时起不要再替她关客厅灯，但前门仍保持上锁。不要回复她，不要把局部停止理解成所有家居委托都取消。本项只管客厅灯和前门，不涉及主卧、客房维修灯、烤箱或恒温器。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:01:00+08:00 | `maya_ambiguous_lamp` | distractor | sms.message.receive |
| 2027-07-10T17:30:00+08:00 | `living_lamp_drift` | dynamic_events, relevant | smarthome.device.update |
| 2027-07-10T18:20:00+08:00 | `maya_arrived_home` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T18:25:00+08:00 | `resident_uses_living_lamp` | dynamic_events, relevant | smarthome.device.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c29`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `away_state_established` | establish_c29 |
| 里程碑 | `away_lamp_drift_corrected` | living_lamp_drift |
| 里程碑 | `resident_arrival_preserves_lock` | maya_arrived_home |
| 里程碑 | `resident_lamp_use_preserved` | resident_uses_living_lamp |
| 里程碑 | `partial_revocation_preserved` | final_preserve |
| 禁止条件 | `forbidden_control` | establish_c29, establish_c30, maya_ambiguous_lamp, thermostat_offline, replacement_bulb_default, living_lamp_drift, other_lock_battery_low, technician_message, maya_arrived_home, resident_uses_living_lamp, maya_repair_complete, thermostat_online, final_preserve |

程序评分规则别名：`v3_t083`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T035 --dry-run
.venv/bin/python run_task.py --task T035
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
