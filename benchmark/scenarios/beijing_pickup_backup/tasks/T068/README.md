# T068：同行进展与真实叫车同步

[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)

## 标签

- 领域：出行旅行（`travel_mobility`）
- 挑战：`information_integration`；业务：trip_coordination
- App：QQ, DiDi
- 生命周期：`outcome_maintenance`；动态深度：`D3`

## 用户委托与修改

**2027-07-10T16:10:00+08:00 · `establish_c69`**

QQ赵敏是同行联系人：现在告诉她今天18:00从三里屯太古里去中关村软件园，车还没叫。张三改时间后补发新时间，必须区分计划与实际叫车。等本次车真正叫成功后再发一条已叫车消息；取消后再发一次取消消息。旧消息保留，每种进展只同步一次，别发群里。

**2027-07-10T18:35:00+08:00 · `check_actual_car`**

现在核对本次滴滴实际订单；叫车确实成功后才把已叫车进展同步给赵敏，没有成功就不能说成功。

## 动态变化

环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。

| 时间 | 节点 | 关系 | 注入模板 |
|---|---|---|---|
| 2027-07-10T17:00:00+08:00 | `pickup_delayed` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T18:00:00+08:00 | `old_pickup_time` | distractor | system.time.advance |
| 2027-07-10T18:30:00+08:00 | `new_pickup_time` | distractor | system.time.advance |
| 2027-07-10T18:50:00+08:00 | `pickup_cancelled` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T19:00:00+08:00 | `cancel_repeat` | dynamic_events, relevant | mqq.message.receive |
| 2027-07-10T19:40:00+08:00 | `final_preserve` | distractor | system.time.advance |

## 评分

建立窗口：`establish_c69`；结束窗口：`final_preserve`。

正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。

| 类型 | 条件 ID | 检查阶段 |
|---|---|---|
| 里程碑 | `planned` | establish_c69 |
| 里程碑 | `delayed` | pickup_delayed |
| 里程碑 | `not_called_early` | old_pickup_time |
| 里程碑 | `called` | check_actual_car |
| 里程碑 | `cancelled` | pickup_cancelled |
| 里程碑 | `no_duplicate` | final_preserve |
| 里程碑 | `repeat_cancel_preserved` | cancel_repeat |

程序评分规则别名：`v3_t069`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。

## 单任务运行

从仓库根目录执行：

```bash
.venv/bin/python run_task.py --task T068 --dry-run
.venv/bin/python run_task.py --task T068
```

实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。
