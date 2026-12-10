# 05 · 补盲与车信号

> 快照：2026-12-09｜主实现：`BlindSpotService`（2581 行）、`BlindSpotFloatingWindowView`、`BlindSpotSettingsFragment`、`VhalSignalObserver`、`CarSignalManagerObserver`、`LogcatSignalObserver`、`DoorSignalObserver`、`VhalNative`
> 状态：代码完整，**实车触发未验收**；v163 起侧栏入口隐藏，仍可通过超视模式/悬浮窗使用

## 1. 能力

| 能力 | 说明 |
|---|---|
| 转向灯联动 | 打左/右转向，弹出对应侧画面；超时后收起 |
| 车门联动 | 开门显示对应侧，关门延迟收起 |
| 超视模式（双窗） | 左右两个补盲窗同时常显，可拖拽缩放 |
| 主屏独立悬浮窗 | 独立于主录制界面的补盲窗 |
| 副屏显示 | 有副屏时投到副屏；本车无副屏，入口按 `DisplayManager` 隐藏 |
| 状态栏动效 | 5 种动效 + 颜色/透明度 |
| 模拟按钮 | 调试用悬浮按钮，手动触发左右 |
| 全景避让 | 原厂 360 出现时暂停 EVS（与 `AvmForegroundMonitor` 协同） |
| 画面矫正 | 鱼眼/预览矫正参数，按机位单独存 |

## 2. 三种触发信号源

`AppConfig.TRIGGER_MODE_*`：

| 模式 | 值 | 适用 | 实现 |
|---|---|---|---|
| `auto` | `auto` | **豪越 L 默认** | 同时探测 CarSignalManager / VHAL / Logcat，谁有信号用谁 |
| `vhal_grpc` | `vhal_grpc` | 银河 E5 / 26 款星舰 7 | `VhalSignalObserver` + `VhalNative`（gRPC 到 vehicle HAL） |
| `car_signal_manager` | `car_signal_manager` | 银河 L6/L7 | 反射调用车机 `CarSignalManager` |
| `logcat` | `logcat` | 兜底 | 正则匹配 logcat 关键字 |

兼容别名：`TRIGGER_MODE_CAR_API = vhal_grpc`。

### 2.1 VHAL gRPC

- 本地 gRPC 连车机 vehicle service，`VhalNative` 解析属性批。
- 事件类型：`EVT_TURN_SIGNAL`、`EVT_DOOR_OPEN`、`EVT_DOOR_CLOSE`。
- 自定义按键唤醒可配 `speedPropId`、`buttonPropId`、`speedThreshold`（设置页有输入框）。

### 2.2 CarSignalManager

- 反射拿车机专有 API，监听转向/车门。
- 不同车型方法名/回调不同，属于**车型强绑定**，升级车机系统可能失效。

### 2.3 Logcat 关键字

- 左右转向各配一个关键字串（`turn_signal_custom_left_trigger_log` / `..._right...`）。
- 豪越 L 默认自动探测；其他车型预设（博越 L、L6/L7、E5/星舰 7）在 v163 被**隐藏并迁移到 auto**。

## 3. 关键默认值（`AppConfig`）

| 项 | 默认 | 键 |
|---|---:|---|
| 补盲总开关 | `false` | `blind_spot_global_enabled` |
| 超视模式 | `false` | `supervision_mode_enabled` |
| 长视模式 | `false` | `long_view_mode_enabled` |
| 转向灯联动 | 关 | `turn_signal_linkage_enabled` |
| 转向灯延迟收起 | **10s** | `turn_signal_timeout` |
| 车门联动 | 关 | `door_linkage_enabled` |
| 车门延迟收起 | 见 `getDoorTimeout()` | `door_timeout` |
| 触发模式 | `auto` | `turn_signal_trigger_mode` |
| 预设选择 | `haoyue_l` | `turn_signal_preset_selection` |
| 超视窗默认大小 | 800×600 | `supervision_*_width/height` |
| 超视窗默认位置 | (100,100) | `supervision_*_x/y` |

## 4. 显示链路

```text
转向/车门信号
  → BlindSpotService.onTurnSignal/onDoorOpen
  → 选择相机位置（left/right）
  → EvsRecordingService.subscribePreview(...)（复用现有 daemon/预览，不新开 socket）
  → BlindSpotFloatingWindowView / MainFloatingWindowView 渲染
```

- 补盲**不单独起 daemon**，复用 `EvsRecordingService` 的预览订阅；录制中也能弹。
- 预览订阅者只保留一个：主界面预览与补盲窗会互相接管，代码里明确“只保留一个预览订阅者”。
- 副屏路径走 `DisplayManager` 查找；本车只有 display 0，相关入口隐藏。

## 5. 现状与风险

| 项 | 状态 |
|---|---|
| 代码完整性 | 完整（服务/视图/设置/信号源齐备） |
| 豪越 L 实车转向触发 | **未验收**（经验判定待实车） |
| 侧栏“补盲选项”入口 | v163 隐藏；超视模式入口保留 |
| 副屏 | 本车无副屏，不适用 |
| 与 360 冲突 | 由 `AvmForegroundMonitor` 统一避让，补盲不直接抢摄像头 |

## 6. 故障模式

| 现象 | 检查 |
|---|---|
| 打转向无反应 | 日志看命中的信号源；`CarSignalManager` 反射是否抛异常；VHAL 是否连上；Logcat 关键字是否匹配 |
| 弹窗不消失 | `turn_signal_timeout` / `door_timeout`；信号源是否一直上报“开” |
| 补盲窗黑屏 | EVS 预览是否在跑；daemon 是否被 360 停掉；是否被主界面预览抢占订阅 |
| 补盲与录制同时卡 | 读线程被阻塞；确认预览是 90ms 节流、录制走独立回调 |
| 副屏入口不见 | 正常：`DisplayManager` 无副屏 |