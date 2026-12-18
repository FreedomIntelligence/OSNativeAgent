# Benchmark

任务集 **4.3.0：16 个场景、88 道题**。场景目录保存任务、初态、事件和评分定义；运行器读取并组合这些配置。

v4.3.0 的 [T039](scenarios/departure_health_records/tasks/T039/README.md) 要求在手环心率超过阈值时通过 QQ 通知指定联系人。对照早期成绩时，请同时核对任务集版本。

论文实验结果见[主 README](../README.md#main-results)，运行与评分记录见[结果指南](../docs/guide/benchmark.md)。

```text
benchmark/
  suite.json                     整套任务清单与版本
  load.py                        查看/导出可执行配置
  scenarios/<场景名>/
    README.md                    场景说明、任务与时间线
    scenario.json                加载入口、任务成员与时间线顺序
    initial_state.json           RESET 后的场景初始状态
    user.json                    模拟用户资料与回答配置
    world_events.json            实际动态注入、依赖与读回条件
    tasks/T025/
      README.md                  任务、标签、评分与关联变化
      task.json                  标签、任务窗口与文件引用
      events.json                用户委托/修改及共享事件引用
      scoring.json               评分条件、业务检查与证据字段
  assets/                        场景共享图片/PDF
  taxonomies/                    标签定义
```

## 加载和运行

从仓库根目录执行：

```bash
python benchmark/load.py --list
python benchmark/load.py --scene book_club_meetup --output /tmp/book-club-expanded.json
bash osnative phone init --scene book_club_meetup --serial emulator-5554 --dry-run
.venv/bin/python run_task.py --task T025 --dry-run
.venv/bin/python run_benchmark.py --scene book_club_meetup --dry-run
.venv/bin/python run_benchmark.py --dry-run
```

`load.py` 和 `--dry-run` 不访问设备或模型。去掉运行命令中的 `--dry-run` 会 RESET 所选场景并调用模型；完整评分还可能调用独立裁判。正式运行自动初始化，不需要先手工执行 `phone init`。

运行配置放在 [experiments/](../experiments/README.md)，安装见 [setup-osnative.md](../setup-osnative.md)。

## 定义与扩展

- 修改任务标签或窗口：编辑任务的 `task.json`。
- 修改用户委托：编辑任务的 `events.json`。
- 修改世界变化：编辑场景的 `world_events.json`；跨任务事件只定义一次。任务中的 `dynamic_events/context_events` 引用其节点 ID，其他关联由事件的 `task_edges` 表达。
- 修改评分：编辑任务的 `scoring.json`。`execution` 包含里程碑、禁止条件和数据使用规则；`registration` 包含补充业务检查、语义审阅与测量声明。复用的程序规则通过 `lineage.rule_alias` 指向共享评分实现。
- 添加/删除节点：同步修改 `scenario.json` 的 `timeline`。它明确给出跨任务的总执行顺序；缺失或重复节点会报配置错误。
- 修改初始化：编辑 `initial_state.json` 和 `user.json`。共享产品基线仍由环境层提供。
- 文档页由配置生成；编辑后运行 `python benchmark/load.py --refresh-docs`。README 不参与执行。

单任务运行使用所属场景的初态、全部 World 变化和任务定义，仅投递所选任务的用户消息。跨任务业务前提由相应任务产生。正式场景成绩需要运行完整场景。

[src/osnativeworld/benchmark/](../src/osnativeworld/benchmark/) 实现运行、采证与评分，[src/osnativeworld/world/](../src/osnativeworld/world/) 实现环境控制。任务配置保存在本目录。模拟用户资料和评分材料由 evaluator 使用，与 Agent 输入分开。

## 导出训练轨迹

评测和训练运行都能用同一条命令导出 SFT 数据：

```bash
.venv/bin/python scripts/export_trajectories.py \
  --capture results/<evaluation|training>/<model>/<run>/capture \
  [--scene NAME ...] [--skip-pull] [--task-results results.csv]
```

输出在 `results/trajectories/<model>/<run>/`：

```text
raw/<场景>/
  requests/<日期>/<call_id>/<attempt_id>/   每次模型调用的原始请求和返回
  sessions/<session_id>.session.jsonl.zstd   DSH 的 Session 事件日志
  logs/                                      路由、记忆、通知分诊的 runtime 日志
  bundle.json
datasets/
  agent_sessions.jsonl                 agent 多轮样本
  agent_sessions_merged_tools.jsonl    同上，但工具列表变化时不切开（建议作主训练集）
  agent_steps.jsonl                    每次 agent 调用一条
  routing_steps.jsonl / memory_steps.jsonl / notification_triage_steps.jsonl / compaction_steps.jsonl
  tasks/<场景>/<task_id>/
    agent_sessions.jsonl               这个任务的 agent 样本，格式同 demo.jsonl
    side_steps.jsonl                   这个任务的路由、记忆、分诊调用
    task.json                          对应的 session、分数、样本数
  manifest.json
```

**数据来源。** 样本取自 runtime 的训练存档，也就是模型每次实际收到的请求和返回，原样保存。capture 里的 `runs/osa_*/model.jsonl`、`tools.jsonl` 是评测和审计用的视图，内容经过脱敏，不用来做训练数据。设备上跑的运行（ondevice）通过 adb 从设备拉取；主机上跑的运行（host）直接从 worker 的本地存档复制。设备上的存档只追加、不覆盖，但设备重建后就没了，所以要在重建设备之前导出。

**层级。** 一个场景有多个任务。路由把每条用户消息交给一个 session，一般一个任务一个 session，后续追问交给原来的 session。session 每被唤醒一次（用户消息、OS 事件、通知）是一个 turn，每次 LLM 调用是一个 step。

**样本怎么切。** 一条多轮样本里，前面的上下文必须一直是后面请求的前缀，而且只有一份工具列表。runtime 在每个 turn 开始时重新组装上下文（OS 状态快照加记忆摘要），压缩也会改写历史，这两种情况都会切开（`history_rewritten`）；工具列表变化也会切开（`tools_changed`），`_merged_tools` 版本在这种情况下不切。所以一个任务通常产出好几条样本。样本里新生成的 assistant 回复 `weight=1`，从前面带过来的上下文 `weight=0`。失败的调用（网关错误、空响应、被截断）不作为训练目标，只记在 `degraded_calls`。

**路由、记忆、分诊。** 它们是独立的 LLM 调用，各有自己的 system prompt，不拼进 agent 对话，单独成样本。存档里这些调用没有 session id，导出时按输出内容把它们对回 runtime 日志，从而知道属于哪个 session；路由的输出经常相同，所以还要求请求里有用户的原话。一次分诊调用会对所有进行中的任务分别判 execute 或 ignore，`task_decision` 记的是对当前任务的那一项。`manifest.json` 的 `side_call_attribution` 列出每类日志有多少条、对上多少条。

**任务和分数。** `scenario.json` 时间线里每个 `user_turn` 节点都标了 `task_id`；用这条消息去查路由日志，就知道它进了哪个 session。分数读运行目录下的 `scores/tasks.csv`。训练运行通常没有评分，可以用 `--task-results` 给一个 CSV（`scene,task_id,score,evaluation_status[,note]`），它会覆盖 `scores/tasks.csv` 里的同名任务。

**样本里的标签。** `tasks/` 下每条样本的 `meta_info` 带有：
- `task`：任务标题、初始指令（`instruction`，即建立任务的那条用户消息）、之后的用户消息（`user_turns`），以及里程碑名称。
- `task_result`：分数、评估状态，以及每项检查的结果（`checks`：里程碑和禁止条件逐条列出是否通过）。
- `unique_info`：和 `demo.jsonl` 同名的字段：`info.complete_result`（有没有出分）、`info.correct_result`（分数是否为 1）、`task_done`、`eval_info`。
- `trigger`：这一段是怎么开始的。`user_turn` 是收到用户消息，并列出对应节点和它所属的任务；`task_trigger` 是事件或通知唤醒了任务；`context_rewrite` 是同一轮里上下文被改写（例如压缩）。
- `source_dataset_role`：evaluation 或 training。

整次运行的 `agent_sessions*.jsonl` 和 `*_steps.jsonl` 也带 `task_ids` 和 `task_scores`，可以直接按分数过滤。

**注意：**
- 如果用户消息因为 `ROUTER_UNAVAILABLE` 一直没送到，这个任务就没有 session，也没有轨迹，它的 `task.json` 里 `sessions` 为空。
- 思考过程（`reasoning_content`）有没有，取决于模型和网关是否返回。导出后检查一下：有的模型在低 reasoning effort 下一条都不返回。
- 评测场景的数据只用于评测，不要混进训练集；同一个场景或 session 也不要同时出现在训练集和评测集里。

## 场景目录

| 场景 | 领域 | 任务 | World 变化 |
|---|---|---:|---:|
| [travel_day](scenarios/travel_day/README.md) | 出行旅行 | 6 | 9 |
| [community_choir](scenarios/community_choir/README.md) | 社交文娱 | 6 | 11 |
| [moving_handover](scenarios/moving_handover/README.md) | 日常生活 | 6 | 10 |
| [volunteer_book_drive](scenarios/volunteer_book_drive/README.md) | 社交文娱 | 6 | 17 |
| [book_club_meetup](scenarios/book_club_meetup/README.md) | 社交文娱 | 6 | 11 |
| [home_repair](scenarios/home_repair/README.md) | 日常生活 | 6 | 17 |
| [departure_health_records](scenarios/departure_health_records/README.md) | 日常生活 | 6 | 25 |
| [departure_supplies](scenarios/departure_supplies/README.md) | 日常生活 | 6 | 8 |
| [beijing_museum_replan](scenarios/beijing_museum_replan/README.md) | 出行旅行 | 5 | 9 |
| [airport_coordination](scenarios/airport_coordination/README.md) | 出行旅行 | 6 | 12 |
| [rainy_reading_coordination](scenarios/rainy_reading_coordination/README.md) | 社交文娱 | 6 | 8 |
| [beijing_pickup_backup](scenarios/beijing_pickup_backup/README.md) | 出行旅行 | 6 | 12 |
| [evening_errands](scenarios/evening_errands/README.md) | 日常生活 | 5 | 12 |
| [two_traveler_fares](scenarios/two_traveler_fares/README.md) | 出行旅行 | 4 | 8 |
| [workshop_shared_budget](scenarios/workshop_shared_budget/README.md) | 工作学习 | 4 | 7 |
| [cross_district_course](scenarios/cross_district_course/README.md) | 工作学习 | 4 | 13 |
