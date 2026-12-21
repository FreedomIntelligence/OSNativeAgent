# 服务器与并发

## 硬性要求

只有两条：

1. **Linux x86_64。** 发行版不限。Ubuntu/Debian（包括 Ubuntu 24.04）由 `setup` 自动安装系统包，其他发行版用 `--no-system-deps` 后自行准备 JDK 17、python3、curl、unzip。
2. **可用的 `/dev/kvm`。** x86_64 Android 镜像需要硬件虚拟化。

不需要 GPU（模拟器使用 swiftshader 软件渲染），也不一定要裸金属：

| 机器 | 能否使用 | 说明 |
|---|---|---|
| 实验室工作站或服务器（物理机） | 能 | BIOS 打开 VT-x/AMD-V，用户加入 `kvm` 组 |
| 云主机 | 看规格 | 选支持嵌套虚拟化的实例并在创建时开启（GCP nested virtualization、Azure Dv3/Ev3 及以后、国内云厂商的"嵌套虚拟化/弹性裸金属"规格），或直接选裸金属 |
| WSL2 | 能 | 和 Windows 共享内存，由 `.wslconfig` 的 `memory=` 限定 |
| macOS、ARM Linux、无 KVM 的容器 | 暂不支持 | 固定的 SDK 是 linux-x86_64 |

租机器前，在候选机器上运行（不需要先 setup）：

```bash
git clone https://github.com/FreedomIntelligence/OSNativeAgent.git && cd OSNativeAgent
bash osnative doctor --workers 6
```

`doctor` 只读：检查平台、KVM、CPU/内存/磁盘、端口、adb 冲突和 `.env`，并按下面的实测数据给出建议的并发数。返回非 0 表示有硬性条件不满足。

## 每台手机的资源

在 24 核 / 26 GiB（WSL2，Intel Core Ultra 9 275HX）上，用 API 37 镜像和仓库的启动参数实测，见 `scripts/check_host.py` 中的常量：

| 项 | 实测 |
|---|---|
| 内存（宿主进程 RSS） | 来宾内存 + 约 1.0 GiB；默认 3072 MiB 时每台约 4.0 GiB |
| 磁盘 | 每台 AVD 实际写入约 6 GiB；SDK、系统镜像、Gradle 缓存和 APK 构建共约 25 GiB |
| 启动 | 单台从冷启动到解锁约 20 秒 |
| 场景 RESET + 读回 | 单台约 110 秒；3 台同时约 130 秒 |
| 一个完整场景 | 中位数约 75 分钟（36–149 分钟），时间主要花在模型调用上 |

正常运行时手机大部分时间在等待模型，CPU 峰值出现在开机和场景 RESET。**内存是首先用尽的资源。**

同一台机器上的并发实测（逐台开机，所有手机同时执行一个场景的 RESET + 读回）：

| 每台配置 | 台数 | 并行 RESET | 结果 |
|---|---|---|---|
| 3 GiB / 4 核 | 3 | 约 130 秒 | 全部通过 |
| 3 GiB / 4 核 | 5 | 150–166 秒 | 全部通过，剩余内存 5.4 GiB |
| 2 GiB / 4 核 | 6 | 170–210 秒 | 通过（唯一的失败已修复） |
| 2 GiB / 4 核 | 7 | — | swap 1.9 GiB，Android 无响应，大部分失败 |
| 2 GiB / **2 核** | 2 | 90–100 秒 | 全部通过；15 个 App 可靠性套件全部通过 |

所以 26 GiB 内存的机器最多跑 5 台（3 GiB）或 6 台（2 GiB）。每台手机 2 核已经够用。

## 推荐配置

| 并发 | CPU | 内存 | 磁盘 | 说明 |
|---|---|---|---|---|
按每台手机 2 GiB + 2 核（`OSNATIVE_PHONE_MEMORY_MB=2048 OSNATIVE_PHONE_CORES=2`），在宿主机上留出约 5 GiB、2–4 核：

| 并发 | vCPU | 内存 | 磁盘 | 说明 |
|---|---|---|---|---|
| 1 | 4 | 8 GiB | 40 GiB | 开发、调试单个场景 |
| 3 | 12 | 16 GiB | 60 GiB | 一套 88 题约 7 小时 |
| 6 | 20–24 | 24–32 GiB | 80 GiB | 一套约 3.5–4 小时 |
| 8 | 28–32 | 32 GiB | 100 GiB | |
| 16 | 52–64 | 64 GiB | 160 GiB | 一个模型的上限：只有 16 个场景，最长场景约 2.5 小时；再多只对多模型或重复运行有用 |

默认是 3 GiB + 4 核（与已有结果一致）。改成小配置：

```bash
export OSNATIVE_PHONE_MEMORY_MB=2048   # 冷启动时生效；已开机的手机不变
export OSNATIVE_PHONE_CORES=2
bash osnative doctor --workers 6
bash osnative experiment --workers 6 --output results/evaluation/model/run-001
```

同一实验内所有手机应使用相同的配置。比较不同模型时，不要同时改变手机配置。

## 并发的实际瓶颈

1. **模型服务。** 每台手机的 Agent 和模拟用户独立调用模型服务。服务有 RPM/并发上限时，在 worker 配置中设置 `rate_limit`，否则并发越高 429/TRANSPORT 错误越多。这类错误发生在手机健康时，场景会自动从 RESET 重跑（`--auto-retries`，默认 2）。
2. **内存。** 超出后系统开始使用 swap，Android 出现 `ANDROID_PROCESS_UNRESPONSIVE`，表现得像 ADB 断连，但 ADB 本身仍然在线。
3. **同时冷启动。** 多台手机同时开机会把 CPU 占满。worker pool 会逐台启动，每台通过健康检查后才启动下一台；手工启动时也应如此。
4. **两个 adb。** 系统包 `adb`（例如 Ubuntu 的 34.x）和 SDK 的 adb 37.x 共用 5037 端口，可能互相重启 server（"adb server version doesn't match this client; killing"），让所有手机同时掉线。只用 SDK 的 adb（`bash osnative ...` 会自动选择），或卸载系统包。
