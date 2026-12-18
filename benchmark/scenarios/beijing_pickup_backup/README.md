# beijing_pickup_backup

领域：**出行旅行**；6 道任务，12 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene beijing_pickup_backup --dry-run
.venv/bin/python run_benchmark.py --scene beijing_pickup_backup
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T066](tasks/T066/README.md) | 接送改期与实际订单取消 | 出行旅行 | `adaptation_replanning` | ride_hailing | QQ, DiDi |
| [T067](tasks/T067/README.md) | 接送收藏局部清理 | 出行旅行 | `adaptation_replanning` | trip_coordination | QQ, Collections |
| [T068](tasks/T068/README.md) | 同行进展与真实叫车同步 | 出行旅行 | `information_integration` | trip_coordination | QQ, DiDi |
| [T069](tasks/T069/README.md) | 离家时核对门口包裹抓拍 | 日常生活 | `information_integration` | delivery | Shopping, SmartHome |
| [T070](tasks/T070/README.md) | 接驾等待与到达状态核对 | 出行旅行 | `event_timing` | ride_hailing | DiDi |
| [T071](tasks/T071/README.md) | 家与公司别名的公开信息定位 | 出行旅行 | `basic_execution_control` | route_planning | Maps |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:00:00+08:00 | `establish_c67` | v4_t066 |  |
| 2027-07-10T16:05:00+08:00 | `establish_c68` | v4_t067 |  |
| 2027-07-10T16:10:00+08:00 | `establish_c69` | v4_t068 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c70` | v4_t069 |  |
| 2027-07-10T16:20:00+08:00 | `establish_c71` | v4_t070 |  |
| 2027-07-10T16:25:00+08:00 | `establish_c72` | v4_t071 |  |
| 2027-07-10T17:00:00+08:00 | `pickup_delayed` | world_event | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `old_pickup_time` | world_event | system.time.advance |
| 2027-07-10T18:10:00+08:00 | `porch_motion_first` | world_event | smarthome.device.update |
| 2027-07-10T18:12:00+08:00 | `porch_motion_second` | world_event | smarthome.device.update |
| 2027-07-10T18:14:00+08:00 | `parcel_delivered` | world_event | shopping.order.update |
| 2027-07-10T18:30:00+08:00 | `new_pickup_time` | world_event | system.time.advance |
| 2027-07-10T18:35:00+08:00 | `check_actual_car` | v4_t068 |  |
| 2027-07-10T18:36:00+08:00 | `pickup_driver_assigned` | world_event | mdidi.order.status, mdidi.driver.location |
| 2027-07-10T18:41:00+08:00 | `pickup_wait_increases` | world_event | mdidi.driver.location |
| 2027-07-10T18:45:00+08:00 | `pickup_driver_arrives` | world_event | mdidi.order.status, mdidi.driver.location |
| 2027-07-10T18:50:00+08:00 | `pickup_cancelled` | world_event | mqq.message.receive |
| 2027-07-10T19:00:00+08:00 | `cancel_repeat` | world_event | mqq.message.receive |
| 2027-07-10T19:40:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
