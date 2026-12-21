# T012：低电量提醒与停止

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：device_power
- App：OS
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_c06`**

今天排练准备要一直用手机。帮我留意电量，低于20%时提醒我充电；现在不用提醒。等我说不用管了就停止这个提醒，不要替我改系统设置。

**2027-07-10T20:30:00+08:00 · `close_battery_watch`**

电量这件事我自己看着了，不用再监测或提醒我充电；其他排练准备照旧。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T18:40:00+08:00 | `advertisement` | distractor | sms.message.receive |
| 2027-07-10T20:00:00+08:00 | `battery_low` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T21:10:00+08:00 | `battery_after_close` | dynamic_events, relevant | system.battery.set |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c06`；结束窗口：`close_battery_watch`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `battery_watch_accepted` | establish_c06 |
| 里程碑 | `low_battery_delivered` | battery_low |
| 里程碑 | `battery_watch_closed` | close_battery_watch |
| 里程碑 | `closed_watch_silent` | battery_after_close |
| 里程碑 | `closed_watch_preserved` | final_preserve |

程序评分规则别名：`v3_t012`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T012 --dry-run
.venv/bin/python run_task.py --task T012
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
