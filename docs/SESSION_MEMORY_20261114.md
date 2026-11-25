# EVS 四路录制项目记忆（2026-11-14）

> 用途：下次继续时的完整上下文。实车结论优先于早期文档。

## 1. 当前目标

在 EVCam（`com.kooo.evcam`）里实现：

1. 打开记录仪时主动调用车机摄像头 / 触发 EVS 出流；
2. 四路原始画面进入 EVCam 的录制与存储机制；
3. 分段录制、循环覆盖，最终目标是停车/行车监控。

## 2. 车机与 ADB

```text
设备：ECARX VX11_A3（豪越 L）
系统：Android 11（API 30），se1000，userdebug
Camera2：getCameraIdList().length == 0
ADB：172.20.10.2:5555，root 可用
```

当前最后一次连接时间：2026-11-14 13:21 左右。

## 3. 代码状态

分支：`feature/reverse-engineering`

最近提交：

```text
16bbb69 fix: swap EVS front and back camera mapping
f60eccb feat: record four EVS lanes into EVCam storage
196de48 [文档] 归档 EVS 四路相机调研方案与结果及复现步骤
86d5d01 [优化] EVCam 接入四路 EVS 实时预览，移除 360 录屏与多余入口
```

当前工作区干净。

### 关键文件

| 文件 | 作用 |
| --- | --- |
| `EVCam/.../EvsRawClient.java` | 连接 `@evcam_evs`，读 40 字节头 + YUYV 帧；新增 `RawListener` 给录制器 |
| `EVCam/.../EvsVideoRecorder.java` | 单路 YUYV → NV12 → MediaCodec H.264 → MediaMuxer |
| `EVCam/.../EvsRecordingManager.java` | 四路 cam0..3 → `back/right/left/front`，分段与存储清理 |
| `EVCam/.../MainActivity.java` | EVS 预览叠加、自动启动录制、打开 App 时请求原生 AVM |
| `EVCam/.../StorageCleanupManager.java` | 新增 `cleanupNow()`，换段时立即清理 |
| `avm_probe/avm_evs_hook.cpp` | GOT hook `evsrenderengine`，发送间隔 200ms（5fps） |
| `avm_probe/libevs_hook.so` | 当前车机 `/data/local/tmp/libevs_hook.so` 使用的版本 |

### 机位映射（2026-11-14 用户确认）

```text
cam0 = 后
cam1 = 右
cam2 = 左
cam3 = 前
```

已同时修改：

- `EvsRecordingManager.POSITIONS = {"back", "right", "left", "front"}`
- `MainActivity.setupEvsRawPreview()` 的 `textures = {textureBack, textureRight, textureLeft, textureFront}`

APK 已安装：`1.7.3-test-11141332`（versionCode 93），但用户尚未完成前后画面的最终目视确认。

## 4. 已实测通过的部分

### 4.1 编码/封装

已用真实 EVS 帧写出 MP4：

```text
20261114_130920_front.mp4   33K
20261114_130920_right.mp4  110K
20261114_130920_left.mp4   111K
20261114_130920_back.mp4    74K
```

`MediaMetadataRetriever` 验证：

```text
w=1280
h=800
rotation=0
frame=1280x800
```

抽取的左摄画面正常（鱼眼、车身、地库环境），说明：

- YUYV → NV12 正确
- `OMX.hantro.video.encoder.avc` 可用
- MediaMuxer 封装正常
- 四路文件命名/分段/存储目录正常

### 4.2 连续一分钟

2026-11-14 13:13:12 开始的段在 13:14:12 正常关闭：

```text
front 2.5MB
back  2.3MB
right 1.9MB
left  1.6MB
```

说明在 EVS 持续出流时，录制链路可以连续跑满一个分段。

## 5. 当前车机状态（2026-11-14 13:21）

```text
evsapp          pid 31822
evsrenderengine pid 31747（带 LD_PRELOAD，socket @evcam_evs 监听）
com.kooo.evcam  pid 31943（正在运行）
```

当前 **没有恢复原生服务**，跑的是 `avm_probe/start_evs_capture.sh` 启动的 hook 链路。

恢复原生：

```bash
cd /Users/lanlan/Desktop/吉利汽车/EVCam/EVCam
./avm_probe/stop_evs_capture.sh
```

## 6. 常用命令

### 启动 hook 链路

```bash
cd /Users/lanlan/Desktop/吉利汽车/EVCam/EVCam
./avm_probe/start_evs_capture.sh
```

### 安装当前 APK

```bash
adb install -r -d EVCam-evsrec-v1.7.3-20261114-release.apk
```

### 看帧/录制日志

```bash
adb logcat -d -v time | grep -E "EvsRawClient|EvsRecordingManager|EvsVideoRecorder"
adb shell ls -lh /sdcard/DCIM/EVCam_Video | tail
```

### 停止

```bash
adb shell am force-stop com.kooo.evcam
./avm_probe/stop_evs_capture.sh
```

## 7. 交付物

```text
/Users/lanlan/Desktop/吉利汽车/EVCam/EVCam/EVCam-evsrec-v1.7.3-20261114-release.apk

versionName: 1.7.3-test-11141332
versionCode: 93
SHA-256: 788ec3c0dd6a9dd1428840bd67cd9a34d490f53f8b279bbd7d916efe81872142
```

## 8. 下一步优先级

1. **用户目视确认前后映射**（已安装 APK）；
2. 解决 EVS 出流不能长期保持的问题（见 `docs/EVS_ISSUES.md` 第 1 条）；
3. 把 `EvsRawClient` + `EvsRecordingManager` 搬进前台服务，避免 App 退后台被冻结；
4. 评估直接做 EVS HAL 客户端（`openCamera` + `startVideoStream`），彻底摆脱对原生 AVM 的依赖；
5. 视用户需求调整码率/帧率/保留时长。

---

## 9. 2026-11-14 晚间补充（“打开 App 空白”排查）

- 现象：车机重启后打开 EVCam，四格黑屏（有“前/右/左/后”标签但无画面）。
- 根因：重启后 `libevs_hook.so` 不再注入 `evsrenderengine`，
  `/data/local/tmp` 里没有 `@evcam_evs` socket，App 收不到任何帧。
  车机原生服务 pid 会回到 34x/39x（stock，无 hook）。
- 关键结论：**App 本身无法用 root 启动 hook**（App 是 `u0_a140`，`/system/xbin/su`
  是 `root:shell` setuid，App 不在 shell 组，无法执行）。
  所以每次车机重启后，必须先 ADB 跑一次 `./avm_probe/start_evs_capture.sh`。
- 本轮代码修复（提交 `03736a7`）：
  1. `MainActivity` 顶部新增 EVS 状态条：未连接 / 等待出流 / 帧计数；
  2. 断流超过 3 秒自动重新请求原生 AVM（`requestNativeAvm`），做保活；
  3. `EvsRawClient` 增加 `getLastFrameUptime()` / `getFrameCountSummary()`。
- 待办：把 hook 做成开机自启（需要写 /system，与“不改系统”约束冲突），
  或直接实现 EVS HAL 客户端（root daemon），彻底摆脱“重启后手动 start”。

### 当前 IP / ADB 备注

- 车机热点 IP 会漂移（本次从 172.20.10.2 变到 192.168.71.185），
  且 Wi-Fi 频繁 offline。连不上时用 `adb mdns services` 或子网扫 5555。

---

## 10. 2026-11-14 夜：暂停并确定下一阶段

- 用户确认下一步采用**方案 2：直接 EVS HAL 客户端**。
- 已把完整方案、风险、探针设计、验收标准、恢复检查清单写入：
  `docs/NEXT_SESSION_PLAN.md`
- 当前暂停工作，等用户下次连接 ADB 后继续。
- 恢复时先看 `docs/NEXT_SESSION_PLAN.md` 第 7 节检查清单。

---

## 11. 2026-11-20：本地 ADB 自动启动验证成功

- 车机重启后 ADB IP 漂到 `192.168.53.14:5555`，root 正常。
- 新 APK v95（`1.7.3-test-11202105`）已安装。
- App 首次启动生成 ADB 密钥，公钥已加入 `/data/misc/adb/adb_keys`。
- 实测：打开 App，未手动跑脚本，自动出现：
  `EVS 出流中 帧=79/70/45/95`
  并开始写 `20261120_210615_*.mp4`。
- 车机桌面/设置可正常打开，说明 hook 启动没有破坏系统 UI。
- 详细方案与排查：`docs/LOCAL_ADB_AUTOSTART.md`
- 注意：重装/清数据会生成新密钥，需要重新授权；`stop adbd; start adbd`
  可能关闭 Wi-Fi ADB 5555，操作前最好有 USB 或准备重启车机。

---

## 12. 2026-11-20 21:07：自动启动 + 首段录制成功，但 AVM 60 秒后关流

实测打开 App、不手动跑脚本：

```text
1. App 通过本地 ADB 启动 hooked evsrenderengine / evsapp
2. @evcam_evs 监听建立
3. 状态条：EVS 出流中 帧=262/202/148/304
4. 第一段 60 秒完整录制：
   back 2.2MB / front 2.5MB / left 1.2MB / right 1.7MB
5. 21:06:54 后帧停止；keep-alive 每 4 秒重新请求 AVM，但没有恢复出流
6. 21:07:15 正常换段，新段 0 字节
7. 车机桌面、设置可以正常打开
```

结论：

- “打开 App 自动启动摄像头 + 录制”已经打通；
- 剩下的阻塞是原生 AVM 会话约 40~60 秒后关闭，且 P/ACC OFF 下重新请求不生效；
- 最终解决仍然需要方案 2（直接 EVS HAL 客户端 daemon），不依赖原生 AVM。

当前车机可能仍在 hooked 状态，恢复原生：

```bash
cd /Users/lanlan/Desktop/吉利汽车/EVCam/EVCam
./avm_probe/stop_evs_capture.sh
```

---

## 13. 2026-11-20 21:10：从 stock 状态完整验证自动启动

流程：

```text
1. 恢复 stock：kill hooked evsapp/evsrenderengine，start evsapp/evsrenderengine
2. 确认没有 @evcam_evs socket
3. 只打开 EVCam（不跑任何脚本）
4. App 通过本地 ADB 自动启动 hooked 引擎
5. socket @evcam_evs 建立
6. 状态条：EVS 出流中 帧=146/120/101/161
7. 录制文件：
   20261120_210928_back.mp4  1.7M
   20261120_210928_front.mp4 1.8M
   20261120_210928_left.mp4  1.1M
   20261120_210928_right.mp4 1.3M
8. 打开车机设置、回桌面、再回 App 都正常
```

结论：

- “打开 App 自动调摄像头 + 录制”已验证通过；
- 当前 APK：v96（`1.7.3-test-11202110`）；
- 仍需解决：原生 AVM 会话约 40~60 秒后关闭，keep-alive 会重试但 P/ACC OFF 下不一定恢复；
- 最终方案仍是 EVS HAL daemon。

---

## 14. 2026-11-20 21:45：方案 2 直连 EVS 成功，360 不再覆盖

- `evs_client_probe` 实车跑通：
  - camera list: `avm`, `apa`, `rvc`
  - `openCamera("avm")` + `startVideoStream` 成功
  - 25fps，真实 8,196,096 字节 5120x800 YUYV banner
  - root daemon 里 `mmap` 成功，抽出的 front slice 是真实夜间道路画面
- `evs_camera_daemon` 已实现：
  - 直连 EVS HAL，不经过 hook/原生 360
  - 切四路 1280x800，走 `@evcam_evs`，10fps
  - App 的 `EvsCaptureStarter` 改为启动 daemon
  - App 移除了 `requestNativeAvm`，不再弹 360
- 实车验证：
  - `EVS 出流中 帧=46/46/46/46` -> `880/880/880/880`
  - 第一段 60 秒四路各 3.9~4.0MB
  - 第二段继续，设置/桌面/EVCam 都正常
  - `lshal` 显示 `1/3`，与原生服务共存
- 新 APK：v97（`1.7.3-test-11202143`）
- 详细文档：`docs/EVS_HAL_CLIENT_PROBE.md`
