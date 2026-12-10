# 01 · 产品与范围

> 快照：2026-12-09｜分支 `feature/avm-hook-share`｜线上 v163｜测试 v164

## 1. 一句话定位

EVCam（应用名“四眼卫士”）是给 **24/25 款吉利豪越 L（ECARX VX11_A3，Android 11）** 定制的四路环视行车记录仪：绕过 Camera2 限制，直接连车机 EVS HAL 的 `avm` 摄像头，做预览、分段录像、回看、补盲联动和远程控制。

## 2. 这辆车为什么不能走普通方案

| 限制 | 事实 | 后果 |
|---|---|---|
| Camera2 摄像头数为 0 | 实车 `dumpsys media.camera` 无可用摄像头 | 普通录像 App 无法工作 |
| 环视只在 EVS HAL 暴露 | `android.hardware.automotive.evs@1.0`，camera 列表含 `avm` | 必须 root/平台权限直连 HAL |
| 原厂 360/倒车会抢占 `avm` | 挡位、ACC、原生 UI 都会拉起 360 | 自建链路必须避让，不能与原生并发抢摄像头 |
| 车机无副屏 | 只有 display 0 | 副屏补盲入口按 `DisplayManager` 隐藏 |

## 3. 技术方案

```text
android.hardware.automotive.evs@1.0
  → openCamera("avm")
  → 5120×800 YUYV 横幅（4 路横向拼接）
  → evs_camera_daemon 切片为 4 × 1280×800
  → 抽象 socket @evcam_evs（40B 头 + YUYV）
  → App：EvsRawClient → 预览 / 4 × EvsVideoRecorder → MP4
```

- daemon 以 root / shell(uid 2000) / system(uid 1000) 身份运行，固定 10fps。
- App 进程不再依赖 Camera2；`MainActivity.initCamera()` 在 EVS 模式直接 return。
- 旁路 hook（注入原厂 `evsrenderengine`）**仅作实验兜底，v163 起默认关闭**。

## 4. 支持范围

| 项 | 要求 |
|---|---|
| 车型 | 24/25 款吉利豪越 L（ECARX VX11_A3） |
| 系统 | Android 11，userdebug / test-keys |
| 权限 | 可 `adb root`，或车机自带 root；platform/system 签名更佳 |
| EVS HAL | `android.hardware.automotive.evs@1.0`，camera 列表包含 `avm` |
| 推荐包 | `platform` 或 `system` 变体（见 `09-build-release.md`） |

其他车型、26 款豪越 L、23 款（VF11-A2 / Android 9 / Magisk）都是**独立分支**，不要用当前分支的代码和结论直接套用。

## 5. 能力矩阵（当前分支，2026-12）

| 能力 | 状态 | 证据/备注 |
|---|---|---|
| 四路 EVS 预览 | ✅ 实车 | 90ms 预览节流，1/2 采样到 640×400 |
| 四路同步录像 | ✅ 实车 | 1280×800@10fps，3 分钟分段 |
| 后台录制 / 开机自启 | ✅ v99+ | 前台服务 `EvsRecordingService` + 保活 |
| 360/倒车避让 | ✅ v102+，v163 强化 | 原厂优先，退出静默 4s 恢复 |
| 四路拍照 / 回放 | ✅ v106+ | 按时间戳分组 |
| 停录保留预览 | ✅ v162 | `stopRecording()` 与 `stop()` 分离 |
| 预览机位 = 录像机位 | ✅ v163 | mask 控制，未选不建编码器 |
| 时间水印 / GPS 水印 | ✅ v161/162 | 新分段生效；GPS 默认关闭 |
| 循环覆盖 | ✅ | 默认 10GB，按整段清理 |
| 远程录制/拍照 | ⚠️ EVS 模式不可用 | 代码确认：`cameraManager == null` |
| 心跳推图 | ⚠️ EVS 模式不可用 | 依赖 `SingleCamera` 抓图 |
| 补盲触发 | ⚠️ 代码完整，实车未验收 | 默认“豪越 L 自动探测” |
| 360 期间继续录像 | ❌ 已否决 | `apa`/`rvc` 不可用；`avm` 不允许双消费者 |
| 录音、RTSP、真正 360 拼接、停车监控低功耗 | ❌ 未实现 | 见 `12-history.md` |

## 6. 版本与验收口径

- 当前线上：**v163 / versionCode 163 / versionName `1.7.3`**。
- 当前测试：**v164 / versionCode 164 / `1.7.3-test-12082150`**，包含首启无 360 的 A/B 修复，**尚未完成实车 5 次冷启动验证**。
- 验证通过后才把 `versionName` 改回 `1.7.3` 并发正式 v164；不要提前删除测试后缀。

### 置信度标签

| 标签 | 含义 |
|---|---|
| 已实测 | 有车机/模拟器日志、截图或文件证据 |
| 代码确认 | 源码走查可确定，但未在当前实车复测 |
| 经验判定待实车 | 基于历史证据与代码推断，必须实车验证 |
| 未验证 | 仅有方案或推测 |

## 7. 明确不做 / 不要回退

1. 不重新引入车型选择器（v110 起固定豪越 L）。
2. 不重新启用 HEVC（驱动 P/B 帧发紫，`HEVC_ENABLED=false`）。
3. 不重新引入固定万能码、旧 6 位码、ECDSA 长授权码（v154 起全部移除）。
4. 不用 Camera2 替代 EVS 正式链路（会与原厂 360 抢摄像头）。
5. 不在 360/倒车期间强行启动 daemon。
6. 不用“码率更高”代替画质验收；HEVC 重启用前必须做固件回归。
7. 不把 `build/`、`local.properties`、个人 keystore 提交进仓库。