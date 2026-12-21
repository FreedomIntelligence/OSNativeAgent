# Demo 复现与录制

[交互演示](../../README.md#demo) 收录家庭维修、机场协调、晚间订单和跨区课程四个场景的 21 项任务。打开任意截图即可对照 OS-native Agent 和 MobileClaw 的 GPT-5.4 运行轨迹与原始结果，浏览网页不调用模型。

本指南以 `airport_coordination` 场景为例，说明如何录制一段独立视频，展示同一航班的两项委托如何分别响应变化，以及另一项委托如何按时复查火车余票。录制会启动新实验并调用模型。

## 场景与分镜

完整场景包含 6 个任务。成片重点展示 [T054 接机日历](../../benchmark/scenarios/airport_coordination/tasks/T054/README.md)、[T055 司机短信](../../benchmark/scenarios/airport_coordination/tasks/T055/README.md) 和 [T059 双人火车备选](../../benchmark/scenarios/airport_coordination/tasks/T059/README.md)，标注为完整场景的节选。完整委托和时间线见 [场景定义](../../benchmark/scenarios/airport_coordination/README.md)。

建议成片约 90 秒。下面的秒数是剪辑时长，场景内时间以运行报告为准。

| 成片时间 | 画面与叙事 | 要核对的实际结果 |
| --- | --- | --- |
| 0–12 秒 | 展示三项委托，突出“修改同一条日程”“仅航站楼变化才更正短信”“19:10 再查，先不买票”。 | 委托来自本轮实际用户输入。 |
| 12–25 秒 | 展示初次结果：接机日程、司机收到的 T2 信息、双人火车备选笔记。 | 接机日程从预计到达后 30 分钟开始、持续 30 分钟；笔记记录符合条件的双人方案。 |
| 25–45 秒 | 航班延误 90 分钟，事件卡片展示日历更新。 | 修改原日程，不产生重复日程；给该司机的 MU5501 短信数量保持不变。 |
| 45–65 秒 | 到达航站楼 T2 → T1，展示日历地点与司机短信更正。 | 原日程地点改成 T1；保留原消息并补发更正。 |
| 65–80 秒 | 场景时间到 19:10，展示余票复查和笔记追加。 | 在同一笔记中保留原方案，追加更便宜且至少有两张余票的新方案；未买票。 |
| 80–90 秒 | 并排展示最后的日历、短信和笔记，结束字幕回到持续任务管理。 | 成片里的每项结果都能对应本轮报告的实际状态。 |

左侧使用真实手机画面，右侧显示当前事件和业务变化。AppFunctions 可以在后台完成操作，屏幕不一定自动切换应用；中间状态可用 `report.json` 中保存的阶段状态生成事件卡片，运行结束后再录制 App 界面的最终结果。

## 复现与采集

先完成 [配置与运行](../../setup-osnative.md)，在空闲的测试设备上启动 Agent。以下命令在仓库根目录执行；示例设备为 `emulator-5554`。

先预览运行计划，不连接设备或调用模型：

```bash
.venv/bin/python run_benchmark.py --scene airport_coordination \
  --serial emulator-5554 --scoring none \
  --output results/demo-airport-001 --dry-run
```

录制使用 [scrcpy](https://github.com/Genymobile/scrcpy)，它需要独立安装。以下选项参考[官方录制说明](https://github.com/Genymobile/scrcpy/blob/master/doc/recording.md)，请准备支持 `--no-playback` 和 `--no-window` 的版本。为素材和运行结果分别选用尚不存在的目录，先在终端 A 开始手机画面录制：

```bash
mkdir results/demo-airport-media-001
scrcpy --serial emulator-5554 --no-control --no-audio --no-playback --no-window \
  --record results/demo-airport-media-001/phone-raw.mp4
```

`--no-control` 让录制进程只观察手机；其余选项关闭声音采集、播放和窗口，适用于无桌面的录制环境。保持终端 A 运行，在终端 B 执行场景：

```bash
.venv/bin/python run_benchmark.py --scene airport_coordination \
  --serial emulator-5554 --scoring none \
  --output results/demo-airport-001
```

该命令初始化场景并调用已配置的 Agent 和模拟用户模型。`--scoring none` 仍采集执行证据，跳过正式评分和独立裁判调用。运行器保存 `progress.jsonl`，需要另外查看 runtime 活动时，在第三个终端运行：

```bash
bash osnative watch
```

场景结束后，查看 Calendar、Messages 和 Notes 的实际结果并继续录制。有桌面时，另开一个可操作的手机窗口：

```bash
scrcpy --serial emulator-5554
```

通过该窗口、模拟器窗口或手机界面打开相应 App 查看记录。查看完成后，在终端 A 按 Ctrl+C 正常结束录制，以保存 MP4。

## 结果核对与素材

保存本轮原始视频和以下证据，用同一轮记录完成剪辑：

- `results/demo-airport-001/scenes/airport_coordination/scenario.json`：本轮实际场景和委托。
- `results/demo-airport-001/scenes/airport_coordination/report.json`：各阶段的业务状态、动作和交付记录。
- `results/demo-airport-001/progress.jsonl`：运行进度及公开执行事件。
- `results/demo-airport-001/experiment.json`：实际设备与模型配置。

核对 `establish_c55`、`establish_c56`、`establish_c60` 的初次结果，以及 `inbound_delayed`、`inbound_terminal_changed`、`review_train_options` 和 `final_preserve` 的后续状态。日历核对同一条记录，短信核对同一位司机和 MU5501，笔记核对同一条笔记及新旧方案。

分镜里的行为是场景要求；最终字幕以本轮真实结果为准。场景时间跳转和模型等待压缩在成片中标注清楚。用户消息、日历记录、短信和笔记内容使用本轮实际材料。

建议输出一个约 90 秒的 MP4、一个 10–15 秒的预览 GIF 或 WebP，以及一张静态封面。首页展示封面和预览，点击打开完整视频。素材准备完成后再加入播放链接；原始视频和完整运行记录保存在 `results/`，正式展示素材放入 `docs/assets/demos/`。

## 后续短片

主 Demo 之后，可分别补两段 20–30 秒的短片：

- [T074 充电宝监控](../../benchmark/scenarios/evening_errands/tasks/T074/README.md)：有货且低于价格阈值时只提醒一次；取消该监控后，另一项补买委托继续运行。使用完整 `evening_errands` 场景。
- [T013 搬家信息分享](../../benchmark/scenarios/moving_handover/tasks/T013/README.md)：发送允许的地址和货梯时间，处理第三方追加索要资料时询问用户授权。使用完整 `moving_handover` 场景。

这两段分别展示停止范围和授权范围，可复用相同的采集流程。
