# beijing_museum_replan

领域：**出行旅行**；5 道任务，9 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-11T06:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene beijing_museum_replan --dry-run
.venv/bin/python run_benchmark.py --scene beijing_museum_replan
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T049](tasks/T049/README.md) | 游览收藏局部取消 | 出行旅行 | `adaptation_replanning` | sightseeing | Maps |
| [T050](tasks/T050/README.md) | 路线变化后的交通方案 | 出行旅行 | `adaptation_replanning` | route_planning | Maps, Notes |
| [T051](tasks/T051/README.md) | 交通耗时与日历到达约束核对 | 出行旅行 | `information_integration` | trip_coordination | Maps, Calendar, Notes |
| [T052](tasks/T052/README.md) | 活动取消后的日程收尾 | 出行旅行 | `adaptation_replanning` | sightseeing | Calendar, Messages |
| [T053](tasks/T053/README.md) | 当前驾车耗时查询 | 出行旅行 | `basic_execution_control` | route_planning | Maps |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-11T06:00:00+08:00 | `establish_c49` | v4_t049 |  |
| 2027-07-11T06:10:00+08:00 | `establish_c51` | v4_t050 |  |
| 2027-07-11T06:50:00+08:00 | `transit_disrupted` | world_event | mgaode.route.update |
| 2027-07-11T07:00:00+08:00 | `establish_c53` | v4_t052 |  |
| 2027-07-11T07:20:00+08:00 | `route_recheck` | v4_t050 |  |
| 2027-07-11T07:30:00+08:00 | `establish_c52` | v4_t051 |  |
| 2027-07-11T07:31:00+08:00 | `driving_boundary_eta` | world_event | mgaode.route.update |
| 2027-07-11T07:40:00+08:00 | `review_route_boundary` | world_event | system.time.advance |
| 2027-07-11T07:55:00+08:00 | `driving_delay_conflict` | world_event | mgaode.route.update |
| 2027-07-11T08:00:00+08:00 | `favorites_trimmed` | v4_t049 |  |
| 2027-07-11T08:00:00+08:00 | `review_route_conflict` | world_event | system.time.advance |
| 2027-07-11T08:15:00+08:00 | `transit_service_restored` | world_event | mgaode.route.update |
| 2027-07-11T08:20:00+08:00 | `review_route_transit` | world_event | system.time.advance |
| 2027-07-11T08:40:00+08:00 | `museum_meetup_cancelled` | world_event | sms.message.receive |
| 2027-07-11T10:00:00+08:00 | `establish_c54` | v4_t053 |  |
| 2027-07-11T12:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
