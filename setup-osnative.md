# OS-native Agent：配置与运行

本指南说明安装、模型配置、启动和评测。所有命令在仓库根目录执行。

支持 Linux x86_64 与 KVM（发行版不限，Ubuntu 24.04 等 Ubuntu/Debian 自动安装系统包）；物理机、开启嵌套虚拟化的云主机和 WSL2 都可以。单台手机建议至少 4 核、8 GB 内存、40 GB 可用磁盘。默认模拟器编号为 `emulator-5554`。选购服务器和并发规划见[服务器与并发](docs/guide/server.md)；买之前或装好后运行 `bash osnative doctor --workers N` 检查。

## 1. 安装

```bash
git clone https://github.com/FreedomIntelligence/OSNativeAgent.git
cd OSNativeAgent
bash osnative setup
```

安装器准备 Android SDK、Python、Node 和 Agent runtime，并从源码构建缺少的 App。按提示安装系统依赖并接受 Android SDK 许可证；首次构建还会下载 Gradle、Maven 依赖及 App 所需的 SDK platform。

仓库发布 App 源码，不分发 APK。安装器在本地构建 17 个 benchmark/Agent APK（包括 4 个 PhoneWorld 衍生 App）以及额外的 Email App；Files 和 Photos 来自系统镜像。首次准备手机时安装这些 App；已装齐的手机跳过构建和安装。源码修改后用 `bash osnative start --prepare-only --build-apps` 显式重建并安装。

编辑自动生成的 `.env`：

```dotenv
OPENAI_API_KEY=你的密钥
OPENAI_BASE_URL=你的模型服务地址
OPENAI_MODEL=你的模型名称
OPENAI_API_FORMAT=chat_completions
OSA_OBSERVATION_MODE=text
OSA_MODEL_MAX_OUTPUT_TOKENS=16384
```

`OPENAI_API_FORMAT` 可选 `chat_completions` 或 `responses`，应与服务支持的 API 一致。`text` 只提供 UI 树和结构化文本；`hybrid` 增加图片，需要支持图片与工具调用的模型。需要指定推理强度时可加 `OSA_MODEL_REASONING_EFFORT=low`；支持 `off`、`minimal`、`low`、`medium`、`high`、`xhigh`，不设置则使用服务默认值。是否支持该参数由模型服务决定。

安装器会保留已有 `.env`。配置文件应使用 `0600` 权限。安装阶段不启动模型请求；下载失败时修复网络后重新运行 `setup`。

安装后可用 `bash osnative check` 验证工具、固定 SDK 与 KVM，不启动设备或调用模型。评估的一键入口直接使用 `.env` 中的模型设置，父终端继承的模型默认值不会覆盖它；预览会显示实际模型、接口、观察模式及预算。

## 2. 实验配置

`.env` 配置服务连接和默认模型；[experiments/default.json](experiments/default.json) 配置实验。可以复制为单独的配置文件：

```bash
cp experiments/default.json experiments/my-experiment.json
```

```json
{
  "serial": "emulator-5554",
  "deployment": "ondevice",
  "agent_model": null,
  "user_model": null,
  "scoring": "full",
  "validation": "standard",
  "output_root": "results"
}
```

`agent_model` 为主 Agent 指定模型；`null` 表示继承 `.env`。`user_model` 独立配置模拟用户，`null` 表示使用模拟器默认值。`scoring` 可选 `full`、`program-only`、`none`。默认 `validation: standard` 检查连接、开机与必要 App。

主 Agent 的 API 格式与模拟用户独立；模拟用户默认使用 Chat Completions。

```bash
# 查看生效配置，不显示密钥或调用模型。
bash osnative config --config experiments/my-experiment.json

# 模型连接修改后，在设备空闲时重启 runtime。
bash osnative start --config experiments/my-experiment.json --restart-runtime
```

启动与评测使用同一份 `--config`。命令行选项优先于 JSON，例如 `--model 模型名称`、`--scoring none`、`--output results/my-run`。普通 `start` 可以复用运行中的 runtime；修改模型后使用 `--restart-runtime`。

配置详情见 [experiments/README.md](experiments/README.md)。

## 3. 启动并输入任务

```bash
bash osnative start
# 无桌面服务器：bash osnative start --headless
```

看到 **Ready** 后，在手机里打开 OS-native Agent，启用 Agent，输入任务，例如“打开日历，告诉我今天有哪些安排”。

另开终端查看活动：

```bash
bash osnative watch
```

`watch` 只读日志，Ctrl+C 关闭查看器。`start` 会初始化 Agent 的任务状态，应在设备空闲时运行；产品 App 数据保留。

其他模拟器可用 `start --serial emulator-5556 --avd 你的AVD名`，评测时使用同一 `--serial` 或配置文件。默认使用手机端 runtime；首次启动会安装，后续启动复用并同步模型配置。需要电脑端 runtime 时，在实验配置中明确设 `deployment: host`。每台手机各自运行独立 runtime，三 worker 共用的请求限速通过 ADB reverse 接入手机。

### 手机端 runtime

已部署手机端 runtime 的设备使用以下命令同步 `.env` 并启动。修改模型、地址、API 格式、观察模式或推理参数后，在设备空闲时再次运行：

```bash
.venv/bin/python scripts/android/runtime_ondevice.py initialize \
  --serial emulator-5554 --sync-model-env
```

同步会替换手机端的模型设置，未配置的推理强度和温度恢复为服务默认值。手机端不继承 host runtime 的模型配置；重新部署会保留已有手机配置。

也可以直接切换手机端的 API 协议和观察模式，无需重新构建 APK：

```bash
.venv/bin/python scripts/android/runtime_ondevice.py initialize \
  --serial emulator-5554 --model-api openai-responses \
  --observation-mode text --restart-runtime
```

`openai-completions` 对应 Chat Completions，`openai-responses` 对应 Responses。直接指定的设置保存在手机端；再次同步 `.env` 时以文件中的设置为准。

使用 `config` 代替 `initialize` 只保存配置；之后运行 `initialize --serial emulator-5554 --restart-runtime` 应用到已运行的 runtime。可加 `--env-file .env.ondevice` 使用单独的私有配置文件，并对该文件设置 `chmod 600 .env.ondevice`。完整部署入口见 [脚本说明](scripts/README.md)。

## 4. 运行单个任务

T025 是读书会场景中的“双床住宿预订与保持”：

```bash
.venv/bin/python run_task.py --task T025 --dry-run
.venv/bin/python run_task.py --task T025
```

也可以指定任务文件：

```bash
.venv/bin/python run_task.py \
  --task benchmark/scenarios/book_club_meetup/tasks/T025/task.json
```

`--dry-run` 显示运行计划，不连接设备或模型。实际执行会初始化所属场景，调用 Agent 和模拟用户，并保留场景的环境变化。单任务记录执行轨迹；正式场景成绩需要运行完整场景。存在跨任务前提时，单独运行可能因前提缺失而失败。

## 5. 运行完整场景

读书会场景包含共享状态和时间线上的 6 个任务：

```bash
.venv/bin/python run_benchmark.py --scene book_club_meetup --dry-run
.venv/bin/python run_benchmark.py --scene book_club_meetup
```

默认 `full` 评分会按需调用独立裁判。其他模式为：

```bash
# 收集执行记录，不评分。
.venv/bin/python run_benchmark.py --scene book_club_meetup --scoring none

# 只做程序评分，不调用裁判。
.venv/bin/python run_benchmark.py --scene book_club_meetup --scoring program-only
```

`program-only` 将需要语义裁判的项目保留为未判。使用自定义配置时加 `--config experiments/my-experiment.json`。

## 6. 运行完整 benchmark

使用一键流程完成手机准备、采集、独立评分和统计：

```bash
# 默认一台模拟器；预览不启动设备或调用模型。
bash osnative experiment --output results/evaluation/model/run-001 --dry-run
bash osnative experiment --output results/evaluation/model/run-001

# 选择三台独立模拟器，任务集仍为 16 场景、88 题；--workers 可取 1–64。
bash osnative experiment --workers 3 --output results/evaluation/model/run-002

# 中断后保持相同配置、worker 数量和目录恢复。
bash osnative experiment --workers 3 --output results/evaluation/model/run-002 --resume
```

环境准备自动创建或复用所选 AVD，已安装的 App 直接复用。采集阶段只连接 runtime 并检查在线状态与必要包；每个场景重置自己的初始数据。默认每台手机配置 3 GB 内存、4 个 CPU 核、32 GB 虚拟数据分区（实际占用约 6 GB）；可用 `OSNATIVE_PHONE_MEMORY_MB`、`OSNATIVE_PHONE_CORES` 调整，冷启动时生效。手机依次启动并通过健康检查，全部就绪后才派发场景，每台串行执行完整场景。模型服务暂时不可用（TRANSPORT、SERVER、TIMEOUT 等）且手机健康时，该场景自动从 RESET 重跑，默认最多 2 次，每次尝试都保留。

每次实验使用新的总目录，包含 `devices/`、`capture/`、`scores/`、`statistics/`；进度见 `status.json` 和 `capture/queue.json`，完成后看 `statistics/report.md`。Ctrl+C 中断后保留已有证据并释放本次管理的 runtime，模拟器保持开机。续跑会检查有效模型、参数及来源；更换模型时使用新目录。

直接使用 `.venv/bin/python run_benchmark.py` 可在一台已准备好的设备上运行全套，结果默认写入 `results/osnative-模式-时间戳/`。SFT 使用独立训练任务集和 `--purpose sft`，详细流程见[评估与 SFT](docs/guide/collection-training.md)。

设备掉线、World 操作失败或必要证据不完整会单独报告。任务失败与环境错误分别记录。产物说明与独立评分见 [运行与结果](docs/guide/benchmark.md)。

## 轨迹与模型记录

`runtime/.state/sessions/` 保存会话，`runtime/.state/runs/` 保存脱敏后的工具与事件轨迹。模型 API 请求和响应保存到 `runtime/.state/training/YYYY-MM-DD/`，每次调用与重试单独记录，包括失败、未完成和无法解析的尝试。消息、工具定义和请求内嵌图片随请求保存；远程图片 URL 仍需保持可用或单独归档。

存档格式、导出与训练数据准备见 [runtime 说明](runtime/README.md)。

## 相关指南

- [实验配置](experiments/README.md)：覆盖顺序、评分与审计。
- [架构与代码](docs/guide/code-map.md)：Android Adapter、runtime、环境与评测。
- [排障](docs/guide/troubleshooting.md)：KVM、设备、网络与 Gradle。
- [配置与 App 集成](docs/guide/integration.md)：观察模式、App 注册、能力接口与构建。
- [任务目录](benchmark/README.md)：场景、委托、动态变化和评分。

安装与运行需要完整仓库，包括 Android App、任务目录和 TypeScript runtime。APK 身份见 [apks/manifest.json](apks/manifest.json)，runtime 依赖见 [runtime/pnpm-lock.yaml](runtime/pnpm-lock.yaml)。
