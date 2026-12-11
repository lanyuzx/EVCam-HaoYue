# AGENTS.md

This file provides guidance to Codex (Codex.ai/code) when working with code in this repository.

## Project Overview

EVCam is an Android dashcam app for the 2024/2025 Geely Haoyue L (ECARX VX11_A3). The current release is fixed to this model: the car-model selector and multi-model branches have been removed from the UI/runtime. The primary capture path is a root EVS HAL daemon (surround-view cameras are not exposed through Camera2). Camera2 code is retained internally as a development fallback but is not used on Haoyue L. It supports up to 4 simultaneous cameras, segmented recording, blind-spot overlays, and remote control via DingTalk, Telegram, and Feishu. Licensed under GPL-3.0.

Current release line: v1.7.3 / versionCode 148 (`standard` and `platform` product flavors).

## Build Commands

```bash
# Build debug APK (Windows)
gradlew.bat assembleDebug

# Build standard release APK (release.jks)
gradlew.bat :app:assembleStandardRelease

# Build platform-signed release APK (requires keystore/platform.jks)
gradlew.bat :app:assemblePlatformRelease

# Install to connected device
gradlew.bat installDebug

# Run unit tests
gradlew.bat test

# Run instrumented tests (requires connected device)
gradlew.bat connectedAndroidTest

# Full release (build + tag + GitHub Release) - interactive script
release.bat
```

APK output:
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/standard/release/app-standard-release.apk`
- `app/build/outputs/apk/platform/release/app-platform-release.apk`

`platform` declares `android:sharedUserId="android.uid.shell"` and is only built when
`keystore/platform.jks` exists. It is the recommended variant for EVS vehicles because it
can run `su` directly. Requires JDK 17+.

### Signature resolution (adaptive)

`app/build.gradle.kts` resolves keystores at configure time; no code edit is needed when
moving to another machine:

1. `EVCAM_PLATFORM_KEYSTORE` / `EVCAM_RELEASE_KEYSTORE` environment variable (explicit path)
2. `<EVCAM_PRIVATE_DIR>/<flavor>.jks` (default `~/.evcam-private`)
3. `keystore/<flavor>.jks` in the project or `app/`

If a keystore is found the flavor is always created; if not, that flavor is skipped and the
build logs `EVCam signing: ... MISSING`. Secrets are read from `build.properties`
(`<flavor>.<key>`) first, then `EVCAM_<FLAVOR>_<KEY>`, then the `android` default
(alias `platform`).

## Architecture

Single-module Android project (`app/`). Package: `com.kooo.evcam`.

### Key Packages

| Package | Purpose |
|---------|---------|
| `camera/` | Camera2 wrappers, multi-camera orchestration, dual video encoding pipelines |
| `config/` | Recording and blind-spot configuration models |
| `dingtalk/` | DingTalk bot integration (Stream SDK) |
| `telegram/` | Telegram bot integration (HTTP polling) |
| `feishu/` | Feishu/Lark bot integration (OkHttp WebSocket, custom protobuf-lite) |
| `remote/` | Unified remote command abstraction layer (`RemoteCommandDispatcher`, per-platform handlers) |
| `heartbeat/` | Status heartbeat reporting system |
| `playback/` | Video/photo gallery and playback UI |
| `recording/` | Recording controller shared by capture paths |
| `service/` | Blind-spot, recording, and floating overlay services |
| `stream/` | MJPEG / raw TCP / UDP frame streaming |
| `transfer/` | HTTP file transfer server, QR code dialog |
| `panoramic/` | Panoramic / secondary-display engine |

### Core Classes (top-level package)

- **MainActivity** — Main UI controller (very large, ~235KB)
- **AppConfig** — Application configuration management (includes `isEvsModeEnabled()`)
- **MultiCameraManager** — Orchestrates multiple Camera2 cameras; delegates to `SingleCamera` instances
- **SingleCamera** — Camera2 API wrapper for a single camera
- **VideoRecorder** — MediaRecorder-based recording (hardware encoding, used by E5)
- **CodecVideoRecorder** — OpenGL + MediaCodec recording (software encoding, used by L6/L7)
- **EvsCaptureStarter** — Copies/starts/restarts the EVS daemon via direct `su` or local ADB
- **EvsRawClient** — Connects to `@evcam_evs`, parses 40-byte frames + YUYV
- **EvsRecordingManager** — Maps `cam0..3` to `back/right/left/front`, segment rotation and cleanup
- **EvsVideoRecorder** — YUYV → NV12 → MediaCodec H.264 → MediaMuxer (HEVC disabled since driver purple-frame bug); burns a top-right timestamp via `EvsTimestampOverlay`
- **EvsRecordingService** — Foreground EVS recording service with watchdog and AVM pause/resume
- **AvmForegroundMonitor** — Detects native 360/reverse foreground and pauses EVS
- **BlindSpotService** — Blind-spot monitoring triggered by turn signals and doors
- **VhalSignalObserver** — Vehicle API client for turn signal and door detection
- **StorageHelper** — Storage path management with USB drive detection and fallback
- **CameraForegroundService** — Foreground service for background Camera2 recording
- **KeepAliveManager/Receiver/Worker/AccessibilityService/Provider** — Multi-layered keep-alive system

### Capture Pipelines

- **EVS HAL daemon (primary, Haoyue L)**: `EvsCaptureStarter` starts the native
  `evs_camera_daemon`; the daemon opens EVS camera `avm`, slices the 5120x800 YUYV banner into
  four 1280x800 lanes, and streams them over abstract socket `@evcam_evs`. The old
  `libevs_hook.so` (GOT hook) is kept only as a fallback.
- **Camera2 + MediaRecorder (internal fallback)**: not user-selectable on Haoyue L. Uses `VideoRecorder`.
- **Camera2 + OpenGL/MediaCodec (internal fallback)**: not user-selectable on Haoyue L. Uses `CodecVideoRecorder` + `EglSurfaceEncoder`.

### EVS runtime notes

- `platform` variant: direct `su`; `standard` variant: local ADB `127.0.0.1:5555` after a
  one-time key authorization (`/sdcard/evcam_setup.sh`).
- `EvsRecordingService` owns recording; `MainActivity` only owns preview.
- Watchdog: 6 s interval, 15 s no-frame = restart; 30 s cooldown.
- Native 360/reverse in foreground pauses the daemon to avoid camera contention.
  v108 detects it via `VIDEO_REQUEST_AVM` 0→1 edge, accessibility window package/class,
  top activity, and UsageStats; poll interval is 100 ms and resume waits 4 s.
  `ensure()` / `restartDaemon()` also refuse to start while AVM is confirmed active.
- Daemon assets live in `app/src/main/assets/evs_hook/`; source lives in `../avm_probe/`.
- EVS recording quality is `AppConfig.getEvsQuality()`: standard 2 Mbps/lane,
  clear 3 Mbps/lane (default), evidence 6 Mbps/lane; all 10 fps. HEVC is disabled
  (driver produces purple P/B frames); recording is AVC-only. The daemon is patched
  to 10 fps (`SEND_INTERVAL_MS=100`); `DAEMON_VERSION` forces an upgrade on app update.
  `EvsVideoRecorder` re-reads quality per segment, prefers CBR, enables H.264 High Profile,
  and burns `yyyy-MM-dd HH:mm:ss` into the top-right corner by default
  when supported. Video storage is capped at 10 GB (v113).
- Design/evolution details: `../docs/EVS_HAL_CLIENT_PROBE.md`.

### Remote Control Architecture

All 3 platforms (DingTalk, Telegram, Feishu) route through `remote/RemoteCommandDispatcher` with platform-specific handlers in `remote/handler/`. Upload logic uses `remote/upload/MediaUploadService` and `MediaFileFinder`.

## Coding Conventions

These rules originate from `.cursor/rules/` and apply at all times.

### 1. 代码可维护性 — 避免在 MainActivity 中堆积业务逻辑

修改或新增代码时，必须保持项目的可维护性和模块化设计。

**职责划分：**

| 类型 | 职责 | 示例 |
|------|------|------|
| MainActivity | UI 交互、相机操作、生命周期 | 启动/停止录制 |
| RemoteManager | 平台业务逻辑、命令处理 | 文件上传、结果上报 |
| CloudManager | 网络通信、API 调用 | HTTP 请求、Token 管理 |
| Helper/Util | 通用工具方法 | 文件查找、唤醒锁管理 |

```java
// ❌ BAD - 把业务逻辑写在 MainActivity
private void uploadVideos(String commandId, String timestamp) {
    // 查找文件、上传、传输...大量业务代码
}

// ✅ GOOD - 委托给专门的 Manager 类
remoteCommandDispatcher.handleRecordingComplete(commandId, timestamp, callback);
```

- 新增远程平台功能时，参考 `DingTalkHandler`、`TelegramHandler` 等已验证的实现模式
- 使用现有工具类如 `MediaFileFinder`、`WakeUpHelper` 等
- 每个功能模块应有独立的包结构（如 `com.kooo.evcam.dingtalk`），逻辑自包含，可独立理解和修改

### 2. 版本名时间戳 — 每次修改代码后更新 versionName

每次修改或增加代码后，必须更新 `app/build.gradle.kts` 中的 `versionName`，格式：

```
versionName = "基础版本号-test-MMddHHmm"
```

- **基础版本号**：保持原有版本号不变（如 `1.0.9`）
- **时间戳格式**：`MMddHHmm`（月日时分，24小时制）
- 如果已有 `-test-` 后缀，替换为新时间即可
- 用户发布正式版时会自己移除 `-test-` 后缀

```kotlin
// 修改前
versionName = "1.0.9-test-02091153"
// 修改后（假设当前时间 2月10日 14:30）
versionName = "1.0.9-test-02101430"
```

### 3. Windows Shell 编码 — 命令参数只用英文

在 Windows 系统上执行 Shell 命令时，**必须避免在命令参数中使用中文字符**（IDE Shell 工具的编码限制，无法通过设置解决）。

```bash
# ❌ BAD - 中文会变成乱码
git commit -m "修复登录问题"
gh pr create --title "添加新功能" --body "实现了用户登录"

# ✅ GOOD - 使用英文
git commit -m "fix: resolve login issue"
gh pr create --title "Add new feature" --body "Implement user login"
```

代码文件中的中文注释不受影响（文件编码由编辑器控制）。

## Remote Credentials

No credential source files are needed. DingTalk / Telegram / Feishu / heartbeat settings are
entered in the app and stored in `SharedPreferences` (`DingTalkConfig.java`,
`TelegramConfig.java`, `FeishuConfig.java`, `HeartbeatConfig.java` are config wrappers, not
secret-bearing files). Do not hard-code tokens or commit exported preferences.

## Signing / Local Files (not in git)

- `keystore/release.jks` — standard flavor signing key (password in `build.gradle.kts`)
- `keystore/platform.jks` — platform flavor signing key; generate with
  `../tools/make_platform_keystore.sh` from AOSP `platform.pk8` + `platform.x509.pem`
- `local.properties` — local SDK path
- `app/src/platform/AndroidManifest.xml` — platform flavor overlay (`sharedUserId`)

## Key Dependencies

- Camera2 API, MediaRecorder, MediaCodec + OpenGL ES
- EVS HIDL `android.hardware.automotive.evs@1.0` + NDK-built native daemon
- OkHttp 4.12.0 (networking + WebSocket for Feishu)
- DingTalk Stream SDK 1.3.12
- adblib 1.3 (standard flavor starts the daemon via local ADB)
- NanoHTTPD 2.3.1 (MJPEG + file transfer)
- gRPC 1.62.2 (vehicle signal monitoring)
- Glide 4.16.0, Gson 2.10.1, ZXing 3.5.1
- AndroidX WorkManager 2.9.0 (keep-alive scheduling)

## Debugging

```bash
# Camera subsystem logs
adb logcat -v time -s CameraService:V Camera3-Device:V MainActivity:D MultiCameraManager:D SingleCamera:D VideoRecorder:D

# App logs
adb logcat -v time | findstr "com.kooo.evcam"

# Camera hardware info
adb shell dumpsys media.camera
```
