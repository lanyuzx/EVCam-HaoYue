# C 方案：360 期间用备用 EVS 摄像头继续录像

> 状态：**2026-12-05 实测否决**。`apa`/`rvc` 设备不存在，`avm` 不支持双客户端同时出帧，详见 [探测结果](C方案_探测结果.md)。
> 适用车型：VX11_A3 / 24-25 款豪越 L（Android 11，EVS HAL）
> 不适用：23 款 VF11-A2 / IHU518G（Android 9，无 EVS）

---

## 一、目标

当前行为：

```text
打转向灯 / 挂倒挡
  -> 原车 360 打开 avm 摄像头
  -> EVCam 检测到 360
  -> pauseForAvm(): 关闭当前 mp4 + killall evs_camera_daemon
  -> 360 期间录像停止
  -> 360 退出后重启 daemon，开新分段
```

目标：

```text
360 使用 avm 摄像头
EVCam 改用另一个 EVS 摄像头（rvc / apa / 单独摄像头）
  -> 360 正常工作
  -> EVCam 继续录像
  -> 360 退出后切回 avm
```

注意：C 方案能保证“360 期间还有录像”，但是否还能保持完整四路，取决于备用摄像头提供的是
四路 banner 还是单路画面。这个必须先探测。

---

## 二、为什么选 C

已知：

- 原车 360 使用 EVS `avm` 摄像头；
- 我们之前的 daemon 也打开 `avm`，于是冲突；
- 之前的探针看到过 `avm` / `apa` / `rvc` 这些 EVS camera id；
- EVS HAL 之前显示 `1/3` 客户端，但 `avm` 是否独占需要实测。

如果 `rvc` / `apa` / 单独摄像头不被 360 占用，就可以：

```text
360 用 avm
EVCam 用 rvc/apa/单独摄像头
```

两边各用各的摄像头，互不抢，录像就不用停。

---

## 三、必须先探测的未知项（连 ADB 后第一步）

### 3.1 EVS 摄像头列表

用 `avm_probe/evs_client_probe` 或 daemon 日志确认：

```text
IEvsEnumerator.getCameraList()
  camera[0] = ?
  camera[1] = ?
  camera[2] = ?
  camera[3] = ?
```

重点确认是否存在：

```text
avm
apa
rvc
单独的四个鱼眼摄像头 id
```

### 3.2 每个摄像头的帧布局

对每个 camera id 记录：

```text
width / height / format / stride / 实际 buffer 大小
```

需要判断：

- 是否也是 `5120x800 YUYV` 四路 banner；
- 还是单路 `1280x800` / `1920x720`；
- 是否和 `avm` 一样的切片规则。

### 3.3 360 激活时哪些摄像头被占用

分别在以下状态探测：

```text
正常行驶
打左转向灯（原车 360 出现）
打右转向灯
挂倒挡
```

对每个 camera id 尝试 `openCamera`：

```text
成功 + 有帧 -> 可用
openCamera 失败 / 无帧 -> 被占用或不支持
```

### 3.4 多摄像头并发

测试：

```text
同时打开 avm + rvc
同时打开 avm + apa
只打开 rvc（360 用 avm）
```

确认：

- 原车 360 是否仍然正常；
- 我们的备用摄像头是否持续出帧；
- CPU/温度是否可接受。

### 3.5 备用摄像头的画面含义

需要确认：

```text
rvc 是倒车后视？
apa 是泊车/环视？
单独摄像头分别是前/后/左/右？
```

如果备用摄像头只有后视，那么：

- 倒挡：可以录后视，满足需求；
- 转向灯：可能只有后视或无合适画面，需要再评估。

---

## 四、方案架构（待探测后细化）

### 4.1 daemon 侧

给 `evs_camera_daemon` 增加“摄像头模式”：

```text
模式 A（默认）：打开 avm，四路切片，@evcam_evs
模式 B（备用）：打开 rvc/apa/单独摄像头，按实际布局发送
```

切换方式（三选一，探测后定）：

1. **控制 socket**
   - 新增 `@evcam_evs_ctrl`；
   - App 发送 `MODE AVM` / `MODE BACKUP` / `PAUSE`；
   - daemon 收到后关闭当前 camera，打开目标 camera，不退出进程。
2. **启动参数**
   - App 在检测到 360 时，用不同参数重启 daemon：
     ```text
     evs_camera_daemon --camera rvc
     ```
   - 缺点：进程重启有几秒空窗。
3. **自动降级**
   - daemon 同时打开 `avm` + 备用摄像头；
   - `avm` 无帧超过 N 毫秒时自动切备用；
   - 优点：不需要控制通道；
   - 风险：同时打开两个摄像头可能影响 360。

推荐优先做 **1 控制 socket**，其次 3 自动降级。

### 4.2 App 侧

现有 `AvmForegroundMonitor` 已经能判断 360 / 倒车是否活跃。

C 方案下：

```text
检测到 360
  -> 不再 pauseForAvm() 杀 daemon
  -> 发送 MODE BACKUP 给 daemon
  -> 继续录制

360 退出
  -> 发送 MODE AVM
  -> 切回 avm
```

需要新增：

- 设置项：
  ```text
  360 时使用备用摄像头继续录像（实验）
  ```
  默认关闭，避免影响现有稳定行为。
- 控制通道客户端（LocalSocket）。
- 备用摄像头不可用时的回退：
  ```text
  回退到现在的 pause/kill 行为
  ```
- 状态提示：
  ```text
  通知栏/状态条：360 中，使用备用摄像头录制
  ```

### 4.3 录制侧

取决于备用摄像头的布局：

#### 情况 1：备用也是 5120x800 四路 banner

- 现有切片逻辑不变；
- 录制仍是 4 路，只是 source 从 avm 切到备用；
- 文件名/回放不变；
- 这是最理想的情况。

#### 情况 2：备用是单路画面

需要决定：

- 只录这一路（例如后视），命名为 `back` 或 `360`；
- 或把这一路复制到对应位置，其他通道空着；
- 回放/上传逻辑要能处理“360 期间只有单路”的分段。

建议：

```text
备用摄像头画面单独存为：
  yyyyMMdd_HHmmss_backup.mp4
或映射到对应机位：
  yyyyMMdd_HHmmss_back.mp4
```

具体命名在探测后定。

---

## 五、实施阶段

### Phase 0：ADB 探测（必须先做）

- [ ] 列出 EVS camera id
- [ ] 记录每个 camera 的帧布局
- [ ] 测试 360 激活时哪些 camera 可用
- [ ] 测试 avm + 备用并发
- [ ] 确认备用画面含义

产出：

```text
docs/C方案_探测结果.md
```

### Phase 1：daemon 支持备用摄像头

- [ ] daemon 增加启动参数或控制 socket
- [ ] 支持打开 rvc/apa/单摄像头
- [ ] 保持 `@evcam_evs` 协议兼容
- [ ] 备用画面布局适配

### Phase 2：App 切换逻辑

- [ ] `AvmForegroundMonitor` -> 发送 MODE BACKUP / MODE AVM
- [ ] 增加实验开关
- [ ] 备用不可用时回退 pause/kill
- [ ] 状态提示

### Phase 3：录制/回放适配

- [ ] 单路/多路命名
- [ ] 回放显示
- [ ] 存储清理不误删

### Phase 4：实车验证

- [ ] 正常行驶
- [ ] 左/右转向灯
- [ ] 倒挡
- [ ] 360 反复进出
- [ ] 长时间运行
- [ ] CPU/温度

---

## 六、验收标准

必须全部满足：

1. 原车 360 正常打开，不卡死；
2. 360 期间 EVCam 仍在写文件；
3. 360 退出后切回 `avm`，录像连续；
4. 文件可正常回放；
5. 转向灯/倒挡反复触发不崩溃；
6. CPU/温度不高于当前 v120。

如果备用摄像头只有单路：

- 验收改为“360 期间至少有一路录像”，
- 并在设置/文档里写清楚。

---

## 七、风险与回退

| 风险 | 处理 |
| --- | --- |
| `rvc`/`apa` 也被 360 占用 | 换其他 camera id；都不行则回到 A 方案（共存测试）或 D（hook） |
| 备用摄像头只有后视 | 倒挡可用；转向灯只能录后视或回退暂停 |
| 同时打开两个摄像头影响 360 | 改为按需切换（控制 socket） |
| daemon 切换时丢帧 | 接受 1~2 秒空窗；记录在文档 |
| 单路录制导致回放/上传异常 | Phase 3 适配命名和回放 |
| 实验模式不稳定 | 默认关闭，保留现有 pause/kill 行为 |

回退：

```text
设置里关闭“360 时使用备用摄像头继续录像”
-> 恢复现在的暂停/恢复逻辑
```

---

## 八、需要准备/确认

连 ADB 前请确认：

1. 车机 ADB 可连（USB 或 Wi-Fi 5555）；
2. 当前安装的是平台版 v120 或更新；
3. 允许临时替换 `/data/local/tmp/evs_camera_daemon`；
4. 可以接受实车测试时反复打转向灯/挂倒挡。

连上后我会先跑：

```bash
# 摄像头列表
adb shell 'su 0 /data/local/tmp/evs_client_probe --list'

# 当前 daemon 日志
adb shell 'su 0 cat /data/local/tmp/evs_camera_daemon.log'

# EVS HAL 客户端
adb shell 'su 0 lshal | grep -i evs'
```

然后输出探测结果，再决定 daemon 的具体改法。

---

## 九、相关代码

```text
avm_probe/evs_client_probe.cpp                  EVS camera 探测
avm_probe/evs_camera_daemon.cpp                 daemon 主逻辑
EVCam/.../EvsCaptureStarter.java                daemon 启动/重启
EVCam/.../EvsRawClient.java                     @evcam_evs 客户端
EVCam/.../EvsRecordingService.java              pauseForAvm / resumeAfterAvm
EVCam/.../AvmForegroundMonitor.java             360/倒车检测
EVCam/.../EvsRecordingManager.java              录制分段
EVCam/.../EvsVideoRecorder.java                 编码
```

---

## 十、下一步

1. 等车机连上 ADB；
2. 跑 Phase 0 探测；
3. 把结果写进 `docs/C方案_探测结果.md`；
4. 根据备用摄像头能力，决定：
   - 四路 banner -> 直接切换，最理想；
   - 单路后视 -> 360 期间录后视；
   - 不可用 -> 回到 A（共存）或 D（hook）。
