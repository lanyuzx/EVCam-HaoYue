# 23 款 VF11-A2：AVM Hook 开机自动加载方案

## 为什么每次开机都提示重载

实车为 IHU518G / Android 9 固件 226 / Magisk 25.2。车机曾安装 `v2-manual-test`：该包故意不执行开机重载。原厂 `ecarx_avm` 约在开机 2 秒时启动；之后可看到 Magisk 覆盖文件，但早先启动的进程不会切换到 wrapper，`@evcam_avm` 因此没有监听。仅覆盖安装 APK 不会改变这一点。

## 方案和限制

- 独立的 Magisk `v3-boot-test` 在开机完成后尝试一次，不依赖 EVCam 的本地 ADB 或应用启动。APK 只等待并自动重连，当前界面已移除手动重载入口。
- `v4-follow-test` 改为在开机后持续跟随原厂 AVM（每 5 秒检查），只接入「覆盖生效后新启动」的原厂进程。诊断报告显示 AVM 可能在开机约 31 分钟时才启动，固定在开机窗口内重载一次会漏掉这种情况。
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

### 2026-12-04 锁车后不出流

- 故障现场运行的是固件 226 和 `v3-boot-test`。原厂 AVM 服务为 `running`，PID `301`。`/proc/301/exe` 与该进程看到的 `/vendor/bin/ecarx_avm` 具有不同的设备号和 inode。后者已经由模块覆盖，但正在运行的进程未映射 `evcam_avm_hook.so`，`@evcam_avm` 也未监听。
- Magisk 在 `post-fs-data` 阶段加载模块覆盖文件，AVM 则由 init 的 `hal` 类启动。当前启动中的 AVM 已先于覆盖入口生效。`v3-boot-test` 日志记录 `SKIP: P/zero speed/AVM idle not confirmed`，所以保留了原厂进程。
- 现场打开原车 360 有画面，返回 EVCam 后 AVM PID 不变，采集端仍未监听。覆盖安装 `1.7.3-test-12040031` 后，EVCam 启动并持续重试，仍返回 `Connection refused`。连接后读取超时的分支需要独立采集端验证。
- 当前模块的覆盖方式无法让 hook 跟上这次原厂 AVM 首次启动，`post-fs-data` 同阶段脚本也无法让已启动的进程切换入口。真正的首次启动接入需要比当前挂载时机更早且受固件支持的接入点。实车使用现有模块继续保留开机保护，后续在有可恢复固件的台架上验证首次启动和原厂影像，再随日常用车验证锁车后直接取流。
- 新增 `EvsRawClientAvmReconnectTest`。模拟端发送半帧后保持连接，测试客户端能否因读取超时而重连，并在新连接上各收到一帧。Standard APK 和 Android 测试 APK 均已构建，本机模拟器缺少虚拟化驱动，测试尚未运行。测试使用 `@evcam_avm`，在没有原厂 AVM 的独立 Android 设备上运行。

### 2026-12-04 当前黑屏的停车恢复验证

- 经车主确认后，在原故障现场执行一次 AVM 服务重启。第一次采样命令报错，未停止 AVM；改用车机自带的 BusyBox 重新读取并确认 P 挡、零车速、倒车关闭和原厂影像空闲后，才执行启停。
- AVM PID 从 `301` 变为 `28508`，新进程为 `ecarx_avm.real`，`@evcam_avm` 恢复监听。操作前后 boot ID 相同，EVCam 进程未重启并自动连上。四路计数约 3 分钟内持续增长至 `1596/1595/1595/1595`。
- 车主已现场确认：本次恢复后，原车 360 和倒车影像均正常。本轮验证的是无需重启整机的停车恢复，不是自动恢复；自然长时间锁车后是否直接出流尚未验证。
- 不把这次人工启停直接绑定到打开 EVCam 的动作。即使刚采样到 P 挡、零车速且影像空闲，也没有原厂互锁来保证在停启期间不出现新的影像请求。应用启动时仍只自动连接采集端；要自动恢复采集端，须有原厂支持的独立采集恢复接口，或让采集模块随 AVM 首次启动加载。

### 2026-12-04 前台重连版装车验证

- 构建并覆盖安装 Standard Release `1.7.3-test-12040110`（`versionCode=151`）。打开或返回 EVCam 时，若 AVM 客户端正在等待重试，则立即尝试连接。已有连接继续取流。
- 停车打开新版后，EVCam 自动连接已在线的 `@evcam_avm`，四路帧计数约 20 秒内从 `1/0/0/0` 增至 `169/168/168/168`。安装前后 boot ID 相同，原厂 AVM 服务保持运行，PID 均为 `28508`。
- 同版本重新打包后于车机时间 01:34:02 覆盖安装，四路帧计数再次持续增长。本地归档为 `build/releases/EVCam-1.7.3-test-12040110-standard-release.apk`，其 SHA-256 与车机 APK 一致，均为 `b48e94102213eff3a1bb01f8fa18786d1b3f06a92a63125455d9db5169c40a4e`。
- 本轮验证覆盖采集端在线时的启动取流。断线后回前台的即时重连及长时间锁车唤醒后的取流待验证。采集端未启动时，客户端将持续重试，直至采集端上线。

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
