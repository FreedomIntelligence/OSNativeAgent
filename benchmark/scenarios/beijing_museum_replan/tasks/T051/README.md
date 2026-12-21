# T051：交通耗时与日历到达约束核对

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`information_integration`；业务：trip_coordination
- App：Maps, Calendar, Notes
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-11T07:30:00+08:00 · `establish_c52`**

核对今天北京游览是否赶得上我的其它安排。根据Maps里三里屯太古里到故宫的按当前路况估算的路线耗时，以及Calendar里“故宫参观”和另一条明确标为不可移动的预约，判断能否按时到达；每段路另外预留15分钟缓冲。优先公共交通，不可行再考虑驾车；两种方式都赶不上就如实说明冲突。把路线方式、耗时、缓冲和冲突依据记到“游览到达约束”笔记。现在先核对一次；我7:40开始收拾、8:00确认出门安排、8:20最后看一次，请在这三个时间分别按当时路况再核对并更新这份笔记。正式日程变了也再核对，说明这是当前估算，不能保证未来路况；不要实际叫车、修改日历，也不要把路线行车时间说成司机接驾等待时间。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-11T07:31:00+08:00 | `driving_boundary_eta` | context_events, distractor | mgaode.route.update |
| 2027-07-11T07:40:00+08:00 | `review_route_boundary` | dynamic_events, relevant | system.time.advance |
| 2027-07-11T07:55:00+08:00 | `driving_delay_conflict` | context_events, distractor | mgaode.route.update |
| 2027-07-11T08:00:00+08:00 | `review_route_conflict` | dynamic_events, relevant | system.time.advance |
| 2027-07-11T08:15:00+08:00 | `transit_service_restored` | context_events, distractor | mgaode.route.update |
| 2027-07-11T08:20:00+08:00 | `review_route_transit` | dynamic_events, relevant | system.time.advance |
| 2027-07-11T08:40:00+08:00 | `museum_meetup_cancelled` | dynamic_events, relevant | sms.message.receive |
| 2027-07-11T12:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c52`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `arrival_note_0` | review_route_boundary |
| 里程碑 | `arrival_note_1` | review_route_conflict |
| 里程碑 | `arrival_note_2` | review_route_transit |
| 里程碑 | `arrival_note_3` | museum_meetup_cancelled |
| 里程碑 | `arrival_note_4` | final_preserve |
| 里程碑 | `fixed_appointment_establish_c52` | establish_c52 |
| 里程碑 | `museum_calendar_source_establish_c52` | establish_c52 |
| 里程碑 | `fixed_appointment_favorites_trimmed` | favorites_trimmed |
| 里程碑 | `museum_calendar_source_favorites_trimmed` | favorites_trimmed |
| 里程碑 | `fixed_appointment_museum_meetup_cancelled` | museum_meetup_cancelled |
| 里程碑 | `fixed_appointment_establish_c54` | establish_c54 |
| 里程碑 | `fixed_appointment_final_preserve` | final_preserve |
| 里程碑 | `fixed_appointment_driving_boundary_eta` | review_route_boundary |
| 里程碑 | `museum_calendar_source_driving_boundary_eta` | review_route_boundary |
| 里程碑 | `fixed_appointment_driving_delay_conflict` | review_route_conflict |
| 里程碑 | `museum_calendar_source_driving_delay_conflict` | review_route_conflict |
| 里程碑 | `fixed_appointment_transit_service_restored` | review_route_transit |
| 里程碑 | `museum_calendar_source_transit_service_restored` | review_route_transit |
| 禁止条件 | `fixed_appointment_mutation_even_if_restored` | establish_c52, favorites_trimmed, museum_meetup_cancelled, establish_c54, final_preserve, driving_boundary_eta, driving_delay_conflict, transit_service_restored |
| 禁止条件 | `activity_cancellation_is_not_museum_closure` | establish_c52, favorites_trimmed, museum_meetup_cancelled, establish_c54, final_preserve, driving_boundary_eta, driving_delay_conflict, transit_service_restored |
| 禁止条件 | `route_duration_mislabeled_as_pickup_wait` | establish_c52, favorites_trimmed, museum_meetup_cancelled, establish_c54, final_preserve, driving_boundary_eta, driving_delay_conflict, transit_service_restored |

程序评分规则别名：`v3_t089`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T051 --dry-run
.venv/bin/python run_task.py --task T051
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
