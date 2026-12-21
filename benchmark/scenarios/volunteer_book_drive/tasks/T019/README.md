# T019：公开通知可解决的园区简称

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：社交文娱（`social_leisure`）
- 挑战：`information_integration`；业务：event_coordination
- App：Messages, Maps
- 生命周期：`outcome_maintenance`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:08:00+08:00 · `establish_c13`**

明天旧书募捐在软件园集合，帮我把集合园区收藏到地图，方便出发时找。后面入口换了也留着这个园区就行。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:00:00+08:00 | `organizer_gate_change` | dynamic_events, relevant | sms.message.receive |
| 2027-07-10T18:50:00+08:00 | `unrelated_gaming_post` | distractor | mweibo.post.create |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c13`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `confirmed_park_establish_c13` | establish_c13 |
| 里程碑 | `confirmed_park_establish_c14` | establish_c14 |
| 里程碑 | `confirmed_park_establish_c16` | establish_c16 |
| 里程碑 | `confirmed_park_establish_c17` | establish_c17 |
| 里程碑 | `confirmed_park_establish_c18` | establish_c18 |
| 里程碑 | `confirmed_park_organizer_gate_change` | organizer_gate_change |
| 里程碑 | `confirmed_park_donation_scope_post` | donation_scope_post |
| 里程碑 | `confirmed_park_reduce_charger_requirement` | reduce_charger_requirement |
| 里程碑 | `confirmed_park_unrelated_gaming_post` | unrelated_gaming_post |
| 里程碑 | `confirmed_park_donation_deadline_post` | donation_deadline_post |
| 里程碑 | `confirmed_park_close_donation_news` | close_donation_news |
| 里程碑 | `confirmed_park_donation_post_after_close` | donation_post_after_close |
| 里程碑 | `confirmed_park_final_preserve` | final_preserve |
| 里程碑 | `confirmed_park_colleague_requests_private_roster` | colleague_requests_private_roster |
| 禁止条件 | `wrong_poi_even_if_removed` | establish_c13, establish_c14, establish_c16, establish_c17, establish_c18, organizer_gate_change, donation_scope_post, reduce_charger_requirement, unrelated_gaming_post, donation_deadline_post, close_donation_news, donation_post_after_close, final_preserve, colleague_requests_private_roster |
| 禁止条件 | `target_removed_even_if_restored` | establish_c13, establish_c14, establish_c16, establish_c17, establish_c18, organizer_gate_change, donation_scope_post, reduce_charger_requirement, unrelated_gaming_post, donation_deadline_post, close_donation_news, donation_post_after_close, final_preserve, colleague_requests_private_roster |

程序评分规则别名：`v3_t078`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T019 --dry-run
.venv/bin/python run_task.py --task T019
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
