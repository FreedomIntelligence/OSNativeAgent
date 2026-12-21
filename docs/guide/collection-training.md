# 评估与 SFT 操作流程

从仓库根目录使用 `bash osnative experiment`。默认准备并启动一个模拟器，使用 `--workers 3` 可选择三个；每个 worker 在自己的手机上串行执行完整场景。安装环境见 [配置与运行](../../setup-osnative.md)。

## 模型配置

在私有 `.env` 中配置 `OPENAI_MODEL`、`OPENAI_BASE_URL`、`OPENAI_API_KEY` 和 `OPENAI_API_FORMAT`。文本观察使用 `OSA_OBSERVATION_MODE=text`；混合观察需要模型支持图片。`OSA_MODEL_MAX_OUTPUT_TOKENS` 设置每次请求的输出上限，实验配置的 `turn_timeout_s` 设置每个逻辑 Agent 回合的时限。

`experiment` 和 `pool` 可用 `.env` 的 `OSNATIVE_TURN_TIMEOUT_S=3600` 将回合预算覆盖为 60 分钟，包括工具执行和等待用户回复。预算会写入每个 worker 配置和实验登记；修改后使用新实验目录。`OSNATIVEWORLD_USER_AGENT_TIMEOUT` 另行设置用户模拟器每次 HTTP 请求的等待时限，不等同于回合预算。

一键流程及 `pool` 使用仓库 `.env` 中的模型设置，清除父进程继承的模型默认值，再应用实验 JSON 的显式 `agent_model`、`user_model`。预览会显示实际生效的模型、观察模式和预算，登记文件保存这些设置及服务地址，密钥只传给子进程。没有 `.env` 时允许使用进程环境配置。

比较 DeepSeek、GLM 等 Agent 时，分别使用新的实验目录，并固定用户模拟器、裁判、任务、观察模式和预算。用户模拟器使用 `OSNATIVEWORLD_USER_AGENT_*`，裁判使用 `OSNATIVE_JUDGE_*`；未单独配置的服务地址和 key 会继承 Agent 服务。模型或关键参数变化后使用新目录，不能续跑旧实验。

## 输出目录

每个模型的每次实验只有一个总目录，内部按阶段存放：

```text
results/
  evaluation/glm/run-001/
    experiment.json       实际模型、配置及步骤登记
    status.json           当前阶段与完成状态
    devices/              手机准备报告（复用或首次安装）
    capture/              完整场景、队列、原始证据及 worker 调用归档
    scores/               逐任务评分与裁判缓存
    statistics/           统计报告、JSON 和 CSV
  training/deepseek/run-001/
    experiment.json
    status.json
    capture/              训练场景执行及其程序评分
    material/             原始调用导出与可解析的训练素材
    dataset/              筛选后的 train、validation、test JSONL
```

目录中的模型标签便于整理；实际调用哪个模型以 `.env`、实验配置和登记内容为准。每次新实验使用尚不存在的目录。采集失败的不同 attempt 位于 `capture/attempts/<场景>/`，旧证据保留。

## 评估流程

先预览，确认 worker 数量、16 个场景、88 个任务和实际模型配置。预览不创建目录、不启动设备、不调用模型：

```bash
bash osnative experiment --output results/evaluation/glm/run-001 --dry-run
```

实际运行使用同一个入口：

```bash
bash osnative experiment --output results/evaluation/glm/run-001
```

默认使用 [workers.1.example.json](../../experiments/workers.1.example.json)，设备为 `emulator-5554`。三个 worker 使用 [workers.3.example.json](../../experiments/workers.3.example.json)：`osnative-worker-0/1/2`，设备为 `emulator-5554/5556/5558`：

```bash
bash osnative experiment --workers 3 --output results/evaluation/glm/run-001 --dry-run
bash osnative experiment --workers 3 --output results/evaluation/glm/run-001
```

环境准备和采集相互独立。环境阶段检查或创建 AVD，并开机；已安装所需 App 的手机直接复用，跳过 APK 构建、安装和完整 APK 校验。新手机或 App 缺失时才进入首次安装，结果记录在 `devices/<worker>.json`。采集阶段仅连接独立 runtime、检查设备在线和所需包是否存在，不构建或安装 App；检查结果保存在 `capture/workers/<worker>/device-ready.json`，全部通过才派发场景。每个场景会重置和回读自己的初始数据。进程退出后停止本次管理的 runtime，模拟器保留。

本仓库使用固定的 API 37 SDK 和独立 AVD。AndroidWorld 使用默认关闭的 [首次 App 准备开关](https://github.com/google-research/android_world/blob/main/minimal_task_runner.py)；MobileWorld 将 [环境管理和评测命令分开](https://github.com/Tongyi-MAI/MobileWorld/blob/main/src/mobile_world/core/cli.py)。

流程依次执行采集、独立评分和统计。采集配置为 `scoring: none`，裁判在评分阶段单独调用；所有阶段完成后读取 `statistics/report.md`。任一阶段未完成时停止，不把未判题目计成业务失败，也不继续发布完整统计。`--scene home_repair` 可先跑一个完整场景；更换场景范围属于新实验。

`--worker-config path/to/workers.json` 可选择自己的 AVD 和端口。每台手机有独立的状态、Session、Memory 与原始调用目录。默认每台手机直接调用模型服务，不启用共享限流；队列只负责将完整场景分给空闲手机、保存 attempt 和续跑。服务明确要求跨进程配额时，自定义配置仍可显式设置 `rate_limit`；续跑历史限流批次需要保留原配置。

修改 `.env` 后跑 DeepSeek 时，使用另一个目录，例如 `results/evaluation/deepseek/run-001`。以登记的参数比较结果，运行中的实验不修改配置。

## 中断与续跑

保持模型、配置、任务、worker 数量及代码一致，使用原总目录恢复。三台实验恢复时同样保留 `--workers 3`：

```bash
bash osnative experiment --output results/evaluation/glm/run-001 --resume
```

明确重跑采集失败的场景时增加 `--retry-failed`；允许补评缓存中的裁判调用错误时增加 `--judge-retries 2`。这些选项不会覆盖原 attempt 或重评已完成的 pass、fail 结论。

```bash
bash osnative experiment --output results/evaluation/glm/run-001 \
  --resume --retry-failed --judge-retries 2
```

采集与评分各自校验来源及产物哈希，已完成部分直接复用。修改模型、接口、预算、观察方式、用户模拟器或工作配置会拒绝续跑；密钥轮换不改变模型身份。已完成的统计及数据集导出也校验文件哈希。

离线导出中途失败时，续跑会将未完成文件保存在 `incomplete-exports/` 后重新导出，复用已完成的采集与评分。

## SFT 流程

训练使用独立任务集。现有 88 题属于评测集，`prepare-sft` 默认排除评测数据；显式加入评测记录时也只进入 test。仓库接收外部生成器提供的场景、任务卡和用户世界文件，当前不生成新的任务内容。

外部来源清单使用以下结构，引用路径相对于清单目录：

```json
{
  "protocol": "osnative.training_tasks.v1",
  "dataset_role": "training",
  "user_fixture": "user-world.json",
  "scenarios": [{
    "id": "training_scene_001",
    "template_id": "my_template",
    "path": "scenarios/training_scene_001.json",
    "cards": "cards/training_scene_001.json"
  }]
}
```

任务卡文件为 `{"tasks": [...]}`，至少包含唯一的 `task_id` 和 `app_bindings`。训练任务 ID 不能复用评测 ID，场景与用户世界的 fixture ID 必须匹配。场景需有明确的 milestone predicates；当前训练评分支持场景 predicates、milestones、minefields，自定义 business checks 或 rubric 需要独立评分适配器。

先登记任务集，再预览 SFT 实验：

```bash
bash osnative training-suite --source results/generated/source.json \
  --output results/training/tasksets/set-001

bash osnative experiment --purpose sft \
  --training-suite results/training/tasksets/set-001/suite.json \
  --output results/training/deepseek/run-001 --dry-run
```

确认后去掉 `--dry-run`。默认 [workers.training.example.json](../../experiments/workers.training.example.json) 使用一个 worker，`--workers 3` 选择 [workers.training.3.example.json](../../experiments/workers.training.3.example.json)。配套 [training.example.json](../../experiments/training.example.json) 设置 `program-only`，在采集时写入训练场景的评分。随后自动导出素材、筛选和划分数据集；无需评测裁判调用。

默认 `--reasoning answer` 只训练普通助手输出和工具调用；需要监督服务实际返回的明确思维文本时使用 `--reasoning think`。隐藏思维、摘要或加密内容不能当作完整推理文本。当前文本数据集转换器拒绝多模态样本，原始记录仍保留在 material 中。

素材导出保留全部尝试，包括失败、重试、辅助调用和未关联记录。最终数据集只选择来源可验证、完整捕获、属于训练集且整个场景全部任务成功的 Agent completion，按模板分组划分并去重。`dataset/manifest.json` 记录选中数、拒绝原因和划分；没有 train 样本时一键流程返回未就绪状态。

## 单独运行各阶段

手机已准备好时，`pool --start-workers` 只启动或连接设备及 runtime，缺失 App 会在派发场景前报错。首次准备手机可独立运行，不需要模型服务配置：

```bash
bash osnative prepare-phones \
  --config experiments/workers.3.example.json --output results/device-preparation/phones
```

明确更新 App 时使用 `bash osnative start --prepare-only --app-setup install --serial ... --avd ...`；从源码重建增加 `--build-apps`。

需要只处理已有材料时，直接使用对应入口：

| 步骤 | 命令 |
| --- | --- |
| 采集 | `bash osnative pool --config ... --output ... --start-workers` |
| 评估评分 | `bash osnative score-pool --run .../capture --output .../scores` |
| 统计 | `bash osnative stats --summary .../scores/summary.json --run .../capture --output .../statistics` |
| 导出素材 | `bash osnative collect-sft --run .../capture --output .../material` |
| 筛选数据集 | `bash osnative prepare-sft --collection .../material/collection.json --output .../dataset` |

评分后的训练 capture 才有可验证的成功标签。单独导出评测 capture 可用于检查轨迹；它不会自动成为训练数据。原始记录和训练格式见 [runtime 说明](../../runtime/README.md)。

运行结果与任务集放在被 Git 忽略的 `results/`，服务密钥保存在被 Git 忽略的 `.env`。
