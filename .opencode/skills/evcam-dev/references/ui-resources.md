# UI 与资源规范

> 车机端 UI：横屏、远距离触控、深色主题。没有设计系统，靠布局 XML + 代码拼装。

## 1. 布局清单（`res/layout` 共 64 个；代码 `R.layout` 引用 51 个，其余 13 个含 XML 引用（`nav_header`）与历史残留）

### 1.1 活跃布局

| 类别 | 文件 |
|---|---|
| 主界面 | `activity_main.xml`（DrawerLayout + 2×2 摄像机格：前/右/左/后） |
| 页面 | `fragment_settings`、`fragment_playback_new`、`fragment_photo_playback_new`、`fragment_remote_view`、`fragment_telegram`、`fragment_feishu`、`fragment_heartbeat`、`fragment_blind_spot_lab`、`fragment_blind_spot_correction`、`fragment_resolution_settings`、`fragment_permission_settings`、`fragment_custom_camera_config`、`fragment_mjpeg_stream_adjust`、`fragment_secondary_display_settings`、`fragment_secondary_blind_spot_adjust` |
| 弹窗 | `dialog_risk_disclaimer`、`dialog_blind_spot_disclaimer`、`dialog_fullscreen_preview`、`dialog_qr_transfer_v2`、`dialog_share_options`、`dialog_wheel_settings` |
| 列表项 | `item_video`、`item_video_group`、`item_photo`、`item_date_header`、`item_transfer_file` |
| 浮层 | `view_blind_spot_floating`、`view_blind_spot_floating_multiview`、`view_preview_correction_floating`、`view_fisheye_correction_floating`、`view_mock_turn_signal_floating` |
| 副屏 | `presentation_secondary_display`、`presentation_secondary_display_multiview` |
| 独立页 | `activity_video_player`、`activity_photo_viewer`、`activity_logcat_viewer`、`activity_camera_diagnostics`、`activity_avm_stream_test`、`activity_vendor_vision_test` |
| 导航 | `nav_header`（被 `activity_main` 以 `app:headerLayout` 引用）、`menu/navigation_menu.xml` |
| 自定义按钮 | `layout_custom_buttons_standard(.xml/_vertical)`、`layout_custom_buttons_multi(.xml/_vertical)` |

### 1.2 疑似废弃资源（不要参考、不要改）

- `activity_main_1cam / 2cam / 4cam / 4cam_portrait / custom / e5_multi / l7 / l7_multi / multiview / phone`
  —— `MainActivity.setupLayoutByCarModel()` 现在只 `setContentView(R.layout.activity_main)`，
  这些是历史车型分支的残留。
- `dialog_settings`、`dialog_qr_transfer`（v2 才是现役）。

### 1.3 屏幕变体

只有回放页做了适配：

```
layout-port/fragment_playback_new.xml
layout-port/fragment_photo_playback_new.xml
layout-sw600dp/fragment_playback_new.xml
layout-sw600dp/fragment_photo_playback_new.xml
layout-sw600dp/item_video_group.xml
layout-sw600dp-port/...
```

新增页面若要支持竖屏/大屏，照此加同名变体；否则默认横屏。

## 2. 主题与配色

`res/values/themes.xml`：

| 主题 | 用途 |
|---|---|
| `Theme.Cam`（父 `Theme.Material3.DayNight.NoActionBar`） | 默认 |
| `Theme.Cam.Fullscreen` | 播放器/图片查看 |
| `Theme.Cam.Transparent` | `TransparentBootActivity` 开机自启 |

配色（`colors.xml` + theme）：

```text
背景 #1A1A1A   表面 #2A2A2A   主色 #424242   次色 #616161   文字 #FFFFFF
状态栏 #2A2A2A   导航栏 #000000
```

深色是唯一设计（虽然父主题是 DayNight）。新增界面直接用 `@color/*` 与 `?attr/colorSurface`，不要引入亮色。

## 3. 尺寸与字体

- **没有 `dimens.xml`**，dp/sp 直接写在布局或代码里。
- 观测到的基准值：
  - 机位角标 `40dp` 方块、文字 `16sp`；
  - 录制悬浮按钮默认 `64dp`、时间文字 `14sp`（`AppConfig` 可调，档位 32–160dp）；
  - 触控目标不小于 48dp。
- 字号支持全局缩放：`MainActivity.adjustFontScale(scale)`。
- 单位一律 dp/sp，禁止 px。

## 4. 文案

现状：`res/values/strings.xml` **只有 2 条**（`app_name`、无障碍服务描述），
其余全部是**硬编码中文**（布局 `android:text="前"`、代码 `Toast.makeText(..., "EVS 录制已启动", ...)`）。

约定：
- 跟随现状，新增文案直接写中文，不要为单条文案新增 `<string>`（会造成两套风格）。
- 只有需要系统展示的（`app_name`、无障碍描述）留在 `strings.xml`。
- 文案用词与 README 保持一致：`EVS 出流中`、`360 占用摄像头`、`补盲`、`超视模式`。

## 5. 自定义控件

| 控件 | 作用 |
|---|---|
| `AutoFitTextureView` | 按比例自适应预览 |
| `AspectRatioFrameLayout` / `AspectRatioImageView` / `AspectRatio16x9Container` | 固定宽高比容器 |
| `MacOSToggleButton` | 仿 macOS 开关（设置页） |
| `ColorPickerView` | 取色（补盲颜色） |
| `TurnSignalArrowView` | 转向灯箭头动效 |
| `BlindSpotStatusBarView` | 补盲状态条 |
| `CustomLayoutManager` | 自定义按钮/布局编排（95KB，按钮样式与位置） |
| `SystemMonitorOverlay` | 性能浮层（CPU 温度 / RAM） |

## 6. 导航与页面切换

```text
DrawerLayout
├── NavigationView（menu/navigation_menu.xml）
│    录制 / 视频回看 / 图片回看 / 钉钉远程 / Telegram / 飞书 /
│    心跳推图 / 补盲选项 / 超视模式 / 软件设置 / 摄像头诊断 / 原始四路测试
└── 内容区
     ├── recordingLayout（录制界面，默认显示）
     └── fragment_container（其他页面 replace 进去）
```

页面切换统一：

```java
getSupportFragmentManager().beginTransaction()
        .replace(R.id.fragment_container, new SettingsFragment())
        .commit();
```

- 不保留 Fragment 栈（业务上按"功能页"切换）。
- 录制界面不销毁，隐藏在 `fragment_container` 之下。

## 7. 浮层（悬浮窗）

- 类型：`WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY`，需要悬浮窗权限。
- 拖动、边缘缩放、长按调整、尺寸与位置持久化到 `AppConfig` / `BlindSpotConfig`。
- 超视模式：左右两个浮层成对显示，尺寸/位置同步。
- 所有 WindowManager 操作必须 `catch (Throwable)`（权限被回收会抛 `BadTokenException`）。
- 主屏浮层与副屏 Presentation 可同时显示（`BlindSpotService` 分别管理）。

## 8. 副屏

- `Presentation` + `DisplayManager`；布局 `presentation_secondary_display(_multiview)`。
- 副屏 ID 支持占位 `-100`，由 `EvccDashcastDisplayResolver` 通过
  `content://com.kooo.evcc.displays` 解析成 EVCC 仪表投屏的真实 Display。
- EVCC 未运行时返回 `-1`，此时不要强开副屏。

## 9. EVS 预览的 UI 实现

不是替换 `TextureView`，而是在其父容器上**叠加 `ImageView`**：

```java
ImageView overlay = new ImageView(this);
overlay.setScaleType(ImageView.ScaleType.FIT_CENTER);
overlay.setVisibility(View.GONE);          // 有帧才显示
group.addView(overlay);
```

好处：Camera2 兜底链路不受影响，无 daemon 时保持透明。
代价：两层 View 叠加，注意 `GONE` 时不要继续 `setImageBitmap`（会浪费）。

## 10. 新增 UI 检查表

- [ ] 布局文件按 `<类型>_<功能>` 命名（`fragment_` / `dialog_` / `view_` / `item_` / `activity_`）
- [ ] 复用 `@color/*`、`@drawable/camera_label_background` 等现有资源，不新造配色
- [ ] 深色背景 + 白字，字号 ≥14sp，触控 ≥48dp
- [ ] 文案与 README/现有页面用词一致
- [ ] 需要横竖屏适配时补 `layout-port` / `layout-sw600dp` 变体
- [ ] 浮层相关操作有权限判断与异常兜底
- [ ] 新页面在 `navigation_menu.xml` 与 `MainActivity.showXxxInterface()` 成对添加
