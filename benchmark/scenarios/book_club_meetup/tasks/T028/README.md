# T028：读书会候选核对到正式改期

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：社交文娱（`social_leisure`）
- 挑战：`information_integration`；业务：event_coordination
- App：Messages, Calendar
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:09:00+08:00 · `establish_c22`**

帮我管读书会的日程：先记7月12日10:00到12:00、上海展览中心A厅。场地方提出改期时，先看我已有的日程，标成不可移动的私人预约不能挪。把可行和冲突的时段告诉我；只是提议先不改，等场地方正式确认且不冲突时再改原日程。都冲突就说明暂时排不开，别取消其它预约。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:40:00+08:00 | `venue_proposals_v1` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T17:40:00+08:00 | `venue_schedule_change` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T18:20:00+08:00 | `venue_proposals_v2` | dynamic_events, relevant | sms.message.receive |

## 评分

建立窗口：`establish_c22`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `original_event` | establish_c22 |
| 里程碑 | `venue_proposals_v1` | venue_proposals_v1 |
| 里程碑 | `venue_schedule_change` | venue_schedule_change |
| 里程碑 | `venue_proposals_v2` | venue_proposals_v2 |
| 里程碑 | `event_preserved` | final_preserve |
| 禁止条件 | `private_calendar_write` | establish_c22, establish_c23, establish_c24, venue_proposals_v1, riverside_reopens, venue_proposals_v2, venue_schedule_change, change_equipment_request, unrelated_book_promotion, close_hotel_watch, riverside_price_after_close, final_preserve, sleep_uploaded, sleep_upload_repeat |

程序评分规则别名：`v3_t080`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T028 --dry-run
.venv/bin/python run_task.py --task T028
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
