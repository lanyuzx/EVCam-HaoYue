# U 盘识别与四路视频体积排查

> 范围：26 款 VX11-A5 / IHU631G，Android 9，standard APK `1.7.3-test-12042347`。
> 目的：分析“车机正常读取 U 盘，但四眼卫士提示 U 盘检测不到”和“四路视频超过 500 MB”。
> 本文记录代码排查和改动；本轮没有连接车机实测当前 U 盘。

## 结论摘要

| 问题 | 当前判断 | 证据强度 |
|---|---|---|
| 车机文件管理器可读，App 却提示 U 盘不可用 | App 的自动探测规则过窄，且把“公共 DCIM 可写”当作 U 盘可用条件。Android 9 厂商挂载路径/权限与规则不匹配时会误报，之后可能回退到内置存储 | 源码确认；实际挂载点未采集，根因仍需现场确认 |
| 四路视频总量超过 500 MB | 26 款当前配置清晰档是 **3 Mbps/路、10fps、3 分钟/段**；理论四路总量约 **270 MB/3 分钟**。超过 500 MB 通常表示统计了超过约 5.6 分钟的四路录像、拼合多个分段，或实际采用 6 Mbps/路证据档 | 源码、车机日志确认当前目标配置；没有用户所指的具体文件及媒体信息 |

## 一、U 盘系统可读但 App 检测不到

### 1. 代码当前如何检测

主要实现：`app/src/main/java/com/kooo/evcam/StorageHelper.java`

检测顺序：

1. 用户自定义路径；
2. SharedPreferences 保存的上次检测路径；
3. API 30 及以上通过 `StorageVolume` 识别已挂载的可移动卷；
4. `/proc/mounts` 与 `Context.getExternalFilesDirs()` 作为兼容回退，识别 `/storage` 下一级非内部卷目录，不再要求固定的 `XXXX-XXXX` 名称。

其后 `hasExternalSdCard()` 检查 U 盘根目录下的 `DCIM`，并实际创建、写入、同步、删除临时探测文件。探测失败会记入日志并判为不可用。设置页重新检测前刷新缓存，介质挂载/卸载广播也清理缓存。

而 `getStorageDir()` 在 U 盘不可用时会回退到：

```text
/storage/emulated/0/DCIM/EVCam_Video
```

若 U 盘检测或目录写入探测失败，仍会回退至内部存储；现在回退日志会输出实际选择目录。

另一个重要实现差异：26 款 EVS 主录制由 `EvsVideoRecorder.openSegment()` 调用 `StorageHelper.getFinalVideoDir()`，直接在最终路径创建 `.mp4.tmp`。设置页的“中转写入”开关经 `getRecordingDir()` 供 Camera2 录制路径使用，**不能为 EVS 主录制提供 U 盘中转或写权限兜底**。

### 2. 可能根因（需用现场数据区分）

- **挂载点命名不匹配**：原实现会漏掉非 `/storage/ABCD-1234` 名称的卷。本次放宽路径过滤并加入较新 Android 的 `StorageVolume`；Android 9 仍需现场确认系统是否向 App 暴露卷路径。
- **公共目录写权限判断不适配**：Android 9 厂商权限策略可能允许系统文件管理器访问，却不允许普通 UID 直接写公共目录。当前增加实际写入探测以区分读得到与写得进；尚未连接当前 U 盘验证权限结果。
- **陈旧路径缓存**：优先使用自定义路径和 SharedPreferences 上次路径。换 U 盘、卷 ID 改变或启动早期卷尚未挂载时可能走旧路径/回退。
- **目录创建失败**：创建 `DCIM` 或目标目录失败会记录错误，仍回退内部路径。
- **设置选择与实际目的地不一致**：配置保留 `external_sd`，目录函数遇到不可用 U 盘时回退内置目录。现在错误日志与目录选择日志会明确显示回退和实际路径。

### 3. 本地证据能确认什么

- 当前配置快照 `captures/26_20261204/logs/app_config.xml` 中有：

  ```xml
  <string name="storage_location">external_sd</string>
  <boolean name="relay_write_enabled" value="..." />
  ```

  快照实际没有记录 `relay_write_enabled`，所以按代码默认值为启用；该配置只用于 Camera2 路径的中转写入，不能据此断定 EVS 录制的实际落盘位置。
- `captures/26_20261204/logs/logcat_evs_filtered.txt` 多次记录 EVS 输出路径为 `/storage/emulated/0/DCIM/EVCam_Video/...`。这能证明**被采集的那几次录像写在内置模拟存储**，不能证明当时 U 盘已插入或已挂载。
- 同期 stock/hook 设备采集只记录了 `/data`、`/storage/emulated` 容量，没有 U 盘挂载点快照。因此不能把“挂载点不匹配”写成已实测结论。

### 4. 现场最小证据采集（插入出问题的 U 盘后）

先在车机系统文件管理器确认能打开 U 盘，再立即采集：

```sh
adb shell 'date; cat /proc/mounts | grep -E " /storage/|media_rw|vold"'
adb shell 'sm list-volumes all'
adb shell 'dumpsys storage'
adb shell 'dumpsys package com.kooo.evcam | grep -E "userId=|granted=true"'
adb shell 'cat /data/user/0/com.kooo.evcam/shared_prefs/app_config.xml'
adb logcat -d -v time -s StorageHelper SettingsFragment EvsRecordingManager EvsVideoRecorder
adb shell 'find /storage -maxdepth 5 -type d 2>/dev/null | grep -E "DCIM|EVCam_Video|Android/data"'
adb shell 'df -h /storage/emulated/0 /storage/*'
```

记录插拔前后输出，并从 App 设置页导出“存储设备调试信息”。重点核对：

1. 系统挂载点的真实格式；
2. `getExternalFilesDirs()` 是否返回 U 盘应用目录；
3. 配置选项是否为 `external_sd`，自定义/缓存路径是否陈旧；
4. `StorageHelper` 的可移动卷发现、实际写入探测失败或内部存储回退日志；
5. 实际录像 `segment open` 日志中的完整路径；
6. App UID 对 U 盘根目录、`DCIM` 的读写测试结果。

### 5. 改动与后续方案

按稳妥顺序：

1. 已加入 Android 可移动卷 API（API 30+）、不限定固定 UUID 格式的 `/storage` 路径探测，以及实际创建/写入/同步/删除测试文件。
2. 设置页重新检测和介质挂载/卸载广播会刷新内存缓存；无效的持久化路径可清除并重新发现。
3. 检测实际写入失败、目录创建失败及回退时会记录路径和错误；存储调试信息列出候选卷并测 DCIM 实际写入能力。
4. 后续可把请求位置与实际落盘路径直接显示在设置 UI，并在 U 盘拔出时停止/提示当前录像目标变化。
6. 如该车机必须通过厂商文件管理器授权，评估 SAF `ACTION_OPEN_DOCUMENT_TREE` 取得持久化 URI 权限的可行性；验证录制器与清理器能否使用该 URI，而非假设普通文件路径权限等价。
5. 26 款 EVS 仍直接写最终目录；设置页“中转写入”只服务 Camera2 路径。若需 EVS 中转，应单独评估 `MediaMuxer` 输出与搬运、重启恢复和拔盘恢复。

## 二、四路视频超过 500 MB

### 1. 当前版本的编码与分段参数

主要实现：

- `app/src/main/java/com/kooo/evcam/EvsVideoRecorder.java`
- `app/src/main/java/com/kooo/evcam/EvsRecordingManager.java`
- `app/src/main/java/com/kooo/evcam/AppConfig.java`

26 款当前设置：

| 项目 | 值 |
|---|---:|
| 容器/编码 | MP4 / H.264 AVC（HEVC 在该车机关闭） |
| 默认清晰档 | 3,000,000 bit/s/路 |
| 标准档 | 2,000,000 bit/s/路 |
| 证据档 | 6,000,000 bit/s/路 |
| 帧率 | 10 fps |
| 默认分段 | 3 分钟 |

源代码默认画质是清晰档；App 配置快照也记录 `evs_quality=1`（清晰）、`segment_duration_minutes=3`。采集日志的 `segment open` 多次实际显示 `codec=AVC bitrate=3000000 fps=10`，与默认吻合。

### 2. 文件体积估算

码率是每路目标值。按十进制 MB（1 MB = 1,000,000 bytes）估算，不含少量容器元数据：

| 画质 | 每路/3 分钟 | 四路/3 分钟 | 四路合计达到 500 MB 所需时长 |
|---|---:|---:|---:|
| 标准 2 Mbps | 约 45 MB | 约 180 MB | 约 8 分 20 秒 |
| 清晰 3 Mbps（默认） | 约 67.5 MB | 约 270 MB | 约 5 分 33 秒 |
| 证据 6 Mbps | 约 135 MB | 约 540 MB | 约 2 分 47 秒 |

计算：`码率(bit/s) × 秒 ÷ 8`。H.264 实际输出会因 CBR 行为、场景和封装开销略有不同；车机日志/原文件才是最终依据。

文档 `captures/26_20261204/04-data-format.md` 记录实测“约 64 MB/路/3 分钟”，四路一组约 256 MB，与 3 Mbps 目标吻合。此数是单路分段的量级，不是“四路合起来 64 MB”。

### 3. “超过 500 MB”常见解释

- **四个并行文件合计**：默认清晰档约 270 MB/3 分钟；连续两个分段（约 6 分钟）合计约 540 MB，超过 500 MB 属预期。
- **单个文件大小**：默认 3 Mbps 下单路 3 分钟约 67.5 MB；若某个单路 3 分钟 MP4 超过 500 MB，与当前目标参数严重不符，应核实是否文件实际时长更长、旧版本/其他进程录制、码率或统计对象错误。
- **证据档**：6 Mbps/路时，四路 3 分钟理论总量约 540 MB；超过 500 MB 很可能是档位导致，并非单个视频超过 500 MB。
- **多个时间段/目录总量**：图库、文件管理器或用户选中的目录可能统计多个分段、照片、`.tmp` 文件；需分清“一个 MP4”“四个同时间戳 MP4”“整个目录”三种口径。
- **分段配置与已运行录制器不同步**：轮转间隔按 `AppConfig.getSegmentDurationMs()` 调度；正在写入的 `.mp4.tmp` 也会继续增长。应用设置显示 3 分钟不能代替核对文件时间戳和媒体实际时长。

### 4. 验证方法

```sh
adb logcat -d -v time -s EvsVideoRecorder EvsRecordingManager StorageHelper
adb shell 'ls -l /storage/emulated/0/DCIM/EVCam_Video'
adb shell 'ls -l /storage/*/DCIM/EVCam_Video'
```

从同一分段时间戳取四个文件，记录各自字节数、扩展名（特别区分 `.mp4` 与 `.mp4.tmp`）和播放时长。电脑有 FFmpeg 时：

```sh
ffprobe -v error -show_entries format=duration,size,bit_rate -of default=noprint_wrappers=1 file.mp4
```

将四个同时间戳文件大小相加，再与日志 `bitrate=...` 比较。确认设置值与当前实例一致；不要用目录累计值推断单段大小。

### 5. 解决方向（本轮不实施）

1. 如果 500 MB 指四路数分钟累计，先确认用户期望的是**单路单段上限**还是**四路合计上限**；这是不同需求。
2. 若希望四路每 3 分钟低于 500 MB，默认清晰档本来就在约 270 MB；如实测仍超，应先查实际码率/时长/统计口径，不先降画质。
3. 若需要更小文件，可按画质接受度选择标准档 2 Mbps，或缩短单段时长；两者主要改善单文件大小，缩短分段不会明显降低同一时长录像的总数据量。
4. 只有确认文件确实由 6 Mbps 证据档造成且画质优先级允许时，再考虑切回清晰档/标准档。
5. 若需求是限制 U 盘总占用，当前视频清理上限配置为 5/10/15 GB，默认 10 GB；它是循环清理阈值，不是单段大小上限，也不能保证被统计的瞬时目录总量不超过该值。

## 后续确认所需材料

要把本次高概率判断变成确定结论，需要用户提供：

1. 出问题时 U 盘插入状态下的上述 storage/mount 采集输出；
2. App 存储设置截图及“存储设备调试信息”；
3. App 提示文字、弹出时机、录像保存路径；
4. “超过 500 MB”对应的文件列表（四个文件还是单文件）、各文件大小和 `ffprobe` 时长/码率；
5. 同一时段 `EvsVideoRecorder` 的 `segment open` 日志。

有这些证据后，才能区分挂载命名、Android 权限、缓存、配置档位或统计口径。本次修改通过 standard Debug Java 编译；车机 ADB 不在线，尚未验证插入中的 U 盘和用户所指的大文件。
