# 脚本参考

## 保留与发布范围

Python 脚本是项目源码；是否发布取决于用途，不能按 `.py` 后缀统一忽略。

| 目录 | 用途 | Git 管理 |
|---|---|---|
| `scripts/` 根目录 | 安装、启动、设备初始化、评测、评分、结果统计、轨迹查看、SFT 导出，以及这些入口共享的模块 | 保留并提交 |
| `setup/` | 固定版本 Android SDK 安装与许可证检查 | 保留并提交 |
| `android/` | 手机端 runtime 打包、部署和操作 | 保留并提交 |
| `phoneworld/` | App 数据库只读诊断 | 保留并提交 |
| `checks/` | 可选设备、baseline、动态搜索、测量契约和 App bundle 检查 | 保留并提交 |
| `demos/` | 邮件搜索与邮件事件时间线示例 | 保留并提交 |
| `local/` | README 绘图、一次性历史实验审计等本地工程辅助脚本 | 本地保留，Git 忽略 |

`local/` 当前保存 `render_readme_assets.py` 和 `audit_delivery_clock_impact.py`。
README 使用的已生成图片仍在 `docs/assets/` 发布。`export_benchmark.py` 用于导出可运行源码，继续保留。
`review_scenario_evidence.py` 的函数被评分工具导入，也必须保留。

根目录中被 `osnative`、`run_task.py`、`run_benchmark.py` 调用的入口和共享模块保持路径稳定；
`verify_android_health.py` 是模拟器启动时的必需检查，同样保留在根目录。
`__pycache__/`、`*.pyc`、虚拟环境和 `results/` 等生成文件由 `.gitignore` 忽略。
给已跟踪文件添加忽略规则不会自动从远程删除；本次以普通提交移除绘图脚本的旧路径，历史提交保留。

完整评估和 SFT 采集使用 `bash osnative experiment`，默认一个 worker，可用 `--workers 3` 选择三个；模型配置、设备初始化、输出目录和恢复方法见[评估与 SFT 操作流程](../docs/guide/collection-training.md)。本页列出可单独使用的底层命令。

安装与启动使用 `bash osnative setup`、`bash osnative start`。评测使用根目录的 `run_task.py` 和 `run_benchmark.py`。本目录提供这些入口调用的工具及独立诊断、评分命令。

任务定义见 [benchmark/](../benchmark/README.md)，完整流程见 [配置与运行](../setup-osnative.md)。

| 用途 | 脚本 |
|---|---|
| 主机工具、SDK 与 App 安装材料 | `setup_osnative_host.sh`、`setup/install_android_sdk.py`、`setup/check_sdk_licenses.py`、`setup/android-sdk.lock.json`、`prepare_phone_artifacts.py`、`osnative_apps.py` |
| 模拟器、App 安装与 Agent 连接 | `avd_config.py`、`prepare_worker_avds.py`、`prepare_worker_phones.py`、`start_osnative.py`、`start_emulator.sh`、`install_apks.sh`、`initialize_agent.sh`、`pair_agent.py`、`runtime_target.py` |
| 实验配置、运行、初始化与进度 | `experiment_config.py`、`run_worker_pool.py`、`run_osnative_benchmark.py`、`init_osnative_phone.py`、`osnative_progress.py`、`osnative_diagnostics.py` |
| 完整评估与 SFT 流程 | `run_experiment.py`，入口 `bash osnative experiment` |
| 基础数据、权限、系统 App 与 World 控制 | `provision_product_baseline.py`、`provision_agent_permissions.py`、`provision_app_boundary.py`、`provision_preinstalled_launchers.py`、`provision_system_app_baseline.py`、`worldctl.sh` |
| 手机端 runtime 打包与部署 | `android/package_runtime_ondevice.sh`、`android/deploy_runtime_ondevice.sh`、`android/runtime_ondevice.py` |
| MobileWorld GUI 依赖、键盘与控制器 | `setup_mobileworld_gui.sh`、`setup_mobileworld_device.py` |
| MobileClaw 手机助手、GUI 路由与通知检查 | `checks/verify_mobileclaw_native.py`、`checks/verify_mobileclaw_gui_routing.py`、`checks/verify_mobileclaw_notifications.py` |
| 设备、动态搜索与证据字段检查 | `verify_android_health.py`、`checks/verify_benchmark_device.py`、`checks/verify_dynamic_search.py`、`checks/verify_measurement_contract.py` |
| 评分与证据审阅 | `judge_config.py`、`score_worker_pool.py`、`score_scenario.py`、`score_saved_batch.py`、`score_saved_tasks.py`、`score_rubrics.py`、`review_scenario_evidence.py` |
| 已保存结果的分类、事件与资源统计 | `summarize_results.py`，入口 `bash osnative stats` |
| PhoneWorld App 数据库只读诊断 | `phoneworld/{mqq,mdidi,mweibo,mgaode}_readout.sh` |
| 全量模型记录、配对与 SFT 准备导出 | `scripts/export_training.py`、`scripts/export_sft.py` |
| 已保存任务结果与模型轨迹只读验收 | `inspect_trajectory.py` |
| 设备原始轨迹归档与按任务导出 | `export_trajectories.py`（复用 `trajectory_bundle` / `trajectory_sft`） |
| 本地 HTML 轨迹浏览 | `view_trajectory.py`（单批模型记录）；`build_trajectory_viewer.py`（多模型、Session 对话及逐次完整请求） |
| 结果迁移与源码导出 | `make_run_portable.py`、`export_benchmark.py` |
| 邮件搜索与事件时间线示例 | `demos/email_search_demo.py`、`demos/email_world.py` |

MobileWorld GUI 的运行器为 `src/osnativeworld/benchmark/run_androidworld_gui_scenario_v2.py`，策略为 `mobileworld_general_e2e`。MobileClaw 的运行器为 `src/osnativeworld/benchmark/run_mobileclaw_native.py`。这些 baseline 需要各自的上游依赖、控制器、手机助手和环境检查。

### 查看已保存的模型轨迹

先用已有导出器归档设备上的完整 HTTP 请求、响应和 Session 日志；设备重建前完成导出：

```bash
python scripts/export_trajectories.py --capture results/evaluation/<model>/<run>/capture
python scripts/build_trajectory_viewer.py \
  --bundle results/trajectories/<model>/<run> \
  --output results/trajectory-viewer/<new-name>
```

`--bundle` 可以重复，合并多个模型和场景。可附加 `--source-snapshot <冻结源码目录>`，展示该次运行的 Skill / 主提示词全文及相对快照 Git HEAD 的 diff（不是论文版本 diff）。输出目录必须尚不存在，防止覆盖此前查看页。

直接在浏览器打开输出的 `index.html`，无需服务器、构建工具或外部资源。也可用 `python -m http.server 8765 --bind 127.0.0.1 --directory results/trajectory-viewer/<new-name>`。整个输出目录可搬走；原始来源路径仅作追溯，不影响离线阅读。

页面支持模型/场景、任务、Session、轮次、消息类型和正文搜索。时间线保留 user、assistant、tool call、tool result、唤醒上下文和运行事件；同一消息 ID、相同正文的 inbox/user 双重记录合并显示并保留两个来源，不合并独立发送的相同文本。任务筛选按已有 Session 映射，一条 Session 可对应多个任务。

“模型请求”逐次展示原始 HTTP 请求里的 messages、tools、参数及响应，包含失败尝试；不使用 SFT 成功样本筛选。工具回执按 Session 和 call ID 配对。导出器校验 request SHA256 和调用覆盖，不重跑模型、不重评分。顶部 token 沿用源 statistics.json，单次 usage 未返回时显示未知。中断且尚未评分的 capture 也可查看：任务显示“未评分”，token 直接从已捕获的请求账本统计，失败调用用量未知时仍保留缺口；不生成或补写原始成绩。

本地查看页包含原始模型上下文；迁移时复制整个目录。当前四组入口为 `results/trajectory-viewer/rerun-v7/index.html`。

修改 App 状态的检查应在空闲设备上运行。`--live` GUI 探测和语义评分可能调用模型；选项见对应脚本的 `--help`。

## 设备选择

设备选择优先级为 `--serial`、实验 JSON、默认 `emulator-5554`。启动与评测使用同一设备配置。

```bash
bash osnative start --serial emulator-5556 --avd My_API37_AVD --headless
.venv/bin/python run_benchmark.py --scene book_club_meetup \
  --serial emulator-5556 --dry-run
```

`--avd` 选择需要启动的已有 AVD；在线设备直接复用。用 `emulator -list-avds` 查看可用名字。自动启动支持 API 37 模拟器的有效偶数端口。手机端 runtime 使用 `android/` 下的独立部署命令。

安装、初始化和设备检查使用 `--serial`。PhoneWorld 只读诊断使用 `ADB_SERIAL`：

```bash
ADB_SERIAL=emulator-5556 bash scripts/phoneworld/mqq_readout.sh all
```

一个 host runtime 连接一台 Android 设备。切换设备前，停止绑定原设备的 runtime。

服务端口 `37437` 用于 Android 连接，`37438` 用于本机控制。手机端部署中的 `127.0.0.1:5555` 是手机自身的本地 ADB 端点。

## 离线验证

已完成评分后，一次输出总体和六类任务成功率、相关事件分组、逐场景调用与 token 用量，以及逻辑用户请求数：

```bash
bash osnative stats --summary results/review-001/summary.json \
  --output results/statistics-001
```

若输入是 `score-pool` 的汇总，增加 `--run results/capture-001` 指向原采集目录。省略 `--summary` 时使用本地 `results/index.json` 中的汇总入口。输出目录必须是新目录，包含 `report.md`、`statistics.json` 和 CSV；命令只读取已有证据，不调用模型或设备。

有效用量记录中的可选缓存字段缺省或为 null 时按 0 计算。失败调用返回的用量仍计入消耗；没有返回有效输入、输出用量的请求单列为未知。已报告 token 均值与完整 token 均值分别输出。调用数沿用场景报告的记录单位，HTTP 内部重试另属传输层。首次交付成功率需要独立窗口评审，不能从最终任务分数推算。

统计产物保存到被 Git 忽略的 `results/`。

自动测试不连接 Android 或模型服务：

```bash
.venv/bin/python -m pip install pytest
.venv/bin/python -m pytest -q
```

Runtime 组件测试见 [runtime 说明](../runtime/README.md)。

模型记录导出后，可核对任务谓词、来源 SHA256、请求与响应原始材料、工具回复配对、图片输入和服务实际返回的 reasoning：

```bash
.venv/bin/python scripts/inspect_trajectory.py --run results/run-001 \
  --records exports/raw-001/raw_steps.jsonl --task T044 \
  --output results/inspection-001.json
```

输出文件必须是新文件；省略 `--output` 时写到终端。验收不会修改、筛选或去重记录，也不调用设备或模型。任务业务检查与 Agent 执行错误分别报告；单任务验收不产生完整场景的正式分数。Reasoning 只报告格式和长度，原内容仍保存在导出的记录中。

## App bundle 接入检查

新增 App 的声明可用离线校验器检查，不连接设备。它统一领域、工具和 World 引用，允许不同前端布局与功能子集；结果不代表 APK 或 GUI 行为已验收。

```bash
uv run --extra app-bundles python scripts/checks/validate_app_bundle.py apps/bundles/email-demo/bundle.json --json
```

说明见 [bundle 契约](../apps/contracts/bundles/README.md)和 [Email 双前端样板](../apps/bundles/email-demo/README.md)。

邮件搜索运行例子：`demos/email_search_demo.py` 提供 seed、put、search 与本地 POST /search。运行 `python scripts/demos/email_search_demo.py --help` 查看选项，源码见[搜索实现](../src/osnativeworld/email_search.py)。
