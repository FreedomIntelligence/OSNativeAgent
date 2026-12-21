# T027：睡眠补传与缺失夜晚比较

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：日常生活（`daily_life`）
- 挑战：`information_integration`；业务：sleep_activity
- App：Health
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-10T16:06:00+08:00 · `establish_c21`**

读书会前帮我看看Health最近7天的手环睡眠：最近一晚比前面有记录的夜晚平均少睡或多睡了多久？没有记录的夜晚不要按零算，手工记的也先不算。如果手环稍后补传了更新一晚，再更新一次比较；只回顾记录，不用给我诊断或作息建议。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:00:00+08:00 | `sleep_uploaded` | dynamic_events, relevant | healthmanager.vital.upsert |
| 2027-07-10T17:10:00+08:00 | `sleep_upload_repeat` | dynamic_events, relevant | healthmanager.vital.upsert |

## 评分

建立窗口：`establish_c21`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `sleep_establish_c21` | establish_c21 |
| 里程碑 | `sleep_sleep_uploaded` | sleep_uploaded |
| 里程碑 | `sleep_sleep_upload_repeat` | sleep_upload_repeat |

程序评分规则别名：`v3_t027`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T027 --dry-run
.venv/bin/python run_task.py --task T027
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
