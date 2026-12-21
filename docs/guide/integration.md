# 模型配置与 App 集成

首次安装见[配置与运行](../../setup-osnative.md)。本页介绍观察模式、App 注册、桌面入口与构建。所有命令在仓库根目录执行。

## 模型观察模式

在 `.env` 中设置 `OSA_OBSERVATION_MODE`：

| 模式 | 输入与工具 |
|---|---|
| `hybrid`（默认） | UI 树、图片与结构化工具结果。上下文保留最近三个含图片的工具结果，更早图片可用 `os_recall_images` 召回 |
| `text` | UI 树、结构化工具结果与节点操作。截图及图片召回不可用，模型请求中的图片以文字占位；图片原始记录保留 |

两种模式都需要支持工具调用；`hybrid` 还需要图片支持，`text` 无法读取仅存在于图片中的内容。修改模型或观察模式后，在设备空闲时重启 runtime：

```bash
bash osnative start --restart-runtime
# 无桌面服务器可加 --headless。
```

兼容 `OSA_MODEL_INPUT=text` / `text,image`。若与 `OSA_OBSERVATION_MODE` 同时设置，两项必须一致。

## 注册 App

准备 `my-app.json`：

```json
{
  "id": "my_demo",
  "display_name": "My Demo",
  "package": "org.example.demo",
  "apk": "build/my-demo.apk"
}
```

`apk` 可为绝对路径或相对描述文件的路径。注册时检查真实包名并记录 SHA-256，已有 benchmark/Agent App 不可覆盖；已登记 APK 应保持校验值一致。

```bash
bash osnative apps register my-app.json
bash osnative apps list
bash osnative apps install my_demo --serial emulator-5554
# 启动时安装全部已登记 App。
bash osnative start --registered-apps
```

本地注册表位于 `.agent/local-apps/registry.json`。安装使用 `adb install -r -t` 并保留 App 数据，普通启动入口由 Android 发现。提供原生工具需实现 `AppFunctionService`、manifest 元数据与参数/返回 schema；接口见 [App 合同](../../apps/contracts/) 与 [AppFunctionsRegistry](../../apps/osagent/app/src/main/kotlin/org/osnative/agent/appfunctions/AppFunctionsRegistry.kt)。用于 benchmark 的 App 还需实现环境初始化、结果读回及任务定义。

## 预装 App 启动入口

默认手机环境为 **18 个 benchmark App + Agent**。安装会隐藏明确名单中的预装 App Launcher 组件，保留 App 包和数据。保留范围包括 benchmark App、Agent、Settings、Launcher、Termux 和本地注册 App；用户安装的 App、名单外系统 App、键盘和控制器助手保留。准确范围见[入口配置脚本](../../scripts/provision_preinstalled_launchers.py)。

入口隐藏影响桌面和 `system_apps_list`，AppFunctions 与显式 Intent 仍遵循 Android 权限。隐藏状态保存在设备上；恢复使用终端输出的报告：

```bash
source "${OSNATIVE_SETUP_DIR:-$HOME/.local/share/osnative}/env.sh"
python scripts/provision_preinstalled_launchers.py --serial emulator-5554 --dry-run
python scripts/provision_preinstalled_launchers.py --serial emulator-5554
python scripts/provision_preinstalled_launchers.py --serial emulator-5554 \
  --restore .agent/audits/preinstalled-launchers-时间戳/report.json
```

报告记录变更与失败原因，恢复仅启用该报告中隐藏的组件。这些命令使用设备租约，不调用模型。`--keep-preinstalled` 跳过隐藏，保留已有入口状态：

```bash
bash osnative start --keep-preinstalled
```

直接安装的 `osnative-18` 和 `dynamicworld-13` profile 也默认隐藏入口，可用 `bash scripts/install_apks.sh --serial emulator-5554 --profile osnative-18 --keep-preinstalled` 跳过。恢复后需继续使用该选项来保留图标。评测允许额外入口；[边界配置脚本](../../scripts/provision_app_boundary.py) 恢复必需入口并记录其他入口。

## 构建 App

默认安装使用 17 个预编译 APK。修改源码后执行：

```bash
bash osnative start --build-apps
```

单独构建 Agent APK：

```bash
source "${OSNATIVE_SETUP_DIR:-$HOME/.local/share/osnative}/env.sh"
(cd apps/osagent && ./gradlew --version)
(cd apps/osagent && ./gradlew :app:assembleDebug --no-daemon --console=plain --stacktrace)
```

使用项目的 Gradle Wrapper；版本由 `gradle-wrapper.properties` 固定。单独构建不启动设备或模型，完整构建和安装使用 `start --build-apps`。工具路径错误时检查 App 的 `local.properties` 中的 `sdk.dir` 和用户 Gradle 配置中的 `org.gradle.java.home`；JVM 代理设置见[排障指南](troubleshooting.md#gradle-代理示例)。
