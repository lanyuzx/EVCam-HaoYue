# 14 · 术语表

> 快照：2026-12-09｜按拼音/字母混排，括号内为代码或文档中的实际写法

## A–E

| 术语 | 含义 |
|---|---|
| **AVM** | Around View Monitor，环视/360 全景。本项目里 `avm` 也是车机 EVS 摄像头名 |
| **AVM 避让** | 检测到原厂 360/倒车时暂停自建 EVS，退出后恢复 |
| **Banner（横幅）** | 车机 EVS 输出的 5120×800 四路横向拼接帧 |
| **Camera2** | Android 标准相机 API。本车可用摄像头数为 0，仅作历史兜底 |
| **CBR/VBR** | 恒定/可变码率。编码优先 CBR，不支持则 VBR |
| **daemon** | `evs_camera_daemon`，直连 EVS HAL、切四路、发 socket 的原生进程 |
| **DAEMON_VERSION** | daemon 二进制自带版本标记，当前 `v113-10fps`，替换二进制才递增 |
| **EVS** | Exterior View System，车机环视 HAL（`android.hardware.automotive.evs@1.0`） |
| **EVS2** | hook 共享内存握手字（`SHM_HELLO`） |

## F–L

| 术语 | 含义 |
|---|---|
| **flavor** | 构建变体：`standard` / `platform`(shell) / `system`(uid 1000) |
| **GOP** | 关键帧间隔。标准/清晰 2s，证据 1s |
| **hook** | 通过 `LD_PRELOAD` 注入原厂 `evsrenderengine` 旁路取帧；v163 起默认关闭 |
| **installCode（安装码）** | 9 位数字，按设备 install_id 生成，用于换注册码 |
| **licenseCode（注册码）** | `HMAC-SHA256(secret,"evcam-short-v1\|"+安装码)%1e9`，9 位 |
| **marker（接管标记）** | `cacheDir/evs_hook_takeover.marker`，记录曾 hook 接管，供启动时判断是否需恢复 stock |
| **mask（机位掩码）** | bit0 后/bit1 右/bit2 左/bit3 前，默认 `0xF` |

## M–R

| 术语 | 含义 |
|---|---|
| **moov** | MP4 索引原子；未写完的文件不可播 |
| **PTS** | 显示时间戳，录制以 daemon 的 `timestampNs` 为基准 |
| **Recovered** | 启动时发现的孤儿 `.tmp` 的隔离目录 |
| **RVC** | Rear View Camera，倒车影像 |
| **stock（原厂）** | 车机自带 360/倒车服务（`evsrenderengine`/`evsapp`） |

## S–Z

| 术语 | 含义 |
|---|---|
| **SHM** | 共享内存，仅 hook 路径使用（`files/evcam_hook_shm`） |
| **socket `@evcam_evs`** | 抽象 Unix domain socket，daemon 与 App 的帧通道 |
| **supervision（超视模式）** | 左右两个补盲窗同时常显 |
| **trial（试用）** | 首次启动 24 小时，4 处落盘防回拨 |
| **U 盘中转（relay）** | 先写 `UsbPending`，再 5s 周期转存 U 盘 |
| **VHAL** | Vehicle HAL，车信号（转向/车门/速度）来源之一，经 gRPC |
| **VX11_A3** | 豪越 L 车机平台代号 |
| **watchdog（看门狗）** | 6s 巡检，8s 断流/5s 无首帧重启 daemon |
| **YUYV** | 原始帧格式，1280 宽 → stride 2560 字节/行 |
| **孤儿 `.tmp`** | 进程被杀/封片失败留下的未完成分段 |

## 机位对照（务必记牢）

| cameraId | 代码位置 | 画面 | mask |
|---:|---|---|---:|
| 0 | `back` | 后 | bit0 |
| 1 | `right` | 右 | bit1 |
| 2 | `left` | 左 | bit2 |
| 3 | `front` | 前 | bit3 |

## 置信度标签

| 标签 | 含义 |
|---|---|
| 已实测 | 有车机日志/截图/文件证据 |
| 代码确认 | 源码可确定，未在当前实车复测 |
| 经验判定待实车 | 基于历史与代码推断，必须实车验证 |
| 未验证 | 仅方案/推测 |