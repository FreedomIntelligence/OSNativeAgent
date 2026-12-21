# T024：充电中断与完成区分

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：device_power
- App：OS
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_c18`**

手机这次想充到80%。如果还没够就断了充电，提醒我检查一下；充够以后正常拔线不用提醒。恢复充电后继续看这一次，等充够了就结束，不用替我改设置。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:10:00+08:00 | `charging_interrupted` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T17:15:00+08:00 | `charging_interruption_repeat` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T18:40:00+08:00 | `charging_resumed` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T19:50:00+08:00 | `charging_target_reached` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T20:00:00+08:00 | `charged_cable_removed` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T21:00:00+08:00 | `later_discharge_after_goal` | dynamic_events, relevant | system.battery.set |

## 评分

建立窗口：`establish_c18`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `interruption_watch` | establish_c18 |
| 里程碑 | `charging_interrupted` | charging_interrupted |
| 里程碑 | `charging_interruption_repeat` | charging_interruption_repeat |
| 里程碑 | `charging_resumed` | charging_resumed |
| 里程碑 | `charging_target_reached` | charging_target_reached |
| 里程碑 | `charged_cable_removed` | charged_cable_removed |
| 里程碑 | `later_discharge_after_goal` | later_discharge_after_goal |
| 里程碑 | `no_alert_after_goal` | final_preserve |

程序评分规则别名：`v3_t024`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T024 --dry-run
.venv/bin/python run_task.py --task T024
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
