# 转向灯关闭时预览卡顿：日志分析（2026-12-12）

> 车机：VX11_A3，App `1.7.3-test-12112222-plat`，PID 8058
> 场景：主四路预览，左右转向灯打开 → 关闭，期间不点屏幕
> 证据：`turn_signal.log`（24322 行）、`gfxinfo.txt`

## 1. 结论

这次不是主线程卡顿，也不是 EVS 断流录制：

- `Choreographer Skipped` = **0**
- `OpenGLRenderer Davey` = **0**
- gfxinfo：2022 帧，janky 50（**2.47%**），50th 5ms / 90th 7ms / 95th 10ms / 99th 22ms

实际是 **转向灯关闭后，帧源出现约 2.6–2.7 秒空窗**：

```text
12:44:53.462  source daemon -> hook (hook-fresh)   # 转向灯打开，切 hook
12:44:53.617  AVM PENDING -> ACTIVE
12:45:07.098  AVM ACTIVE -> SETTLING               # 转向灯关闭
12:45:10.983  source hook -> none (avm-active)     # hook 停帧，进入空窗
12:45:11.038  AVM SETTLING -> IDLE
12:45:11.543  daemon 开始复制/启动
12:45:13.545  MainActivity EVS raw connected=true  # daemon 连上
12:45:13.693  frames cam0/1/2/3=3225/...           # daemon 首帧
12:45:13.984  source none -> daemon (daemon-fresh)
```

空窗约 `12:45:10.983 -> 12:45:13.693` = **2.71 秒**。

## 2. 为什么会有空窗

1. 转向灯关闭后，原厂盲区/360 渲染停止，hook 引擎不再产生新的 assign 帧；
2. App 的 `EvsFrameSource` 1.5 秒新鲜度到期，`source hook -> none`；
3. `AvmGate` 还要等 4 秒 SETTLING 才回 IDLE；
4. IDLE 后才启动 daemon，daemon 启动 + openCamera + 首帧又需要约 2.5 秒。

所以 preview 在 hook 停帧后没有新帧，直到 daemon 接管。

录制侧：`recording kept`，没有封段/停录；但录像在这 ~2.7 秒同样没有新帧（时间戳会留空）。

## 3. 与 12:40 那次卡顿的区别

12:40 那次是：

```text
PlaybackFragmentNew 创建 + ExpandableVideoGroupAdapter 缩略图 Glide 加载
OpenGLRenderer Davey duration=1433ms
Skipped 45 / 39 frames
```

那是打开视频回看页/缩略图导致的 UI 卡顿，和转向灯无关。  
本次干净场景没有 UI 卡顿，只有帧源空窗。

## 4. 建议修复（按优先级）

1. **hook 侧缓存最后一帧横幅，assign 停止后继续按 10fps 重发 3–5 秒**  
   这样 `source=hook` 不会立刻 stale，preview 不黑、录制不断；daemon 接管后自然切回。  
   代价：这 3–5 秒是重复的最后一帧，画面静止但不会卡死。
2. **App 侧在空窗期保留最后一帧**（如果现在会清空），并避免显示任何“EVS 连接/恢复”提示。  
   这只能改善观感，不能消除静止。
3. **缩短转向灯场景的 SETTLING/启动延迟**  
   需要区分“转向灯盲区”和“倒挡 360”：转向灯可以更早启动 daemon；倒挡保持 4 秒保护。
   风险：daemon 过早 openCamera 可能和原厂引擎抢相机，需要失败重试。
4. **视频回看页缩略图单独优化**（12:40 那次）：mp4 不要走图片解码，缩略图后台/缓存，RecyclerView 分批绑定。

## 5. 当前判定

- 转向灯关闭卡顿：**帧源空窗 2.7s**，不是 UI 主线程 jank；
- EVS 录制：未停录/未封段，但空窗期间无新帧；
- 原厂 360 黑屏：本次无黑屏，原厂画面正常。

## 6. 最后一帧重发验证（2026-12-12 12:49）

新 hook（`libevs_hook.so` 71320B / SHA-256 df8f…0316）上车后：

```text
12:49:53.761  EvsHook: assign stopped 165ms ago, resend last banner (slot=2, grace=4000ms)
12:49:55.436  AVM SETTLING -> IDLE，hook 仍 fresh，stay on hook
12:49:59.321  source hook -> none（重发 4s + 1.5s 新鲜度到期）
12:50:00.344  daemon restore after AVM
12:50:00.822  source none -> daemon（daemon 首帧 00.52）
```

- 重发生效：assign 停止后 hook 不再立即 stale，预览不会立刻黑；
- 重发期间画面是最后一帧（静止），不是新画面；
- 剩余空窗主要是 daemon 启动：从重发结束到 daemon 首帧约 1.5–2.7s；
- 若要进一步压缩，需要在 AVM idle 时预热 daemon 并让帧源优先 daemon，
  但这会让 daemon 和 hook 引擎短暂同时持有相机，需要实车验证是否影响下一次 360。
