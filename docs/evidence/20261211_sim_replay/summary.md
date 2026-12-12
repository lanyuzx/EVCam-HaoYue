# 电脑仿真器首次打通记录（2026-12-11）

> 环境：macOS + AVD `EVCam_Bench_API34`（arm64，google_apis，userdebug，`adb root` / `setenforce 0`）
> App：`app-standard-debug.apk`（v165 工作区）
> 帧源：车机采集的 8 张真实 EVS 横幅（5120×800 YUYV）
> 结论：**真实帧回放 + 四路预览/录制 + AVM 暂停/恢复已在电脑上跑通**

---

## 1. 已完成

| 项 | 结果 |
|---|---|
| 车机真实帧采集 | 8 张 `frame_000.raw` ~ `frame_007.raw` |
| `mock_evsource --replay` | 已实现并编译 arm64/x86_64 |
| 模拟器回放 | `replay loaded dir=/data/local/tmp/capture frames=8/10` |
| App 连接 | `connected to @evcam_evs`；`frames cam0/1/2/3=282/282/282/282` |
| 四路预览 | 真实车库画面，四路同时显示 |
| 四路录制 | 4 个 `.mp4.tmp` 持续增长；停止后封片为 `.mp4` |
| AVM 进入 | `AvmGate IDLE -> PENDING -> ACTIVE`；录音暂停 |
| AVM 退出 | `ACTIVE -> SETTLING -> IDLE`；4s 后恢复 |
| 恢复录制 | `AVM resume daemon attempt=1 ok=true`；新段 `20261211_214750` |
| 帧源重启 | mock 被 stop 后由 App 的 restart 脚本重新拉起，继续回放 |

## 2. 关键日志

```text
MockEvSource: replay loaded dir=/data/local/tmp/capture frames=8
MockEvSource: mock source listening @evcam_evs fps=10
EvsRawClient: connected to @evcam_evs
EvsFrameSource: source none -> daemon (daemon-fresh)
EvsRecordingManager: EVS recorders started, segment=20261211_214727
AvmGate: gate IDLE -> PENDING
EvsRecordingService: AVM foreground, pause EVS recording
AvmGate: gate PENDING -> ACTIVE
AvmGate: gate ACTIVE -> SETTLING
AvmGate: gate SETTLING -> IDLE
EvsRecordingService: AVM left, wait stable then resume EVS
EvsCaptureStarter: restarting daemon via local adb
MockEvSource: replay loaded dir=/data/local/tmp/capture frames=8
EvsRecordingManager: EVS recoders started, segment=20261211_214750 reason=avm-resume
```

## 3. 台架手法

1. 从车机拉取 8 张真实 EVS 横幅到 `captures/evs_20261211/`；
2. 给 `mock_evsource` 增加 `--replay`；
3. 把 `mock_evsource.arm64` 临时替换 APK 资产 `assets/evs_hook/evs_camera_daemon`（bench-only）；
4. 编译 standard debug，安装到 userdebug AVD；
5. 将真实帧推到 `/data/local/tmp/capture`；
6. 启动 App：`ensure/restart` 自动拉起 mock，mock 自动回放真实帧；
7. 用 `setprop VIDEO_REQUEST_AVM 0/1` 模拟 360 进出。

> `app/src/main/assets/evs_hook/evs_camera_daemon` 已恢复为原文件，避免 bench 资产误提交。

## 4. 2026-12-11 22:03 追加：连续 21 帧回放

- 从车机 `@evcam_evs_hook` 采集 21 帧连续画面：
  ```text
  /data/local/tmp/evs_capture_motion/frame_000.raw ... frame_020.raw
  ```
- 已拉回：`captures/evs_20261211_motion/evs_capture_motion/`
- 已替换模拟器 `/data/local/tmp/capture`，mock 自动加载 21 帧；
- 预览/录像正常，AVM 一次进出后 mock 由 restart 脚本重新拉起并继续回放。
- 采集方式：临时 `su 0 setprop VIDEO_REQUEST_AVM 1` 让 hook 出帧，采集完成后已恢复 `0`。

证据：

```text
docs/evidence/20261211_sim_replay/preview_motion.png
docs/evidence/20261211_sim_replay/logcat_motion.txt
docs/evidence/20261211_sim_replay/files_motion.txt
```

> 21 帧约 2 秒，已经能看运动；比 8 张单帧更接近真实。若要 50 帧，需要让 360 保持更久，或从 daemon 侧采集。

## 5. 局限

- 8 帧是多次采集的单帧，循环播放会跳；不代表真实连续 10fps 运动；
- 没有真实 EVS HAL/原厂 360 视觉，AVM 只是属性模拟；
- hook 共存模式（`@evcam_evs_hook`）尚未在台架验证；
- mock stock 服务/PID 断言尚未接入；
- 模拟器 CPU/温度不能当实车结论。

## 6. 证据文件

```text
docs/evidence/20261211_sim_replay/
  preview.png
  logcat.txt
  state.txt
  mock_daemon.log
captures/evs_20261211/
  frame_000.raw ... frame_007.raw
  README.md
```
