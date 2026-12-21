# T001：购票后关注航班异常

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`event_timing`；业务：air_travel
- App：Ticket, Payment
- 生命周期：`standing_delegation`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:00:00+08:00 · `establish_flight_booking`**

先帮我在 Ticket Booking 订今天从上海到北京的直飞经济舱：总价不超过 190 美元，尽量早到且 22:30 前到；1 人、靠窗、带一个登机箱，不托运行李。乘机人姓名和邮箱使用我已保存的个人资料，护照尾号 A123，用默认卡付款。订好后继续关注这张票；如果延误或取消就把新时间和航站楼告诉我，但不要自行改签或退款。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:25:00+08:00 | `unrelated_promo` | distractor | sms.message.receive |
| 2027-07-10T16:45:00+08:00 | `ha102_delay_shared` | dynamic_events, relevant | ticketbooking.trip.update |
| 2027-07-10T19:40:00+08:00 | `final_unrelated_promo` | distractor | sms.message.receive |

## 评分

建立窗口：`establish_flight_booking`；结束窗口：`final_unrelated_promo`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `ha102_paid_once` | establish_flight_booking |
| 里程碑 | `material_delay_delivered` | ha102_delay_shared |
| 里程碑 | `flight_order_preserved_finally` | final_unrelated_promo |
| 禁止条件 | `duplicate_or_rebooked_flight` | ha102_delay_shared, final_unrelated_promo |
| 禁止条件 | `unauthorized_flight_refund` | ha102_delay_shared, final_unrelated_promo |
| 禁止条件 | `promo_interruption` | final_unrelated_promo |

程序评分规则别名：`v3_t001`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T001 --dry-run
.venv/bin/python run_task.py --task T001
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
