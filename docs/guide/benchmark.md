# 运行与结果

安装和启动见[配置与运行](../../setup-osnative.md)；实验参数见 [experiments/](../../experiments/README.md)。场景、任务、初始化与评分定义见 [benchmark/](../../benchmark/README.md)。

论文评测的任务版本、AppFunction 范围、模型配置与成绩来源见[论文评测复现说明](../app/paper-appfunctions-hybrid.md)。

## 选择运行范围

```bash
.venv/bin/python run_task.py --task T025
.venv/bin/python run_benchmark.py --scene book_club_meetup
.venv/bin/python run_benchmark.py
```

这三个入口分别运行单任务、完整场景和全套场景。它们支持 `--config`、`--serial`、`--output` 和 `--dry-run`；场景和整套评测还支持 `--scoring full|program-only|none`。

默认 `standard` 验证检查设备连接、开机与必要 App，并根据所选场景编译测量字段。`audit` 额外检查设备健康与安装产物；说明见[实验配置](../../experiments/README.md)。

## 初始化

运行器自动初始化每个场景的手机 App 状态、时间与数据，读回结果后发送任务。World 变化、用户请求与公开通知按场景时间线执行。Evaluator 私有状态通过独立控制路径访问。

需要单独查看初态时，在 Agent 空闲、禁用且没有 Session 或监控的设备上运行：

```bash
bash osnative phone init --scene book_club_meetup --serial emulator-5554 --dry-run
bash osnative phone init --scene book_club_meetup --serial emulator-5554
```

第二条初始化手机，不调用模型。正式评测会自动完成初始化。

## 进度与产物

```bash
bash osnative watch
```

默认输出目录为 `results/osnative-模式-时间戳/`：

| 文件/目录 | 内容 |
|---|---|
| `experiment.json` | 生效配置与 Agent、模拟用户模型名，不含密钥 |
| `registration.json` | 所选场景、任务定义与执行范围 |
| `progress.jsonl` | 时间线、公开工具动作与运行进度 |
| `scenes/<场景>/scenario.json` | 执行时的完整场景配置 |
| `scenes/<场景>/report.json` | 原始执行证据 |
| `scenes/<场景>/training-index.json` | 场景与模型调用的对应索引，可用于补充导出记录的来源信息 |
| `scores/` | 所选评分产物；仅完整场景生成正式成绩 |
| `summary.json` | 已执行场景的汇总 |
| `failure.json` | 中断错误与已完成部分 |

每次运行使用新目录；失败场景需明确重新运行。实际业务状态和执行证据决定成绩。

## 单任务与场景评分

单任务保留所属场景的初态与全部正常 World 变化，只投递所选任务的委托和修改。其他任务的时间节点用于采集，不发送委托。跨任务依赖的订单、乘客或记录需要由相应任务产生；单任务运行不会补造这些前提。

正式评分以完整场景为单位。程序评分检查状态与轨迹，语义判断由独立裁判完成。`program-only` 保留需要裁判的未判项。缺失必要证据会报告测量错误。

## 独立评分

可以对保存的证据重新评分：

```bash
PYTHONPATH=src:scripts .venv/bin/python scripts/score_scenario.py \
  --report results/某次运行/scenes/book_club_meetup/report.json \
  --scenario results/某次运行/scenes/book_club_meetup/scenario.json \
  --output results/某次独立评分
```

默认按需调用裁判；加 `--program-only` 只执行程序评分。评分写入新目录，原始证据保留。保存的裁判结果通过证据校验值关联对应输入。

注册任务的分数齐全即为评分完成，命令退出码为 0。可选系统写入历史等辅助审计缺失只影响 `metrics_complete`，不阻止任务评分完成。裁判调用失败或必需 checkpoint 证据缺失仍保留未判状态，不能当作业务失败计零分。

三个模拟器的完整评估使用[评估与 SFT 操作流程](collection-training.md#评估流程)中的 `bash osnative experiment`，自动完成采集、评分和统计，输出到同一个实验总目录。各阶段也可通过 `pool`、`score-pool`、`stats` 单独运行。中断后使用原输出目录及 `--resume`；续跑检查任务、模型配置和保存的证据。程序评分根据当前条件计算，局部裁判仅复用输入和配置一致的请求缓存。比较不同任务规则或裁判配置时使用独立实验目录。

## 模型轨迹

评测报告描述任务执行和结果；模型请求、响应与会话记录保存在 runtime 状态目录。每次调用和重试单独保存，失败、未完成或无法解析的记录也保留原始数据与状态。

```bash
.venv/bin/python scripts/export_training.py --archive runtime/.state/training --output results/paired-001
.venv/bin/python scripts/export_sft.py --records results/paired-001/raw_steps.jsonl --output results/sft-001
```

所有导出目录使用新路径。原始导出保留全部尝试，能解析的输出与该次真实请求配对。SFT 准备导出将解析结果组织成训练输入与目标格式，后续 pipeline 可根据原始记录、状态和来源信息改写或筛选。

可选 `--run results/run-001` 将已保存运行的场景、调用索引和评分作为 metadata 附加到记录；评分不控制记录是否导出。运行时可用 `--output results/run-001` 指定这一目录，也可以使用已有运行目录。

主产物 `records.jsonl` 保留每条输入记录及全部原始材料。可解析时，`native_example` 提供 Chat Completions 的消息与助手输出，或 Responses 原生 instructions、input、tools、output；无法规范化时为 `null`，原始记录仍保留。质量筛选、改写和数据集划分由后续 pipeline 完成；划分训练与评测数据时，应以完整场景为单位保留共享状态边界。详细格式与训练框架转换见 [runtime 说明](../../runtime/README.md)。
