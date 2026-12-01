# 23 款豪越 L：AVM 手动测试记录

## 结论

2026-12-01 至 2026-12-02 在 IHU518G / VF11-A2（Android 9、Magisk 25.2）上，`v2-manual-test` 模块已实车安装并验证取流。不加硬件、不录屏。结论仅覆盖本车当前固件和这次停车测试，不代表已通过日常使用验收。

| 验收项 | 结果 |
| --- | --- |
| 四路取流 | EVCam 通过 `@evcam_avm` 连续收到四路 1280×800 YUY2，每路约 8.3 fps；后续日志显示四路计数均达到 3948。 |
| H.264 落盘 | 每路配置 4 Mbps、标称 10 fps。已确认四路录像正常分段和封装；`20261202_002110` 四个 MP4 均正常生成，每文件约 87 MB。 |
| 时间显示 | 四路编码器日志均为 `timestampWatermark=true`。时间以 `yyyy-MM-dd HH:mm:ss` 写入录像画面左上角，水印写入 H.264 内容，播放器无需额外支持。 |
| 原厂功能 | 现场人员确认停车测试中，EVCam 录像时原厂 360 和倒车影像均正常。尚未完成停录后、冷启动、休眠唤醒和长时间负载下的对照验证。 |
| EVCam APK | 已构建并覆盖安装 Standard Release：`1.7.3-test-12020017`，`versionCode=151`。车机运行主界面，授权状态保持正常。 |
| 原厂 AVM 进程 | 安装和录像验证期间 `ecarx_avm.real` 持续运行，`init.svc.ecarx_avm=running`，未重启或修改 Magisk 模块。 |

## 测试包

在 Windows 上使用 Android NDK 28.2.13676358：

```powershell
powershell -NoProfile -File tools/build_avm_manual_test.ps1 -NdkPath 'D:\GREEY\SDK\ndk\28.2.13676358'
```

产物为 `build/avm-manual-test/evcam_avm_hook_manual_test.zip`。脚本编译 AArch64/API 28 的 Hook、校验 ZIP 文件清单并输出 SHA-256。该包不包含开机重启脚本；仓库中的旧 ZIP 保持不变，不用于此次测试。

新版取帧回调不等待 socket 发送锁，队列争用或缓冲池用尽时丢弃录制帧，并在复制前检查帧长度。仍沿用旧前→右、旧右→左、旧左→前、后不变的映射。回调仍在原厂进程内复制画面，不能据此认定没有实时性风险。

## 时间水印版本

时间水印由 `EvsTimestampWatermark` 在每路编码线程中叠加到 NV12/I420 输入帧，再交给 MediaCodec 编码。23 款 VF11-A2 默认开启；设置页的“时间角标”开关可以关闭或重新开启，下一段录像生效。时间根据帧的单调时钟采集时间计算，避免编码队列延迟造成显示时间明显偏后。

构建验证：

```powershell
$env:JAVA_HOME = 'build/toolchain/jdk-21.0.13.1+2'
gradlew.bat :app:assembleStandardRelease --offline --console=plain
gradlew.bat :app:assembleStandardDebugAndroidTest --offline --console=plain
```

Release APK 和 AndroidTest APK 均成功构建。`EvsTimestampWatermarkTest` 已编译进仪器测试 APK，但未在车机运行。单元测试任务在当前 Gradle 缓存环境中因 `GradleWorkerMain` 类加载失败未完成，不影响 APK 编译结果。

## 启用、验收和回退

1. 仅在停车工位验证。安装前确认目标型号和固件，核对原厂 AVM 二进制与包内 `.real` 的 SHA-256。本次两者一致。录下原厂 360 和倒车影像基线。
2. 通过 Magisk 安装测试 ZIP，重启车机后确认模块挂载。原厂 AVM 可能先于模块启动；仅出现挂载文件不等于已经取流。本次是在确认 P 挡、原厂影像未使用且现场授权后，才通过 init 手动启用。若停止超时，不强杀、不启动第二实例；确认服务状态后再决定是否继续。
3. 确认 `@evcam_avm` 已监听且 EVCam 的四路帧计数都增长。通过正常停录检查四路 MP4，确认首尾可播、方向正确。分别检查录像中和停录后的原厂 360、倒车影像。连接日志出现过 SELinux 审计拒绝但被宽容状态放行；未验证 enforcing 模式，不应为测试而降低策略。
4. 原厂影像黑屏、卡顿、延迟或无法出图时，停止测试，在 Magisk 中禁用 `EVCam AVM Hook (VF11/23 manual test)`，重启车机，确认原厂功能恢复后再用车。不加入开机自动重启或断流时重启原厂 AVM 的逻辑。

## 2026-12-02 安装验证

车机在线地址为 `192.168.43.1:5555`，安装后核对结果如下：

- `com.kooo.evcam`：`versionCode=151`，`versionName=1.7.3-test-12020017`。
- EVCam 主界面和录制服务正常，已连接 `@evcam_avm`。
- 四路计数正常增长，例如 `85/84/84/84`。
- 四路均打开 AVC 编码器并记录 `timestampWatermark=true`。
- 正常停录后生成 `20261202_002110_{back,front,left,right}.mp4`，均约 87 MB。
- 原厂 AVM PID `11679` 持续存在，服务状态为 `running`。

以上是停车安装验证。逐路画面方向、水印可读性以及冷启动/休眠唤醒后的行为仍应由现场人员继续确认。

## 2026-12-02 hook 恢复与外接 U 盘验证

- 修复 EVCam 在 `@evcam_avm` 不可用时仅提示“需要先加载 hook”的问题：对话框提供“重载 hook”，通过 init `stop/start ecarx_avm` 安全重载；先检查 Magisk 模块启用、hook 库存在和进程数量，停止超时或重复进程时拒绝启动，不使用强制 kill。
- 车机上实测安全重载成功：`ecarx_avm.real` 启动，`AvmHook` 日志确认 `patched LiteCameraFrame` 和 `listening @evcam_avm`，EVCam 日志的四路帧计数均增长。
- 版本 `1.7.3-test-12020110`（`versionCode=151`）已覆盖安装并启动。外接盘挂载点为 `/storage/usbotg-otg1`，设置页显示录像路径 `/storage/usbotg-otg1/DCIM/EVCam_Video`，当时可用空间约 6.4 GB。
- 短录制正常结束并封装四路 MP4：`20261202_011839_{back,front,left,right}.mp4`，每个约 8.6-8.7 MB。编码日志确认四路均为 AVC、`timestampWatermark=true`，输出路径均在 U 盘目录；停止录制后四路 `segment close` 日志正常。
- 此次验证确认 U 盘写入及文件封装成功。短时停车测试不等同于长时间录制、拔插盘或车辆行驶场景验收。

## 2026-12-02 拔插 U 盘复测与最终安装

- 拔出并重新插入 U 盘后，车机重新挂载 `/storage/usbotg-otg1`，容量约 6.6 GB，复测开始时可用约 6.3 GB。原有 U 盘录像文件仍可读取。
- 重新打开 EVCam 后，设置仍保持外接 U 盘，页面显示 `/storage/usbotg-otg1/DCIM/EVCam_Video`；hook 进程 `ecarx_avm.real`、`@evcam_avm` 和四路帧流均恢复正常。
- 拔插后的复测生成并封装四路录像：`20261202_012212_{back,front,left,right}.mp4`，每个约 17 MB；随后第二段生成 `20261202_012305_{back,front,left,right}.mp4`，每个约 19 MB。两组文件均位于 U 盘目录，未写入内部录像目录。
- 日志确认四路帧计数增长（例如 `253/252/252/252`），编码参数为 AVC、10 fps，`timestampWatermark=true`；四路 `segment close` 均正常。
- 使用当前代码重新构建 `Standard Release` 并覆盖安装车机：`1.7.3-test-12020110`、`versionCode=151`。安装后 EVCam 主界面启动，`@evcam_avm` 连接成功，四路计数继续增长（例如 `85/84/84/84`），U 盘仍可用约 6.1 GB。

本次已完成停车状态下的安装、hook 恢复、U 盘首次写入、拔插后重新写入和重新安装验证。长时间录制、行驶场景、U 盘空间耗尽及车辆冷启动后的持续行为仍需单独验收。

## 2026-12-02 应用内 ADB 授权修复与覆盖安装

- 旧版实车复现了应用内 ADB 认证失败；手动完成授权后，在车辆停稳、挂 P 挡且未使用原厂影像的条件下，点击 EVCam「重载 hook」成功。日志确认 `ecarx_avm.real` 启动、`@evcam_avm` 监听，四路帧计数增长至 `85/84/84/84`，未重启车机。
- 23 款的「复制授权命令」现在先在应用内准备公钥，再复制适配 Magisk 的授权命令，不再依赖共享目录中的旧脚本。实车直接执行新版命令返回 `KEY_ALREADY_AUTHORIZED`。本轮保留了既有授权，没有验证新版从未授权到首次写入的分支，也没有在最终覆盖安装后再次重载正常运行的 AVM 服务。
- Standard Release `1.7.3-test-12020149`（`versionCode=151`）构建成功，于车机时间 01:54:06 覆盖安装。启动后 EVCam 连上 `@evcam_avm`，四路帧计数增长至 `85/84/84/84`。
- 最终安装后正常停录，确认 `/storage/usbotg-otg1/DCIM/EVCam_Video` 下四路 `20261202_015415_{back,front,left,right}.mp4` 均已封装，每路约 21.8 MB；日志确认 AVC、10 fps、`timestampWatermark=true`。本轮未复测原厂 360 和倒车影像。
