# 架构与代码导航

OS-native Agent 由 Android Adapter 和持续运行的 Agent runtime 组成。环境 App、World 控制与评测器负责提供和测量任务环境。

## Android Adapter

[apps/osagent/](../../apps/osagent/) 提供系统集成、公开能力发现与执行。Kotlin 实现位于 `app/src/main/kotlin/org/osnative/agent/`：

| 目录 | 职责 |
|---|---|
| `core/`、`runtime/` | Agent 状态与 runtime 连接 |
| `monitor/`、`notifications/` | OS 状态变化与通知 |
| `appfunctions/`、`systemtools/` | AppFunctions 与系统能力发现 |
| `broker/`、`security/` | 工具执行、权限、确认与审计 |
| `gui/` | Accessibility 观察与操作 |
| `ui/`、`assistant/` | 用户界面与助手交互 |

## Agent runtime

Runtime 负责模型请求、工具调用、Session 保存、Memory 和事件续接。装配入口为 [start.mjs](../../runtime/start.mjs) 与 [profile 配置](../../runtime/profile/cordis.yml)。主要实现位于 [dsh-osnative/src/](../../runtime/dsh-osnative/src/)：

| 文件 | 职责 |
|---|---|
| `index.ts`、`client.ts`、`link.ts` | runtime 接入与 Android 链路 |
| `sessions.ts`、`session-router.ts` | Session 与请求、事件路由 |
| `tasks.ts`、`event-triage.ts`、`monitor-recovery.ts` | 任务、事件续接与监控恢复 |
| `tools.ts`、`capabilities.ts`、`invoker.ts` | 模型可见工具、能力发现与调用 |
| `memory.ts` | Memory 存储与检索 |
| `authorization.ts`、`trajectory.ts` | 授权与轨迹记录 |

[dsh-osnative/skills/](../../runtime/dsh-osnative/skills/) 提供运行时加载的能力说明；`SKILL.md` 及其相对引用资源属于运行包。依赖版本见 [package.json](../../runtime/package.json) 与 [pnpm-lock.yaml](../../runtime/pnpm-lock.yaml)。

默认部署在[手机端](../../runtime/ondevice/)。需要主机端部署时，使用 `bash osnative start --deployment host`。会话与轨迹格式见 [runtime 说明](../../runtime/README.md)。

## 环境与 World 控制

[apps/](../../apps/) 提供环境 App 的 UI、业务状态和公开能力。[contracts/](../../apps/contracts/) 定义能力接口。[apks/manifest.json](../../apks/manifest.json) 记录参考安装包身份，[附加应用清单](../../apks/additional-apps.json) 声明 Email。仓库只提供源码，APK 在本地构建。安装器从源码构建缺少的 App，启动时验证并复用本地 Gradle 产物，源码修改后可显式重新构建。

[src/osnativeworld/world/](../../src/osnativeworld/world/) 和评测中的 World adapter 负责初始化、环境变化投递和结果读回。这些接口由 evaluator 使用；Agent 通过公开 App 和 OS 能力观察、操作环境。

评测器针对配套 App 的业务结构实现初始化与评分。接入其他 App 时，需要适配相应的环境控制、公开能力和结果证据。

## 任务与评测

[run_task.py](../../run_task.py) 运行单个任务，[run_benchmark.py](../../run_benchmark.py) 运行完整场景或全部场景。两个入口共用 [scripts/run_osnative_benchmark.py](../../scripts/run_osnative_benchmark.py)，由 [run_osnative_scenario_v2.py](../../src/osnativeworld/benchmark/run_osnative_scenario_v2.py) 执行场景，并通过 [scripts/score_scenario.py](../../scripts/score_scenario.py) 评分。

[benchmark/suite.json](../../benchmark/suite.json) 索引场景；每个 `scenario.json` 引用初态、用户资料、World 事件及任务文件。[bundle.py](../../src/osnativeworld/benchmark/bundle.py) 读取并组合这些定义。每个任务目录包含：

| 文件 | 内容 |
|---|---|
| `task.json` | 标签、任务窗口与文件引用 |
| `events.json` | 用户委托、修改与关联事件 |
| `scoring.json` | 可执行条件、业务检查与证据要求 |
| `README.md` | 从配置生成的任务说明 |

场景中的多项任务共享手机状态和时间线，因此正式评测按完整场景执行和采证。设备、模型、评分与输出位置由 [experiments/](../../experiments/README.md) 配置。

其他 baseline 的适配位于 [runtimes/](../../src/osnativeworld/runtimes/)。它们使用各自的控制器、依赖与 Agent 状态，连接共同的环境及评测服务。

## 扩展入口

| 目标 | 起点 |
|---|---|
| 理解持续任务管理 | Android `monitor/` 与 runtime `sessions.ts`、`tasks.ts` |
| 扩充公开原生能力 | Android `appfunctions/`、`systemtools/` 与 runtime 能力投影 |
| 调整模型配置 | `.env` 与 runtime profile；见[配置与集成](integration.md) |
| 接入 App | `bash osnative apps --help`；见[配置与集成](integration.md) |
| 运行评测 | [运行与结果](benchmark.md) |

Python 安装配置位于 `pyproject.toml`；`src/` 保存 Python 实现。运行时需要保留完整仓库，包括 `scripts/`、`benchmark/`、`apps/` 和 `runtime/`。

变更工具语义、App 行为、采集或评分逻辑时，应运行相关检查并记录对应的代码与安装包身份，以保持结果可复现。
