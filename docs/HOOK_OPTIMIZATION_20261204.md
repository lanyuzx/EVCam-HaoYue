# 26 款 Hook 取流优化评估（2026-12-04）

> 范围：只改本地仓库（worktree `wt-26-hook`，分支 `feature/haoyue-l-2026`）。
> 不改车机、不安装 APK、不动系统服务。实车验证已在上一轮完成（4×1280×800@~21fps）。

## 1. 现状（v157 / `evs9_hook.cpp`）

数据通路：

```
evsengine
  libevs_service.so  GOT[JUMP_SLOT] = hidl_handle::operator=
        │  deliverFrame / updateFrame 两个调用点
        ▼
  hook_hidl_assign()
        │  dup(dmabuf fd) → RawFrame 队列
        ▼
  capture_thread：20ms 稳定判定 → 切 4 lane → PendingFrame
        ▼
  queue_sender_thread → @evcam_evs（40B 头 + YUYV）
```

App 侧：`EvsCaptureStarter(HOOK_MODE=true)` 重启 evsengine 注入；`EvsRawClient` 读 `@evcam_evs`；`EvsVideoRecorder` 目标 10fps。

## 2. 实测发现的问题

| # | 问题 | 证据 | 影响 |
|---|---|---|---|
| 1 | **限频未生效/重复入队** | 3s 抓到 64–65 帧/路 ≈ 21fps，源码 `SEND_INTERVAL_MS=100` 本应 10fps | 2× 带宽与 CPU；PTS 量化时丢帧 |
| 2 | **两个调用点都会触发** | `deliverFrame@0x1bb60` 与 `updateFrame@0x1b34c` 共用同一个 GOT 槽 | 同一帧可能入队两次 |
| 3 | **BufferDesc 字段按 A11 解析** | 实机 `hdr: 1400 02d0 1400 0000 0014 000f ...` = w=5120,h=720,stride=5120,pixelSize=0,format=0x14,usage=0xf | 日志误导；非横幅回退路径的 w/h/fmt/stride 错误 |
| 4 | **`camera_index_for(self)` 不稳定** | `self` 是 `CameraDevice` 内部环形槽的 handle，同一路会落多个槽 | 限频被拆到多个 key，进一步失效 |
| 5 | `hook_trace.log` 无上限 | 每帧 append | 长时间运行占空间 |
| 6 | `nhv` 判空写法告警 | `int nhv[8]; nhv ? ...` | 无实际危害，但不严谨 |

## 3. 改动方案（最小、可回退）

1. **全局 10fps 节流**：一帧 5120×800 横幅切 4 路，所以直接对“横幅捕获”限频即可；
   不再依赖 `camera_index_for(self)`。同时天然去重（两个调用点只保留一个）。
2. **修正 Android 9 BufferDesc 布局**：`w@0 h@4 stride@8 pixelSize@0xc format@0x10 usage@0x14 bufferId@0x18 handle@0x20`。
3. **native_handle 安全读取**：先读 3 个 int，校验 `numFds==1` 再取 `data[0]`。
4. **日志上限**：`hook_trace.log` 超过 512KB 自动轮转为 `.old`。
5. **可配置帧率**：`EVCAM_HOOK_FPS`（默认 10），方便实车调 15/20fps。
6. **接入**：`HOOK_VERSION` 升到 `v4-10fps-a9-layout`，重新编译 `.so` 并替换
   `app/src/main/assets/evs_hook/evs9_hook.so`、`avm_probe/evs9_hook.so`。
7. **版本号**：`versionName` 换成当前时间戳（不改 versionCode）。

## 4. 不改的部分

- 注入方式（`stop evsapp/evsengine` + `LD_PRELOAD` + `start evsapp`）保持不变；
- `@evcam_evs` 协议、40B 头、lane 切分、暂停文件保持不变；
- App 端 `EvsRawClient` / `EvsRecordingManager` / `EvsVideoRecorder` 不动。

## 5. 验证（全部本地）

- [ ] 用 NDK 28.2 编译 `evs9_hook.cpp`，检查无 libc++ 依赖；
- [ ] `gradlew.bat :app:assembleDebug` 通过（验证 Java/资源/NDK 集成）；
- [ ] 检查 asset 中的 `.so` 与 `avm_probe/evs9_hook.so` 哈希一致；
- [ ] 不安装、不注入车机。

## 6. 风险

- 全局节流后，如果厂商未来改成“每路独立 BufferDesc”（非横幅），需要回退到 per-camera 节流；
  代码里保留 `banner` 判断与 `send_single_frame` 回退路径。
- 10fps 是 App 编码目标；实车若希望更流畅可设 `EVCAM_HOOK_FPS=15`，但编码器仍按 10fps 量化。
