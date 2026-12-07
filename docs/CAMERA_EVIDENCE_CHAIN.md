# 26 款摄像头数据 · 证据链入口

> 完整证据包在**仓库外**（含厂商二进制，避免提交到 GPL 仓库）：
> `E:\GREEY\code\EVCam\captures\26_20261204\`（相对仓库根：`../captures/26_20261204/`）
> 由 `README.md` 索引，`MANIFEST.sha256` 校验，58 个文件、约 527 MB。

## 内容

| 文档 | 说明 |
|---|---|
| `01-device.md` | VX11-A5/IHU631G、Android 9、SELinux、platform 包崩溃根因 |
| `02-pipeline.md` | MAX9286 → MIPI → MTK ISP(TG2) → EVS HAL → evsengine；进程/线程/fd |
| `03-binary.md` | ELF/符号/GOT(`0x4f7e8`)/调用点(`0x1bb60`,`0x1b34c`)/Binder 事务码 |
| `04-data-format.md` | 5120×800 YUYV、4×1280×800 lane、40B 协议、机位映射 |
| `05-acquisition.md` | Hook 原理、注入步骤、与 HAL/Surface 方案对比 |
| `06-samples.md` | raw/MP4/JPEG 清单（含 65/64 帧样本） |
| `07-troubleshooting.md` | platform 崩溃、EADDRINUSE、8.4fps、ENOTTY 等 |
| `08-reproduce.md` | 从零复现与固件升级回归清单 |
| `09-blindspot-reverse.md` | 补盲/转向灯/倒挡：Camera2 无画面、VHAL UNAVAILABLE、软暂停 vs 连续录制实测 |

## 关键结论（维护时先记住）

1. 车机只有 **1 路真实 camera `avm`**，输出 **5120×800 YUYV**，横向 4 条 1280×800 lane；
2. `dumpsys media.camera` = 0，Camera2 不可用；EVS HAL 单客户端，直连拿不到 buffer；
3. 取流走 `evsengine` 的 `libevs_service.so`，GOT 重定向 `hidl_handle::operator=`；
4. `BufferDesc.memHandle` 在 **0x20**，真实帧大小以 `lseek(fd)` = 8,192,000 为准；
5. `platform` flavor（sharedUserId=shell）在本固件**无法启动**，26 款只用 `standard`；
6. hook 默认 10fps；`EVCAM_HOOK_FPS` 可调；`@evcam_evs` 协议见 `04`。

## 固件升级必查

`08-reproduce.md` 第 11 节有清单：符号、JUMP_SLOT、调用点、memHandle 偏移、
engine_config、fdsize。任一变化都要重新分析，不能直接复用旧偏移。
