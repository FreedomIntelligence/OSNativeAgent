# 排障

默认流程见[配置与运行](../../setup-osnative.md)。根据失败步骤的错误信息与日志定位问题。

| 问题 | 处理 |
|---|---|
| KVM 不可用 | 检查 `/dev/kvm` 是否存在且当前用户可读写；Ubuntu/Debian 可加入 `kvm` 组后重新登录。WSL/云主机需宿主提供虚拟化 |
| `sdkmanager --licenses` 一直获取远程信息 | 重新运行 setup：已接受的必要许可证会离线识别并跳过。查看打印的 SDK 路径；复用其他 SDK 时显式设置 `OSNATIVE_ANDROID_SDK=/你的/sdk`。缺少许可证时仍需交互接受 |
| 下载失败 | 检查 Google Android、Node/npm、Gradle、Google Maven/Maven Central 的网络访问；修复后重跑 setup |
| Gradle 找不到 SDK | 从仓库根目录加载 `${OSNATIVE_SETUP_DIR:-$HOME/.local/share/osnative}/env.sh`，再重试 |
| Gradle 下载超时而 curl 正常 | JVM 代理可能与 shell 不同；在自己的 Gradle 配置中设置实际可达的 HTTP 代理 |
| App 源码修改后未生效 | 默认复用已有本地 Gradle 产物；用 `start --build-apps` 显式重建并安装 |
| 手机不在线 | 检查模拟器启动日志、磁盘/内存及 ADB 连接；不要用 RESET 修复虚拟化故障 |
| 多台手机时 `ANDROID_PROCESS_UNRESPONSIVE` 或像 ADB 断连 | 多半是 CPU/内存超载，Android 无响应，ADB 本身仍在线。减少 `--workers` 或降低 `OSNATIVE_PHONE_MEMORY_MB`；不要同时冷启动多台。场景开始前和 RESET 后都会检查手机健康，不健康的手机不会开始场景；运行中出现时，该场景标记为 failed（不计 0 分，不进入评分），这台手机的 worker 停止接新场景，其余场景由其他手机继续跑。结束后先关掉这台手机（`adb -s emulator-55xx emu kill`），再用原命令加 `--resume --retry-failed` 补跑。见[服务器与并发](server.md) |
| PATH 里有两个 adb | `bash osnative doctor` 会提示。只用 SDK 自带的 adb；系统包 `adb` 和 SDK 版本混用可能重启 adb server，使所有手机同时掉线 |
| 自动配对失败 | 按终端提示，用Agent 界面的配对码连接本机；不要公开配对码或跨机器复制配对状态 |
| 模型与登记不一致 | 设备空闲时运行 `bash osnative start --config 你的配置.json --restart-runtime`，再用同一配置运行 |
| 缺少结果字段、World 操作失败 | 这是实际数据/执行问题，保留该次产物并定位失败步骤；不要把缺失字段伪造为空表 |

## 日志与主机检查

`start` 输出设备报告路径；模拟器日志位于 `.agent/logs/`，runtime 日志位于 `runtime/.state/logs/`，实验输出位于配置的 `output_root`（默认 `results/`）。

```bash
bash osnative doctor --workers 3
bash osnative check
free -h
df -h . "$HOME"
```

`check` 是可选的主机工具诊断，不会证明手机已连接或 Agent 能执行任务。不要在共享设备上批量杀进程、删 AVD 或覆盖其他人的 App 状态。

## Gradle 代理示例

在用户级 `${GRADLE_USER_HOME:-$HOME/.gradle}/gradle.properties` 中合并实际可达的代理地址，不覆盖已有配置：

```properties
systemProp.http.proxyHost=127.0.0.1
systemProp.http.proxyPort=7890
systemProp.https.proxyHost=127.0.0.1
systemProp.https.proxyPort=7890
systemProp.http.nonProxyHosts=localhost|127.*|[::1]
```

代理主机不带 `http://`；WSL 中 `127.0.0.1` 是否指向 Windows 代理取决于网络配置。Gradle 首次构建可能还需下载 App 使用的 SDK platform/build tools，使用安装器提示接受 Android licenses。

## 验证范围

Python 测试和 `--dry-run` 只验证离线接口与运行计划；runtime 测试验证 TypeScript 代码。它们不证明手机已连通、模型服务可用或任务实际成功。实际安装与实验应按 [安装指南](../../setup-osnative.md) 验证；任务和安装包记录分别见 [benchmark/](../../benchmark/README.md) 与 [apks/manifest.json](../../apks/manifest.json)。
