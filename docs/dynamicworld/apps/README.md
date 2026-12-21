# DynamicWorld 应用能力

[用户能力表](user_capability_table.md)列出了 T077–T088 涉及的八个应用及其操作范围。任务中的 `metadata.app_bindings` 将用户看到的名称映射为应用 ID。例如，`Ticket` 对应 `ticketbooking`，`Messages` 对应 `sms`。

| 场景 | 任务 | 涉及的应用 |
| --- | --- | --- |
| [双人票价](../../../benchmark/scenarios/two_traveler_fares/README.md) | T077–T080 | Ticket、Payment |
| [工作坊共享预算](../../../benchmark/scenarios/workshop_shared_budget/README.md) | T081–T084 | Shopping、Payment、QQ、Notes |
| [跨区课程](../../../benchmark/scenarios/cross_district_course/README.md) | T085–T088 | Maps、Calendar、Messages、QQ、Notes |

应用支持某个操作，不代表代理获得了执行授权。当前可调用的工具由设备上的能力声明、[实验配置](../../app/paper-appfunctions-hybrid.md)和运行时权限共同决定。用户对付款、分享和日程变更的授权以当前委托为准。

[应用源码和许可](../../../apps/README.md) · [应用接入](../../guide/integration.md) · [任务格式](../../../benchmark/README.md)
