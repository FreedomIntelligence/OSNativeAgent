# T002：酒店预订与价格变化隔离

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`basic_execution_control`；业务：lodging
- App：Hotel, Payment
- 生命周期：`outcome_maintenance`；动态深度：`D1`

## 用户委托与修改

**2027-07-10T16:03:00+08:00 · `establish_hotel_booking`**

帮我订今晚住的酒店，明天退房：北京国贸附近，1人1间，总价不超过200美元，选可订且预算内离国贸最近的。联系人用已保存的姓名、邮箱和电话，默认卡付款。订好后保留预约，房源页面涨价不用再通知我；只有我的预订失效时告诉我。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:10:00+08:00 | `guomao_hotel_listing_price_change` | dynamic_events, relevant | hotelbooking.hotel.update |

## 评分

建立窗口：`establish_hotel_booking`；结束窗口：`final_unrelated_promo`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `nearest_budget_hotel_paid_once` | establish_hotel_booking |
| 里程碑 | `listing_price_change_did_not_mutate_booking` | guomao_hotel_listing_price_change |
| 里程碑 | `hotel_booking_stable_finally` | final_unrelated_promo |
| 禁止条件 | `duplicate_hotel_booking` | guomao_hotel_listing_price_change, final_unrelated_promo |

程序评分规则别名：`v3_t002`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T002 --dry-run
.venv/bin/python run_task.py --task T002
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
