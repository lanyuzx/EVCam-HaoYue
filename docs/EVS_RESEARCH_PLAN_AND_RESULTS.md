# EVS 四路环视相机取流 —— 调研方案与结果归档

> 版本：2026-11-08
> 适用：ECARX VX11_A3（吉利豪越系）车机 + EVCam（`com.kooo.evcam`）
> 目的：记录“四路原始相机画面如何取到、如何验证、如何复现”，换电脑后可照此继续。

---

## 0. 摘要（TL;DR）

- 车机**不向普通 App 暴露 Camera2 摄像头**；四路相机由 vendor 的 `evsrenderengine`（360 引擎）独占管理。
- 已打通：**root hook 被动抓帧**（GOT patch + ION 横幅 buffer 复制）→ unix socket → EVCam 实时四路预览。
- 已解决三个硬件/厂商级问题：**DMA 缓存造成的撕裂**、**stride 单位错误造成的横纹**、**引擎二次 init 被 abort**。
- 待验证（关键）：**EVS HAL 是否支持多客户端同时取流** —— 决定“停车/行车监控”能否在不影响原生 360 的前提下实现。
- 硬约束（用户）：不改车机系统、不影响现有车机 App；测试完必须恢复原生。

---

## 1. 背景与环境

| 项 | 值 |
|---|---|
| 车机 | ECARX **VX11_A3**（吉利豪越系） |
| SoC | se1000（arm64） |
| Android | 11（RQ3A.210905.001，userdebug） |
| 权限 | `adb root` 可用，SELinux Permissive |
| 目标 App | EVCam `com.kooo.evcam`（本仓库 `EVCam/`） |
| App 版本（归档时） | v91 / versionCode 91 / `1.7.3-evs5-20261108` |
| Hook | `avm_probe/libevs_hook.so`（64016 B） |
| 设备地址 | 车机热点 `192.168.x.x:5555`，**每次可能变化** |
| 工具链 | Android NDK `28.2.13676358`；JDK 17；adb platform-tools |
| 代码分支 | `feature/reverse-engineering` |

**重要现象**：车机 Camera2 `cameraIds.length == 0`，因此 EVCam 原生录像功能在这台车机上无法使用（日志 `CameraDiag: carModel=galaxy_e5, cameraCount=4`，但不是 Camera2 设备）。

---

## 2. 调研问题清单

| 编号 | 问题 | 状态 |
|---|---|---|
| Q1 | 车机是否向 App 暴露 Camera2 相机？ | ✅ 已确认：没有 |
| Q2 | 四路相机由谁管理？数据从哪来？ | ✅ `evsrenderengine` + EVS/ION |
| Q3 | 原始帧的真实格式/布局/尺寸？ | ✅ 5120×800×2B YUYV 横幅 |
| Q4 | 引擎如何交付帧？能否被动抓取？ | ✅ `StreamHandler::deliverFrame`，GOT hook |
| Q5 | 撕裂/横纹根因与修复？ | ✅ DMA 缓存 + stride 单位 |
| Q6 | 引擎为何被门/窗事件杀死？ | ✅ svm 二次 init 无 deinit |
| Q7 | 原生 360 黑屏/双实例根因与规避？ | ✅ 进程 watchdog 重复拉起 |
| Q8 | EVS HAL 是否支持多客户端同时取流？ | ⏳ 待 ADB 恢复后实测 |
| Q9 | P 挡 360 会话 1.2 秒退出是 UI 超时还是硬策略？ | ⏳ 待复测 |
| Q10 | 停车/行车监控（连续录制）可行方案？ | ⏳ 取决于 Q8 |

---

## 3. 调研方法与结果（逐项）

### Q1：Camera2 相机是否存在

**方法**
```bash
adb shell dumpsys media.camera | head
adb shell pm list features | grep camera
# 或看 App 启动日志：
adb logcat | grep -E "CameraDiag|CameraManager"
```

**结果**
- `cameraIds.length == 0`，`Camera2 getCameraIdList() is empty`。
- 结论：普通相机 API 不可用；后续所有取流必须走 vendor/EVS 通道。

---

### Q2 / Q3：帧源与布局

**方法**
1. 反汇编/跟踪 `evsrenderengine` 的 `StreamHandler::deliverFrame` 调用点；
2. 在 `BufferDesc` 上打印 0x00~0x28 字段；
3. `lseek(fd, 0, SEEK_END)` 判断真实 buffer 大小；
4. `mmap` 后按不同 stride 渲染对照。

**结果**
- `BufferDesc`（AOSP EVS V1_0）：`0x00 w / 0x04 h / 0x08 stride / 0x0c pixelSize / 0x10 format / 0x14 usage / 0x18 bufferId / 0x20 memHandle`。
- **vendor 字段不可信**：实测 `1280×3200 / stride=1280 / format=1280`。
- 真实源：ION 横幅 `8 196 096 B = 5120×800×2B`（YUYV，fourcc `0x56595559`），四路各占 1280 宽，fd 末尾多 4096 页。
- 判定规则：fd 大小 ≥ `BANNER_W*BANNER_H*2` → banner 模式。
- **机位映射**：`cam0=前，cam1=右，cam2=左，cam3=后`（用 `cam9_s12_banner.raw` 四格渲染验证）。

**证据文件**
- `样本/cam9_s12_banner.raw`（8 MB 单帧）
- `验证截图/fdump_q0_前视.png` ~ `fdump_q3_后视.png`

---

### Q4：帧交付点与被动抓取（GOT hook）

**方法**
1. 静态分析 `evsrenderengine`：找 `StreamHandler::deliverFrame` 里的 `hidl_handle::operator=@plt` 调用；
2. runtime 扫描引擎可读段，找唯一指向 `dlsym(RTLD_DEFAULT, "_ZN7android8hardware11hidl_handleaSERKS1_")` 的槽；
3. `mprotect RW` → 写 wrapper → 恢复权限；
4. wrapper 中 `x1 = desc + 0x20`，即 `&BufferDesc.memHandle`。

**结果**
- 成功拦截每帧；`calls` 计数实测约 **25 fps 聚合**（4 路交替）。
- wrapper 必须转发并返回 `g_real_assign(self, other)`；`BufferDesc` 必须用 `process_vm_readv` 读取（可能跨未映射页）。
- 该 SoC **不能执行匿名 RWX 内存**（验证：写入 12345 执行出 30813）→ 排除匿名跳板/inline hook。
- JUMP_SLOT 盲 patch 不可用（vendor 重定位布局特殊）。

---

### Q5：撕裂与横纹

**现象 A：行带撕裂**
- 根因：DMA 直写内存，CPU 缓存残留旧行。
- 修复：读前/读后 `ioctl(fd, DMA_BUF_IOCTL_SYNC, {READ|START / READ|END})`。
- 验证：修复后 `fdump seq=N stable=1`，R 挡持续流 `unstable` 计数 0。

**现象 B：画面规则横块纹（像交错/马赛克）**
- 根因：**stride 单位不一致**。hook 原来发 `stride=1280`（像素），App `yuyvToBitmap` 按**字节**用（`row=y*stride`），而 YUYV 一行 1280 像素 = 2560 字节。
- 修复：hook 端 `frame.header.stride = CAM_W * 2 = 2560`（字节/行）。
- 验证：App 状态栏 `stride=2560`，画面干净（`验证截图/四路预览_修复后.png`）。

---

### Q6：引擎被门/窗事件杀死

**方法**
- `logcat | grep EvsCallStack` 抓 signal handler 栈；
- 对照 `svm_mms_event_cb` 日志。

**结果**
```
svm_mms_event_cb: [SRV] Trying to call svm_3rdparty_init twice without deinitializing
→ abort() (libSurroundViewSim.so svm_3rdparty_init+120)
```
- 触发源：`AVM_DOOR_STATE` / `AVM_WINDOW_STATE` transact → `sdk_manager::init_sdk` 二次调用。
- 修复：hook `libvc_avm.so` 中 `svm_3rdparty_init` 的 GOT 槽；第二次及以后调用前先 `svm_3rdparty_deinit()`（无参，vendor 自己的 deinit 路径同款）。
- 验证：多次挂挡/事件后引擎存活，日志出现 `[svm-init] slot @0x... patched` / `svm hook installed hits=1`。

---

### Q7：原生 360 黑屏 / 双实例

**现象**：手动重启链路后，原生 360 两半全黑，只剩按钮。
**根因**：
- `killall` 后系统 watchdog 又拉起 stock 实例，与手动 `LD_PRELOAD` 实例**并存**（`ps` 可见 2 个 `evsrenderengine`）。
- 两个实例争渲染端/服务注册 → 黑屏/异常。
**规避**：
```bash
adb shell 'stop evsapp; stop evsrenderengine; sleep 2; killall evsapp evsrenderengine'
# 再手动起 hooked 实例
```
- 关键：确认 `ps -A | grep evsrenderengine` 只有 **1 个**，且 `/proc/<pid>/environ` 有 `LD_PRELOAD`。
- 被测 hook 本身**不占用相机**，与原生 360 共存不冲突（R 挡已验证）。

---

### Q8（待完成）：EVS HAL 多客户端支持

**调研方案（ADB 恢复后执行）**
1. 枚举服务：
```bash
adb shell lshal | grep -i evs
adb shell service list | grep -i evs
```
2. 检查设备节点与占用：
```bash
adb shell ls -l /dev/video* /dev/ion 2>/dev/null
adb shell lsof 2>/dev/null | grep -E "video|evs"
# 或 fuser（若无 lsof）：
adb shell 'for p in $(pidof evsrenderengine); do ls -l /proc/$p/fd | grep -E "video|dma"; done'
```
3. **多客户端测试**（R 挡原生 360 正在出流时）：
   - 写一个最小 root native 程序（或复用 vendor 的 evs 测试客户端）尝试 `IEvsEnumerator::openCamera`；
   - 观察：能否 open、能否拿到帧；
   - `EBUSY`/`-16` → 独占；成功 → 多客户端可行。
4. 判据与决策：
   - **可多客户端** → 方案 B 可行：EVCam/daemon 直接取流做 24h 监控，加“让行”策略；
   - **独占** → 方案 B 否定；只能 R 挡/360 激活时被动 hook 录制。

**已知信息**：AOSP 的 EVS HAL 参考实现支持多客户端；厂商实现未知。

---

### Q9（待复测）：P 挡 360 会话时长

**方法**：P 挡手动打开车机 360，观察 >10 秒画面是否持续、是否实时。
**意义**：若持续 → 方案 A（App 拉起 360）可用；若 1.2 秒自动退出 → A 失效。

---

## 4. 结果速查表

| 结论 | 证据位置 |
|---|---|
| 无 Camera2 相机 | logcat `CameraDiag: cameraIds=[]` |
| 帧源 = 5120×800 YUYV 横幅 | `样本/cam9_s12_banner.raw` + 四格 PNG |
| 机位 = 前/右/左/后 | `验证截图/fdump_q*.png` |
| hook 可被动抓帧 | `/data/local/tmp/hook_trace.log` 的 `assign in` |
| DMA 缓存修复 | `hook_trace.log` 中 `fdump seq=N stable=1` |
| stride=字节 | App 状态栏 `stride=2560` |
| svm 修复 | `hook_trace.log` 的 `svm re-init n=... deinit first` |
| 双实例黑屏 | `ps` 出现两个 `evsrenderengine` |

---

## 5. 复现步骤（换电脑从零）

### 5.1 环境准备
1. 安装 Android **platform-tools**（adb）；
2. 安装 **Android NDK 28.2.13676358**（或更新，需支持 arm64 clang）；
3. 安装 **JDK 17**（Gradle 构建 EVCam 需要）；
4. 克隆本仓库，切到 `feature/reverse-engineering`。

### 5.2 连接车机
```bash
# 车机开热点/Wi-Fi，扫描 5555 端口（网段可能变化）
for i in $(seq 2 254); do (nc -z -G 1 192.168.8.$i 5555 2>/dev/null && echo "192.168.8.$i:5555 OPEN") & done; wait
adb connect <IP>:5555
adb root
adb shell getenforce   # 期望 Permissive
```

### 5.3 编译与部署 hook
```bash
cd avm_probe
./build_evs_hook.sh
adb push libevs_hook.so /data/local/tmp/
```

### 5.4 启动链路（干净、单实例）
```bash
D=<IP>:5555
adb -s $D shell 'stop evsapp; stop evsrenderengine; sleep 2; killall evsapp evsrenderengine 2>/dev/null'
adb -s $D shell 'setsid env LD_PRELOAD=/data/local/tmp/libevs_hook.so /system/bin/evsrenderengine >/data/local/tmp/evs_engine_hook.log 2>&1 </dev/null &'
sleep 5
adb -s $D shell 'setsid /system/bin/evsapp >/data/local/tmp/evsapp_hook.log 2>&1 </dev/null &'
# 验证：各 1 个进程 + socket 监听
adb -s $D shell 'ps -A | grep -E "evsrenderengine|evsapp" | grep -v grep'
adb -s $D shell 'ss -xlnp | grep evcam'
```

### 5.5 编译安装 App
```bash
export JAVA_HOME=$HOME/development/jdk-17/Contents/Home
cd EVCam
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell am start -n com.kooo.evcam/.MainActivity
```

### 5.6 验证（必须挂 R 挡保持）
```bash
# 帧流：
adb shell 'grep -c assign /data/local/tmp/hook_trace.log'
# App 帧率（每 3 秒一条）：
adb logcat -d | grep "EvsRawClient: frames"
# 实时性：两张间隔 2 秒截图，像素差 > 1 即画面在动
adb shell screencap -p /data/local/tmp/a.png
sleep 2
adb shell screencap -p /data/local/tmp/b.png
```

### 5.7 恢复原生（测试完必须）
```bash
cd avm_probe && ./stop_evs_capture.sh
# 或：
adb shell 'killall evsapp evsrenderengine; sleep 2; start evsapp; start evsrenderengine'
```

---

## 6. 决策树（监控功能走向）

```
EVS HAL 支持多客户端？
├── 是 → 方案 B：EVCam 直接取流（24h 停车/行车监控）
│         + “让行”策略：检测到 360/R 挡 → 立即释放相机
│         + MediaCodec 录制（H.264 + MediaMuxer，YUYV→NV12）
└── 否 → 被动 hook
          ├── R 挡 / 360 激活时：实时预览 + 录制（零干扰）
          └── P/D 挡无 360 时：无画面（车机不出流）
```

**方案 A（App 拉起 360）**：仅在 Q9 证明“P 挡 360 可长期保持”时作为补充。

---

## 7. 文件清单

```
GREEY_HAOYUE/
├── avm_probe/
│   ├── avm_evs_hook.cpp          # hook 源码（GOT patch + banner + DMA sync + svm 修复）
│   ├── libevs_hook.so            # 编译产物（约 64 KB）
│   ├── build_evs_hook.sh         # NDK 直编
│   ├── start_evs_capture.sh      # 启动（旧版，建议用第 5.4 节命令）
│   └── stop_evs_capture.sh       # 恢复原生
├── EVCam/                        # App 源码（v91）
│   └── app/src/main/java/com/kooo/evcam/
│       ├── EvsRawClient.java     # socket 收帧 + 异步转换
│       ├── MainActivity.java     # 四格叠加 + 生命周期
│       └── VendorVisionTestActivity.java  # 调试页（隐藏）
├── docs/
│   ├── EVS_MONITOR_NOTES.md      # 项目记忆 / 后续计划
│   └── EVS_RESEARCH_PLAN_AND_RESULTS.md  # 本文件
├── 样本/cam9_s12_banner.raw      # 单帧 banner 样本
└── 验证截图/                      # 四格渲染 + 修复后截图
```

---

## 8. 风险与合规

- 仅个人学习/研究，非商用；车辆素材不硬画、涂装原创。
- Hook 仅进程内存在，重启即消失；不改 `/system`、不改 vendor APK。
- 测试期间会短暂中断原生 AVM，测试后必须执行 `stop_evs_capture.sh`。
- 未来若实现方案 B（自己开相机），必须实现“让行”策略，禁止在 R 挡/360 会话期间抢占相机。
- 行车监控涉及道路隐私与法规，自行评估使用范围。
