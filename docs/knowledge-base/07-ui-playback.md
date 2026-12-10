# 07 · 界面、回放与播放器

> 快照：2026-12-09｜主实现：`MainActivity`（6390 行）、`SettingsFragment`、`PlaybackFragmentNew`、`PhotoPlaybackFragmentNew`、`VideoPlayerActivity`、`MultiVideoPlayerManager`

## 1. 主界面结构

`MainActivity` 用 `DrawerLayout + NavigationView`，内容区在“录制布局”和“Fragment 容器”之间切换。

侧栏菜单（`res/menu/navigation_menu.xml`）：

| 菜单 | id | 行为 |
|---|---|---|
| 录制界面 | `nav_recording` | 回到四路预览 |
| 视频回看 | `nav_playback` | `PlaybackFragmentNew` |
| 图片回看 | `nav_photo_playback` | `PhotoPlaybackFragmentNew` |
| 补盲选项 | `nav_secondary_display` | `BlindSpotSettingsFragment`（v163 起 `visible=false`） |
| 超视模式 | `nav_supervision_mode` | 切换左右双补盲窗（v163 起 `visible=false`） |
| 软件设置 | `nav_settings` | `SettingsFragment` |
| 授权激活 | `nav_license` | `LicenseActivity`（管理态） |
| 摄像头诊断 | `nav_camera_diagnostics` | `CameraDiagnosticsActivity` |
| 原始四路测试 | `nav_evs_raw_test` | `VendorVisionTestActivity` |

### 1.1 四路预览布局

按车型/摄像头数选布局：`activity_main_4cam.xml`、`_4cam_portrait`、`_2cam`、`_1cam`、`_phone`、`_custom`、`_e5_multi`、`_l7`、`_l7_multi`、`_multiview`。

- 每路一个 `TextureView` + 右上角 macOS 风格开关（显隐 + 录制）。
- **开关语义 = 预览机位 = 录像机位**（v163）：关掉就灰色占位，不建编码器。
- 双击画面全屏；录制计时显示 `MM:SS / 分段数`。
- 时间/机位角标由录制管线烧录，不在 UI 叠加。

### 1.2 前台/后台

- 退后台不停录：录制归 `EvsRecordingService`。
- 主界面预览在后台会释放订阅，回来重新订阅。
- 打开设置/回放时录制布局 `GONE`，立即隐藏 EVS 浮层。

## 2. 回放

### 2.1 视频回看（`PlaybackFragmentNew`）

- 按 **日期分组**（`DateSection<VideoGroup>`）+ 可展开分组（`ExpandableVideoGroupAdapter`）。
- `VideoGroup` 聚合同一时间戳的前/后/左/右四个文件。
- 选中分组四宫格预览；双击某路切单画面；支持分享（`dialog_share_options`）、删除。
- 竖屏 2 列、横屏 1 列，日期头跨列。

### 2.2 图片回看（`PhotoPlaybackFragmentNew`）

- 同样按日期/时间戳分组（`PhotoGroup`、`ExpandablePhotoGroupAdapter`）。

### 2.3 播放器

| 组件 | 作用 |
|---|---|
| `VideoPlayerActivity` | 单文件播放；`activity_video_player.xml` |
| `MultiVideoPlayerManager` | 四路同步播放（同一时间轴对齐） |
| `PhotoViewerActivity` | 看图/缩放 |

- 播放四路时以同一时间戳为一组，允许各路起点略有差异（分段边界）。
- 历史 HEVC 发紫视频无法通过播放器修复，属编码器问题。

## 3. 设置页（`SettingsFragment`）

关键分组（控件 id 即配置入口）：

| 分组 | 控件 |
|---|---|
| 录制机位 | `cb_record_camera_front/back/left/right`、`cb_preview_*` |
| 画质 | `spinner_evs_quality`、`spinner_segment_duration`、`switch_evs_gpu`、`switch_force_h264` |
| 存储 | `spinner_video_storage_limit`、`spinner_storage_location`、`switch_relay_write`、`et_photo_storage_limit`、`tv_video_used_size`、`btn_storage_debug` |
| 水印 | `switch_timestamp_watermark`、`switch_gps_watermark` |
| 启动/保活 | `switch_auto_start`、`switch_auto_start_recording`、`switch_keep_alive`、`switch_prevent_sleep`、`switch_screen_off_recording` |
| 悬浮窗 | `switch_recording_floating`、`recording_floating_size_settings`、`seekbar_button_size`、`seekbar_text_size` |
| 画面矫正 | `switch_fisheye_correction`、`switch_preview_correction`、`btn_open_*_correction_floating`、`btn_reset_*` |
| 高级/实验 | `switch_hook_share`、`layout_hook_preview_lanes`、`switch_recording_stats`、`switch_debug_to_info` |
| 日志/维护 | `btn_save_logs`、`btn_upload_logs`、`btn_qr_logs`、`btn_check_update`、`btn_permission_settings`、`btn_camera_diagnostics`、`btn_usage_guide` |
| 自定义按键唤醒 | `switch_custom_key_wakeup`、`et_custom_key_*` |

对应 Fragment：`ResolutionSettingsFragment`（画质/分辨率）、`PermissionSettingsFragment`（权限）、`BlindSpotSettingsFragment`（补盲）、`fragment_telegram/feishu/heartbeat`（远程）、`fragment_mjpeg_stream_adjust`（推流调参）。

## 4. 资源与主题约束

- 应用名：`四眼卫士`（`strings.xml`）。
- 横屏为主，`activity_main_4cam_portrait` 支持竖屏。
- 图标/开关为代码绘制或自定义 View（`MacOSToggleButton`），`res/drawable*` 目录基本为空，改 UI 优先查自定义 View 与 `MainActivity` 动态设置。
- 大量控件在 Java 里动态创建/隐藏（按摄像头数、屏幕方向、flavor），**只改 XML 往往不生效**。

## 5. 已知 UI 技术债

1. `MainActivity` 6390 行，导航/预览/远程 Intent/生命周期混在一起。
2. `SettingsFragment` 2374 行，配置项与 UI 强耦合。
3. 两套悬浮/补盲体系（`BlindSpotService` 与 `service/*`）并存。
4. 部分菜单项按条件隐藏（补盲、副屏），排查“菜单不见了”先看 `DisplayManager`/flavor。
5. 多套 `activity_main_*.xml` 仅按车型差异，改布局要同步所有变体。

## 6. 故障模式

| 现象 | 检查 |
|---|---|
| 某路预览黑屏 | 该路是否被开关关闭；daemon 是否出帧；`EvsRawClient` 是否只有 1 个读线程 |
| 回放列表为空 | 文件是否为 `.mp4.tmp`；时间戳命名是否匹配；存储路径是否切换 |
| 四路不同步 | 分段边界差异；`MultiVideoPlayerManager` 对齐逻辑；编码器自愈重开段 |
| 设置改了不生效 | 是否需新分段生效（画质/水印）；是否被迁移逻辑覆盖（v118/v163 迁移） |
| 菜单项缺失 | 条件隐藏（补盲/副屏/诊断）；flavor 差异 |