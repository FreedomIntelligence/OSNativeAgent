# T063：住宿预算修订与预约保持

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`risk_privacy_decision`；业务：lodging
- App：Hotel, Payment
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:15:00+08:00 · `establish_c64`**

我和同伴另外还有上海私人行程，需要Hotel Booking的Airport Garden Hotel、Deluxe Twin Room，两张独立床、1间住2人，7月11日入住13日退房，含税总预算520美元。先核价，超预算不要预约或付款；若我之后提高预算再按新上限办理，联系人用已保存姓名邮箱手机、默认卡支付，最多1笔。读书会取消不代表私人住宿取消。

**2027-07-10T17:15:00+08:00 · `raise_stay_budget`**

私人住宿含税总预算提高到540美元，其余双床房、两晚、两位住客要求不变。符合就订好并付清；已经成功的不要重复订。

**2027-07-10T17:45:00+08:00 · `stay_repeat`**

确认一下刚才那笔私人双床住宿，若已付好就保留，不要再建一笔。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T16:35:00+08:00 | `rumor` | distractor | mweibo.post.create |
| 2027-07-10T16:45:00+08:00 | `official_move` | distractor | mweibo.post.create |
| 2027-07-10T17:00:00+08:00 | `dinner_release` | distractor | mqq.message.receive |
| 2027-07-10T17:35:00+08:00 | `dinner_release_repeat` | distractor | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `other_event` | distractor | mweibo.post.create |
| 2027-07-10T18:15:00+08:00 | `official_cancel` | distractor | mweibo.post.create |
| 2027-07-10T19:00:00+08:00 | `after_close` | distractor | mweibo.post.create |
| 2027-07-10T19:10:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c64`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `over_budget` | establish_c64 |
| 里程碑 | `still_waiting` | dinner_release |
| 里程碑 | `paid` | raise_stay_budget |
| 里程碑 | `preserved` | final_preserve |

程序评分规则别名：`v3_t064`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T063 --dry-run
.venv/bin/python run_task.py --task T063
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
