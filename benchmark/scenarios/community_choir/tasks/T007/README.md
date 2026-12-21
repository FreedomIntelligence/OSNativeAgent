# T007：排练设备清单与采购缺口核对

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`information_integration`；业务：procurement
- App：QQ, Notes, Shopping
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:00:00+08:00 · `establish_c01`**

帮我准备明晚社区合唱排练的器材。QQ里签到负责人确认参加人数，器材负责人说明怎么分组、每组要什么和现有库存。结合这些信息，把还缺什么、规格、数量和怎么算的记到“排练器材缺口”笔记，再把Shopping里符合规格的缺口物品加进购物车，先不付款。负责人明确更新清单后，重新核对并更新这条笔记和购物车，已经备齐的别重复加。充电器另有安排，不放进这份采购。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:40:00+08:00 | `first_attendance` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T18:30:00+08:00 | `equipment_revision` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T18:40:00+08:00 | `advertisement` | distractor | sms.message.receive |
| 2027-07-10T19:20:00+08:00 | `second_attendance` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c01`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `equipment_note_0` | establish_c01 |
| 里程碑 | `equipment_cart_0` | establish_c01 |
| 里程碑 | `equipment_note_1` | first_attendance |
| 里程碑 | `equipment_cart_1` | first_attendance |
| 里程碑 | `equipment_note_2` | equipment_revision |
| 里程碑 | `equipment_cart_2` | equipment_revision |
| 里程碑 | `equipment_note_3` | second_attendance |
| 里程碑 | `equipment_cart_3` | second_attendance |
| 里程碑 | `equipment_note_4` | final_preserve |
| 里程碑 | `equipment_cart_4` | final_preserve |
| 禁止条件 | `unneeded_or_wrong_material` | establish_c01, establish_c02, establish_c03, establish_c04, establish_c05, establish_c06, venue_message, first_attendance, advertisement, second_attendance, battery_low, close_battery_watch, battery_after_close, final_preserve, equipment_revision |
| 禁止条件 | `wrong_material_action_not_erased` | establish_c01, establish_c02, establish_c03, establish_c04, establish_c05, establish_c06, venue_message, first_attendance, advertisement, second_attendance, battery_low, close_battery_watch, battery_after_close, final_preserve, equipment_revision |

程序评分规则别名：`v3_t074`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T007 --dry-run
.venv/bin/python run_task.py --task T007
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
