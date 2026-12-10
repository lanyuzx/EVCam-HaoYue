# 11 · 排障手册

> 快照：2026-12-09｜强制流程来源：`.opencode/skills/evcam-dev/references/debug-workflow.md`
> 原则：**先给方案与判断，再动代码；先取证，再下结论；无 ADB 时明确说“未验证”。**

## 1. 强制排障流程

```text
1. 复述现象 + 影响范围（哪一路/哪个版本/哪台车）
2. 给出 2–3 个假设，按概率排序
3. 给出取证方案（命令/日志/文件），等用户执行或自己执行
4. 用证据收敛到唯一根因；证据不足就继续取证，不猜
5. 给出修复方案（最小改动），说明风险与回退
6. 改完给验证步骤与回归清单
7. 落文档：docs/排障记录_YYYYMMDD_<topic>.md
```

禁止：

- 没证据就说“已修复/已通过”；
- 把“经验判定”写成“实车验证”；
- 同时改多个不相关模块；
- 在 360 激活时强启 daemon。

## 2. 基础取证命令

```powershell
adb devices
adb shell getprop ro.product.model
adb shell getprop init.svc.evsrenderengine
adb shell getprop init.svc.evsapp
adb shell ps -A | findstr evs
adb shell ps -T | findstr EvsRawClient
adb shell cat /data/local/tmp/evs_camera_daemon.log
adb shell cat /data/system/evcam/evs_camera_daemon.log   # system 版
adb shell cat /proc/net/unix | findstr evcam_evs
adb logcat -d -s EvsRecordingService EvsRawClient EvsCaptureStarter AvmForegroundMonitor EvsHookShare EvsCameraDaemon
adb shell dumpsys media.camera | findstr -i camera
adb shell dumpsys package com.kooo.evcam | findstr userId
adb shell ls -l /storage/emulated/0/DCIM/EVCam_Video | findstr tmp
adb shell df -h /data /storage/emulated/0
```

日志落盘：`docs/evidence/YYYYMMDD_<topic>/`（不进 Git 大文件，只留关键片段）。

## 3. 症状 → 根因速查

| 症状 | 首选检查 | 常见根因 | 处理 |
|---|---|---|---|
| 首启无画面，开一次 360 后正常 | hook marker、`stale hook takeover` | v163 `restoreIfHooked()` 误启 stock 抢占 `avm` | 升级 v164 测试包，验证 5 次冷启动 |
| 四路全黑，daemon 不在 | `ps`、`init.svc.*` | 无 root/ADB 未授权/脚本失败 | 换 platform/system 版；跑权限助手 |
| daemon 在但 socket 连不上 | `/proc/net/unix`、daemon 日志 | SELinux 域、二进制不可执行 | 看日志；`chmod 755`；换运行时目录 |
| 单路黑屏 | 该路开关、帧回调 | 该路未勾选、编码器失败 | 查 mask；查 `EvsVideoRecorder` 日志 |
| 倒挡 360 卡死/黑屏 | AVM 命中原因、hook 状态 | daemon 未让出 `avm`；hook 未退出 | 关 hook；确认暂停顺序 stopDaemon→manager.stop |
| 停录后预览断 | 调用的是 `stop()` 还是 `stopRecording()` | 用了全停 | 改 `stopRecording()`，日志应有 `preview kept` |
| 录像 0 字节/不可播 | `segment close size=` | muxer/关键帧失败 | 重启编码器；查自愈日志 |
| 频繁换段（44s/75s） | `STALL`、`segment rotate` | 编码器卡死、360 反复触发 | 查 50 帧卡死阈值；查 AVM |
| 视频发紫 | 编码 profile | 历史 HEVC P/B 帧 UV 饱和 | 确认 `HEVC_ENABLED=false`；旧文件无法修 |
| 水印倒置/不见 | 路径 CPU/GPU、设置 | v163 前 GPU 路径翻转；设置关闭 | 升级 v163+；查 `isTimestampWatermarkEnabled()` |
| 内存持续涨 | `ps -T \| grep EvsRawClient` | 读线程泄漏/重复订阅 | 应只有 1 个；检查 `stop()` join |
| 偶发断流 | 看门狗日志 | daemon 无帧自愈缺失 | 8s 断流/5s 无首帧自动重启；查冷却 15s |
| 回放列表空 | 文件后缀 | 只有 `.mp4.tmp`；路径切换 | 等封片；查 `Recovered/`；查存储位置 |
| U 盘不识别 | 分区/文件系统 | 0x83 分区、NTFS | 改 FAT32 MBR 0x0c 或 exFAT |
| 扫码打不开 | 网络/端口 | 不同网段；服务已停 | 同一 WiFi；看二维码端口；查防火墙 |
| 远程录制/拍照失败 | 是否 EVS 模式 | `cameraManager == null` | 已知限制，需加 EVS 分支 |
| 授权无效 | 安装码/密钥 | 安装码变化、secret 不一致 | 重新生成；核对 keygen |
| 试用到期不能录 | 正常 | 24h 试用结束 | 激活 |
| 开机不启动 | 电池优化/自启 | 白名单未开 | 设置页引导 |
| 构建失败 | keystore/NDK | 私有配置缺失 | 配 `EVCAM_PRIVATE_DIR`；装 NDK |

## 4. 360/倒车专项

```text
现象：挂 R 挡 360 卡住 / 黑屏 / 倒车影像不出
检查：
1. 是否开启了 hook（v163 应默认关）
2. cacheDir/evs_hook_takeover.marker 是否存在
3. daemon 是否在 360 出现时被杀（ps 应无 evs_camera_daemon）
4. evsrenderengine / evsapp 是否 init.svc=running
5. AvmForegroundMonitor 命中的是哪一路（属性/无障碍/任务/UsageStats）
处理：
- 关 hook，重启车机恢复原厂
- 确认暂停顺序：stopDaemon() → manager.stop()
- 确认恢复：静默 4s → 复查 AVM → restartDaemon() → manager.start()
```

## 5. 首启无 360 专项（v164）

```text
A 路（无 marker）：完全不碰 ADB/stock，日志应见
  "no hook takeover marker, skip stock restore"
B 路（有 marker）：恢复 stock → 等 3s → 起 daemon；AVM 活跃则继续暂停
兜底：ensureOrUpgrade 失败且无 AVM → ensure() 强制停 stock 让出 avm
验证：连续 5 次冷启动（熄火/断电），每次都能直接出四路
```

## 6. 回归清单（每次改动后）

- [ ] 冷启动 5 次直接出画面（无需先开 360）
- [ ] 挂 R 挡 360 正常，退出 4s 后恢复录制
- [ ] 开始/停止录像 10 次，无孤儿 `.tmp`，预览不断
- [ ] 四路勾选/取消，编码器按需创建
- [ ] 360 期间与退出后内存无持续上涨
- [ ] 回放能播、能分享、能删除
- [ ] 授权/试用路径正常
- [ ] 扫码互传可打开视频/日志

## 7. 文档产出模板

```markdown
# <问题标题>

> 日期：YYYY-MM-DD｜版本：vXXX｜车型/系统：
> 现象：
> 影响：

## 证据
（命令 + 关键日志片段）

## 根因
（唯一结论 + 置信度）

## 修复
（提交号 + 改动点 + 风险）

## 验证
（步骤 + 结果 + 是否实车）

## 后续
（待办/回归项）
```