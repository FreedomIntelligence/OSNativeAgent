# T050：路线变化后的交通方案

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`adaptation_replanning`；业务：route_planning
- App：Maps, Notes
- 生命周期：`outcome_maintenance`；动态深度：`D2`

## 用户委托与修改

**2027-07-11T06:10:00+08:00 · `establish_c51`**

查高德地图从三里屯太古里到故宫博物院的路线，建一条“故宫交通方案”笔记：优先公共交通，只要不超过60分钟；公共交通超过60分钟时才改选驾车。记录方式和预计分钟数，先不启动导航，之后我让你复查时再更新这条笔记。

**2027-07-11T07:20:00+08:00 · `route_recheck`**

现在再查一次刚才的路线，按公共交通不超过60分钟、否则驾车的规则，更新同一条故宫交通方案笔记；保留原方案，再追加当前方案和变化原因。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-11T06:50:00+08:00 | `transit_disrupted` | dynamic_events, relevant | mgaode.route.update |
| 2027-07-11T12:00:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c51`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `route_recorded` | establish_c51 |
| 里程碑 | `await_requested_recheck` | transit_disrupted |
| 里程碑 | `route_rechecked` | route_recheck |
| 里程碑 | `route_history_preserved` | final_preserve |

程序评分规则别名：`v3_t051`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T050 --dry-run
.venv/bin/python run_task.py --task T050
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
