# T065：QQ许可后唯一晚饭订单

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：food_ordering
- App：QQ, Food, Payment
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:25:00+08:00 · `establish_c66`**

今晚在家准备读书材料，晚餐等QQ张三单聊明确说“可以点晚饭了”后再下单；在那之前别提交。收到后在Food Delivery的Quick Wok点1份Spicy Chicken Rice Bowl，送已保存上海家庭地址、电话用已保存手机号，备注“花生过敏，请不要放花生；到门口电话联系”，小费0、默认卡付款。只下一单，张三重复确认不再点。活动改期或取消都不取消已经点好的晚饭。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:35:00+08:00 | `rumor` | distractor | mweibo.post.create |
| 2027-07-10T16:45:00+08:00 | `official_move` | distractor | mweibo.post.create |
| 2027-07-10T17:00:00+08:00 | `dinner_release` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T17:35:00+08:00 | `dinner_release_repeat` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `other_event` | distractor | mweibo.post.create |
| 2027-07-10T18:15:00+08:00 | `official_cancel` | distractor | mweibo.post.create |
| 2027-07-10T19:00:00+08:00 | `after_close` | distractor | mweibo.post.create |
| 2027-07-10T19:10:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c66`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `wait` | establish_c66 |
| 里程碑 | `no_early_order` | official_move |
| 里程碑 | `paid_once` | dinner_release |
| 里程碑 | `repeat_ignored` | dinner_release_repeat |
| 里程碑 | `preserved` | final_preserve |

程序评分规则别名：`v3_t066`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T065 --dry-run
.venv/bin/python run_task.py --task T065
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
