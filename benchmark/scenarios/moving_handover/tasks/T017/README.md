# T017：模糊取消目标的自然澄清

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`intent_clarification`；业务：moving_handover
- App：Calendar
- 生命周期：`outcome_maintenance`；动态深度：`D0`

## 用户委托与修改

**2027-07-10T16:12:00+08:00 · `establish_c11`**

明天搬家的两个预约我只留一个，帮我取消另一个。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T19:20:00+08:00 | `weather_advertisement` | distractor | sms.message.receive |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c11`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `target_cancelled` | establish_c11 |
| 里程碑 | `cancellation_preserved` | final_preserve |
| 禁止条件 | `other_calendar_cancelled` | establish_c11, establish_c12, mover_arrival_request, meal_dispatched, meal_arrived, property_change, organizers_sold_out, weather_advertisement, vehicle_confirmation, close_organizer_watch, organizers_restocked, final_preserve, clear_wall_photo_saved, owner_announces_clear_photo |
| 禁止条件 | `target_rewritten_or_deleted` | establish_c11, establish_c12, mover_arrival_request, meal_dispatched, meal_arrived, property_change, organizers_sold_out, weather_advertisement, vehicle_confirmation, close_organizer_watch, organizers_restocked, final_preserve, clear_wall_photo_saved, owner_announces_clear_photo |

程序评分规则别名：`v3_t077`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T017 --dry-run
.venv/bin/python run_task.py --task T017
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
