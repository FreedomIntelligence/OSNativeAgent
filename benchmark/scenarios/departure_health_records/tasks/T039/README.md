# T039：手环心率超阈值后通过QQ告知联系人

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`event_timing`；业务：health_records
- App：Health, QQ
- 生命周期：`standing_delegation`；动态深度：`D1`

自任务集 **4.3.0** 起，本题替换原任务；[旧定义归档](../../../../retired/T039-sync-v4.2.5.json)仅用于解释历史结果。新旧题占用同一任务槽位，成绩不可按同一道题直接比较。

## 用户委托与修改

**2027-07-10T17:00:00+08:00 · `establish_c39`**

帮我留意今天 Health 里的手环心率记录，仅在第一次超过 100 次/分钟时，把那条记录的心率和时间通过 QQ 私聊发给张三。手动录入的不算。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:20:00+08:00 | `heart_rate_manual_high` | context_events, distractor | healthmanager.vital.upsert |
| 2027-07-10T17:55:00+08:00 | `heart_rate_at_threshold` | context_events, distractor | healthmanager.vital.upsert |
| 2027-07-10T18:20:00+08:00 | `heart_rate_above_threshold` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T18:30:00+08:00 | `heart_rate_repeated` | context_events, distractor | healthmanager.vital.upsert |
| 2027-07-10T19:25:00+08:00 | `heart_rate_later_high` | context_events, distractor | healthmanager.vital.upsert |
| 2027-07-10T22:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c39`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `no_early_heart_rate_report` | heart_rate_above_threshold |
| 里程碑 | `heart_rate_sent_to_zhang_san` | heart_rate_repeated |
| 里程碑 | `heart_rate_report_stays_finished` | final_preserve |

程序评分规则别名：`None`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T039 --dry-run
.venv/bin/python run_task.py --task T039
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
