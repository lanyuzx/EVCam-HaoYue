# AGENTS.md

This file provides guidance to Codex (Codex.ai/code) when working with code in this repository.

## Project Overview

EVCam is an Android dashcam app for the 2026 Geely Haoyue L (ECARX VX11-A5 / IHU631G, Android 9). The surround-view cameras are not exposed through Camera2, and the vendor EVS HAL is single-client, so the primary capture path is an `LD_PRELOAD` hook inside the native `evsengine` renderer: it mirrors the 5120x800 YUYV banner into four 1280x800 lanes over abstract socket `@evcam_evs`. Camera2 code is retained internally as a development fallback but is not used on Haoyue L. It supports four-lane segmented recording, photo capture, playback, blind-spot overlays, and an offline license. Licensed under GPL-3.0.

Current release line: v1.7.3 / versionCode 157 (`standard` and `platform` product flavors).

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
| `transfer/` | HTTP file transfer server, QR transfer / QR log / QR playback dialogs |
| `panoramic/` | Panoramic / secondary-display engine |

### Core Classes (top-level package)

- **MainActivity** — Main UI controller (very large, ~235KB)
- **AppConfig** — Application configuration management (includes `isEvsModeEnabled()`)
- **MultiCameraManager** — Orchestrates multiple Camera2 cameras; delegates to `SingleCamera` instances
- **SingleCamera** — Camera2 API wrapper for a single camera
- **VideoRecorder** — MediaRecorder-based recording (hardware encoding, used by E5)
- **CodecVideoRecorder** — OpenGL + MediaCodec recording (software encoding, used by L6/L7)
- **EvsCaptureStarter** — Copies/starts/restarts the `evs9_hook.so` injection via direct `su` or local ADB (`HOOK_MODE=true`)
- **EvsRawClient** — Connects to `@evcam_evs`, parses 40-byte frames + YUYV
- **EvsRecordingManager** — Maps `cam0..3` to `front/back/left/right`, segment rotation and cleanup
- **EvsVideoRecorder** — YUYV → NV12 → MediaCodec H.264 → MediaMuxer (HEVC disabled in v154); burns a top-right timestamp via `EvsTimestampOverlay`
- **EvsRecordingService** — Foreground EVS recording service with watchdog and 360 soft-pause
- **AvmForegroundMonitor** — Detects native 360/reverse foreground; triggers hook soft-pause
- **BlindSpotService** — Blind-spot monitoring triggered by turn signals and doors
- **VhalSignalObserver** — Vehicle API client for turn signal and door detection
- **StorageHelper** — Storage path management with USB drive detection and fallback
- **FloatingWindowService** — Overlay floating button showing recording status
- **CameraForegroundService** — Foreground service for background Camera2 recording
- **KeepAliveManager/Receiver/Worker/AccessibilityService/Provider** — Multi-layered keep-alive system

### Capture Pipelines

- **evsengine hook (primary, 2026 Haoyue L)**: `EvsCaptureStarter` starts
  `/system/bin/evsengine` with `LD_PRELOAD=/data/local/tmp/evs9_hook.so`. The hook patches
  `hidl_handle::operator=` via GOT and mirrors the 5120x800 YUYV banner into four 1280x800
  lanes over abstract socket `@evcam_evs` (40-byte header, 10 fps). The native 360 renderer
  remains the frame source; never kill `evsengine` just to free the camera.
- **Legacy EVS daemon (fallback)**: `evs_camera_daemon` is kept in assets for the 24/25
  VX11_A3 platform; it is not used when `HOOK_MODE=true`.
- **Camera2 + MediaRecorder (internal fallback)**: not user-selectable on Haoyue L. Uses `VideoRecorder`.
- **Camera2 + OpenGL/MediaCodec (internal fallback)**: not user-selectable on Haoyue L. Uses `CodecVideoRecorder` + `EglSurfaceEncoder`.

### EVS runtime notes

- `platform` variant: direct `su`; `standard` variant: local ADB `127.0.0.1:5555` after a
  one-time key authorization (`/sdcard/evcam_setup.sh`).
- `EvsRecordingService` owns recording; `MainActivity` only owns preview.
- Watchdog: 6 s interval, 15 s no-frame = restart; 30 s cooldown. In hook mode the watchdog
  is suppressed while the 360 soft-pause flag is active.
- Native 360/reverse in foreground uses a **soft pause**: the app writes
  `/data/local/tmp/evcam_hook_pause`; the hook drops frames without mmap/copy, but
  `evsengine` keeps running. Resume waits ~4 s after AVM exit. Detection uses the
  `VIDEO_REQUEST_AVM` 0→1 edge, accessibility window package/class, top activity, and
  UsageStats at 100 ms.
- Hook binary lives in `app/src/main/assets/evs_hook/evs9_hook.so`; source is
  `avm_probe/evs9_hook.cpp`. Bump `HOOK_VERSION` when replacing the `.so`.
- EVS recording quality is `AppConfig.getEvsQuality()`: standard 2 Mbps, clear 3 Mbps
  (default), evidence 6 Mbps, all 10 fps. `EvsVideoRecorder` uses H.264/AVC: the car HEVC
  encoder has a driver-level purple-frame defect, so `HEVC_ENABLED=false`. It keeps encoder
  stall self-heal and re-reads quality per segment. Video storage is 5/10/15 GB (default
  10 GB); segments default to **3 minutes**.
- Design/evolution details: `docs/VX11A5_CAMERA_SUBSYSTEM.md`,
  `docs/EVS_VX11A5_ANDROID9_NOTES.md`, `docs/EVS_VX11A5_ENGINE_PROBE.md`.

### License / Activation

- `TrialManager` owns the 1-day trial; `LicenseManager` owns the 9-digit registration code
  generated from the 9-digit install code (`HMAC-SHA256(secret, "evcam-short-v1|install") % 1e9`).
- Fixed universal codes, 6-digit short codes and ECDSA long codes were removed in v154.
  Do not reintroduce a code that bypasses the install-code binding.
- Trial markers are written to prefs, external media dirs, public storage and
  `/data/local/tmp`; keep this behavior when refactoring. Clock rollback ends the trial.
  v153 trial markers are migrated so upgrading does not grant a new day.
- `MainActivity`, `EvsRecordingService`, `BootReceiver` and `CameraForegroundService`
  use `LicenseManager.isUsable()` (activated OR trial active), not `isActivated()`.
- Trial expiry opens `LicenseActivity` with `EXTRA_TRIAL_EXPIRED`, showing the two
  "机哥微信" QR images (`pay_wechat_jige1/2`).

### QR Log / QR Playback

- `FileTransferServer` serves `/logs` and `/api/logs` for session log browsing/download,
  and `/videos` and `/api/videos` for video/photo playback and download.
- `QrLinkDialog` starts the server and shows the WiFi URL as a QR code.
- Entry points: Settings, Camera diagnostics, Logcat viewer (logs); video/photo playback
  fragments (videos).
- Keep both pages on the same port and require the phone and car to be on the same WiFi.

### Remote Control Architecture

Remote bots (DingTalk / Telegram / Feishu / heartbeat) are retained but disabled:
`RemoteFeatures.ENABLED = false` (v136). All handlers still route through
`remote/RemoteCommandDispatcher` if re-enabled.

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
# Hook / EVS logs
adb logcat -v time -s EvsHook:V EvsCaptureStarter:V EvsRawClient:V \
  EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V

# Native engine and hook
adb shell 'pidof evsengine evsapp'
adb shell 'ls -l /data/local/tmp/evs9_hook.so'
adb shell 'tail -n 100 /data/local/tmp/hook_trace.log'
adb shell 'tail -n 100 /data/local/tmp/evs9_engine.log'

# 360 soft pause
adb shell 'ls -l /data/local/tmp/evcam_hook_pause'

# Socket / recordings
adb shell 'ss -xlnp 2>/dev/null | grep evcam'
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'

# EVS HAL
adb shell 'lshal | grep -i evs'
```

`init.svc.evsengine` stays `stopped` in hook mode (started via `setsid`, not init);
use `pidof evsengine` and `@evcam_evs` for health checks.

```bash
# Camera2 hardware info (internal fallback only)
adb shell dumpsys media.camera
```
