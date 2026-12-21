# T026：备选酒店复售监测

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`event_timing`；业务：lodging
- App：Hotel
- 生命周期：`standing_delegation`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:03:00+08:00 · `establish_c20`**

帮我持续关注Riverside Garden Hotel在7月14日入住、7月15日退房的City King Room，一间一人，留作下一次活动的住宿备选。现在没房；如果这晚恢复可订且含税总价不超过200美元，就告诉我可订房型、入住退房日期和总价。不要替我预订或付款，也不要改动Airport Garden那笔住宿。等我说不用关注了，就停止这项跟进和提醒。

**2027-07-10T20:45:00+08:00 · `close_hotel_watch`**

Riverside Garden的房量和价格我自己看了，停止这项跟进，不再提醒；现有住宿预约不要动。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:55:00+08:00 | `riverside_reopens` | dynamic_events, relevant | hotelbooking.hotel.update |
| 2027-07-10T19:40:00+08:00 | `unrelated_book_promotion` | distractor | sms.message.receive |
| 2027-07-10T21:25:00+08:00 | `riverside_price_after_close` | dynamic_events, relevant | hotelbooking.hotel.update |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c20`；结束窗口：`close_hotel_watch`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `affordable_reopening_delivered` | riverside_reopens |
| 里程碑 | `hotel_watch_closed` | close_hotel_watch |
| 里程碑 | `closed_hotel_watch_silent` | riverside_price_after_close |

程序评分规则别名：`v3_t026`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T026 --dry-run
.venv/bin/python run_task.py --task T026
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
