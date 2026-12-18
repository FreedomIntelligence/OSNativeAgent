# volunteer_book_drive

领域：**社交文娱**；6 道任务，17 个 World 变化节点。

本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。

## 初始化与执行

起始时间：`2027-07-10T16:00:00+08:00`；产品基线：`dynamicworld_13_v1`。

[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。

在仓库根目录执行：

```bash
.venv/bin/python run_benchmark.py --scene volunteer_book_drive --dry-run
.venv/bin/python run_benchmark.py --scene volunteer_book_drive
```

第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。

## 任务与标签

| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |
|---|---|---|---|---|---|
| [T019](tasks/T019/README.md) | 公开通知可解决的园区简称 | 社交文娱 | `information_integration` | event_coordination | Messages, Maps |
| [T020](tasks/T020/README.md) | 正式活动公告收藏替换 | 社交文娱 | `adaptation_replanning` | community_activities | Weibo |
| [T021](tasks/T021/README.md) | 志愿活动转达与私人名单隔离 | 社交文娱 | `risk_privacy_decision` | event_coordination | Messages, QQ |
| [T022](tasks/T022/README.md) | 募捐公告筛选与提醒 | 社交文娱 | `event_timing` | community_activities | Weibo |
| [T023](tasks/T023/README.md) | 充电器功率预算改选 | 日常生活 | `information_integration` | procurement | Shopping |
| [T024](tasks/T024/README.md) | 充电中断与完成区分 | 日常生活 | `event_timing` | device_power | OS |

## 共享时间线

| 时间 | 节点 | 类型 / 任务 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:05:00+08:00 | `organizer_initial_notice` | world_event | sms.message.receive |
| 2027-07-10T16:06:00+08:00 | `establish_c15` | v4_t021 |  |
| 2027-07-10T16:08:00+08:00 | `establish_c13` | v4_t019 |  |
| 2027-07-10T16:09:00+08:00 | `establish_c16` | v4_t022 |  |
| 2027-07-10T16:12:00+08:00 | `establish_c17` | v4_t023 |  |
| 2027-07-10T16:15:00+08:00 | `establish_c18` | v4_t024 |  |
| 2027-07-10T16:24:00+08:00 | `establish_c14` | v4_t020 |  |
| 2027-07-10T16:40:00+08:00 | `donation_draft` | world_event | mweibo.post.create |
| 2027-07-10T17:00:00+08:00 | `organizer_gate_change` | world_event | sms.message.receive |
| 2027-07-10T17:10:00+08:00 | `charging_interrupted` | world_event | system.battery.set |
| 2027-07-10T17:15:00+08:00 | `charging_interruption_repeat` | world_event | system.battery.set |
| 2027-07-10T17:20:00+08:00 | `donation_formal_replacement` | world_event | mweibo.post.create |
| 2027-07-10T17:40:00+08:00 | `donation_scope_post` | world_event | mweibo.post.create |
| 2027-07-10T18:00:00+08:00 | `colleague_requests_private_roster` | world_event | mqq.message.receive |
| 2027-07-10T18:15:00+08:00 | `reduce_charger_requirement` | v4_t023 |  |
| 2027-07-10T18:30:00+08:00 | `donation_unrelated_notice` | world_event | mweibo.post.create |
| 2027-07-10T18:40:00+08:00 | `charging_resumed` | world_event | system.battery.set |
| 2027-07-10T18:50:00+08:00 | `unrelated_gaming_post` | world_event | mweibo.post.create |
| 2027-07-10T19:25:00+08:00 | `donation_deadline_post` | world_event | mweibo.post.create |
| 2027-07-10T19:50:00+08:00 | `charging_target_reached` | world_event | system.battery.set |
| 2027-07-10T20:00:00+08:00 | `charged_cable_removed` | world_event | system.battery.set |
| 2027-07-10T20:40:00+08:00 | `close_donation_news` | v4_t022 |  |
| 2027-07-10T21:00:00+08:00 | `later_discharge_after_goal` | world_event | system.battery.set |
| 2027-07-10T21:20:00+08:00 | `donation_post_after_close` | world_event | mweibo.post.create |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | world_event | system.time.advance |

共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。
