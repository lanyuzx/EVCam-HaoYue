# 23 款 VF11-A2：AVM Hook 开机自动加载方案

## 为什么每次开机都提示重载

实车为 IHU518G / Android 9 固件 226 / Magisk 25.2。车机曾安装 `v2-manual-test`：该包故意不执行开机重载。原厂 `ecarx_avm` 约在开机 2 秒时启动；之后可看到 Magisk 覆盖文件，但早先启动的进程不会切换到 wrapper，`@evcam_avm` 因此没有监听。仅覆盖安装 APK 不会改变这一点。

## 方案和限制

- 独立的 Magisk `v3-boot-test` 在开机完成后尝试一次，不依赖 EVCam 的本地 ADB 或应用启动。APK 只等待并自动重连，手动重载保留为停车诊断入口。
- 仅匹配本车固件。检查覆盖文件、init 状态和唯一原厂进程；用来自当前 AVM 进程的两次新鲜状态快照确认 P 挡、零车速、无倒车或软件 AVM，以及 `dumpsys` 确认原厂影像未开启。缺信号、状态不符、超出开机窗口或已有监听则跳过，不在行驶中补跑。
- 仅通过 init 请求停止和启动。只有 init 已停止且旧进程退出才请求一次启动；不强杀、不启动第二个实例。用唯一 `.real` 进程和 `@evcam_avm` 监听验证结果。诊断日志：`/data/adb/evcam_avm_boot.log`。
- 这是停车测试包。日志采样和 init 操作之间没有原厂互锁，不能保证状态在操作瞬间不变；重载期间原厂影像可能短暂不可用。冷启动与原厂影像对照验证之前，不作为日常使用版本。若最终验收要求原厂影像启动全程不中断，应验证可否让 hook 随原厂 AVM 首次启动加载，而不是使用重载方案。

## 构建与停车验收

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools/build_avm_manual_test.ps1 -NdkPath 'D:\GREEY\SDK\ndk\28.2.13676358' -BootAuto
```

产物为 `build/avm-boot-test/evcam_avm_hook_boot_test.zip`。不使用仓库内历史 `magisk/evcam_avm_hook.zip`。不加 `-BootAuto` 仍构建原来的手动测试包。

1. 停稳、挂 P 挡、不使用原厂 360 或倒车影像，正常停止 EVCam 录像，再用 Magisk 安装测试包。确认后重启车机；启动阶段保持停车且不切挡。
2. 不点「重载 hook」，检查开机日志、唯一 `ecarx_avm.real`、`@evcam_avm` 和 EVCam 四路帧计数持续增长。若记录 `SKIP` 或 `FAIL`，先保存日志，不盲目重试。
3. 正常停录后，检查 U 盘四个 MP4 已封装；拔出 U 盘后另测内部存储回退。再由现场人员验证原厂 360 及倒车影像，并复测冷启动与休眠唤醒。未通过前保留停车测试状态。
4. 回退时，在 Magisk 禁用 `EVCam AVM Hook` 后停车重启，确认原厂 AVM 恢复；不要强杀服务。

## 当前验证结果

### 2026-12-03 实车重启及安装回归

- 更新后的 Standard APK 已安装并启动。停车重启后，EVCam 后台服务自动连接 `@evcam_avm`，四路帧计数持续增长；无需先手动打开原车 360 才能让 EVCam 收到数据。
- 用户现场确认，原车 360 与倒车影像在此次重启测试后显示正常。未对 AVM 服务执行强杀或重载。
- 等待提示现引导检查 Magisk 模块，并说明可先通过原车 360 唤起 AVM；移除了会 stop/start 原厂 AVM 的手动重载按钮。此次回归证明现有车机状态下冷启动取流及原厂影像正常，不代表所有固件/模块组合均已验证。

### 2026-12-02 停车重启验证

- 装车前，车机在 Magisk BusyBox standalone 环境运行只读探针，识别到唯一原厂 AVM（PID 303），连续两次通过停车及影像空闲检查。探针未请求启停服务。
- 正常停录后覆盖安装 Standard Release `1.7.3-test-12020216`（`versionCode=151`）及 Magisk `v3-boot-test`，经现场确认后重启车机。重启前后的 boot ID 不同。
- 开机模块日志在 02:25:45 记录一次 init 停止请求（原厂 PID 300），02:25:48 确认唯一 `ecarx_avm.real`（PID 3524）及 `@evcam_avm` 监听，init 状态为 `running`。没有手动点击「重载 hook」。EVCam 于 02:26:00 自动连接，四路帧计数持续增长至 `420/419/419/419`。
- 正常停录后，确认 `/storage/usbotg-otg1/DCIM/EVCam_Video/20261202_022600_{back,front,left,right}.mp4` 四个文件均已封装，每路约 37.2 MB。录制日志确认 AVC、10 fps、`timestampWatermark=true`；未目视检查水印。
- 本轮仅验证一次停车下的软件重启及 U 盘落盘。未实测原厂 360 和倒车画面，也未复测断电冷启动、休眠唤醒及内部存储回退。维持停车测试包定位。

### 2026-12-02 等待提示回归验证

- 在电脑上构建并覆盖安装 Standard Release `1.7.3-test-12020230`（`versionCode=151`）。新版避免重复显示 AVM 诊断框，并在检测到近期有效帧后关闭已有诊断框。
- 未重启车机或重载 AVM；重启标识和 `ecarx_avm.real` PID 3524 均未变。新版启动后自动连接 `@evcam_avm`，四路帧计数增长至 `85/84/84/84`。界面检查未发现重载弹窗。未主动断流，未实测已打开弹窗在恢复出流时自动关闭的分支。
- 正常停录后，确认 `/storage/usbotg-otg1/DCIM/EVCam_Video/20261202_023132_{back,front,left,right}.mp4` 四个文件均已封装，每路约 15.2 MB。日志确认 `timestampWatermark=true`。

### 2026-12-02 重新打包与覆盖安装

- 基于本地代码提交 `411bc48` 重新构建 Standard Release `1.7.3-test-12020230`（`versionCode=151`）。本地产物：`app/build/outputs/apk/standard/release/app-standard-release.apk`。
- APK SHA-256：`9fe315c863269c7cd91bf3d5b59a6ac7c5b6de35432db2e51b643eee8a8920b3`。
- 车机时间 02:34:23，VF11-A2 覆盖安装成功。启动后 EVCam 于 02:34:34 自动连接 `@evcam_avm`，四路帧计数在约 10 秒内从 `1/0/0/0` 增长到 `85/84/84/84`，未手动点击「重载 hook」。
- 本轮仅更新 APK 并验证四路取流。未重启车机或重载原厂 AVM，`ecarx_avm.real` PID 仍为 3524。未复测录像落盘、断电冷启动、休眠唤醒及原厂影像。
