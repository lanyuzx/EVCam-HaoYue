# 26 款豪越 L：CarProfile 改造方案

> 状态：**未实施（方案存档）**。截至 2026-12-09，源码中仍无 `com.kooo.evcam.car` 包，
> 车型差异仍散落在原位置硬编码。本文只作设计记录，不要当成现有实现。

> 分支：`feature/haoyue-l-2026`（基点 `af5de72`）
> 目标：把"24/25 款"从散落的硬编码收敛成一个可替换的车型档案，让 26 款只加一个 Profile，
> 而不是在每个类里写 `if (is26)`。

## 1. 现状问题

当前车型信息分散在 8 个位置（详见 `architecture.md` §10）：

| 位置 | 内容 | 26 款风险 |
|---|---|---|
| `AppConfig.CAR_MODEL_HAOYUE_L` | 唯一车型常量 | 无法表达第二车型 |
| `AppConfig.isEvsModeEnabled()` | `Build` 字符串含 `vx11`/`haoyue` | 代号不同会误判为 Camera2 模式 |
| `AppConfig.getCameraCount()` | 固定 4 | 路数变化需改代码 |
| `EvsRecordingManager` | `1280×800` + `{back,right,left,front}` | 横幅切分/顺序可能不同 |
| `EvsCaptureStarter.DAEMON_VERSION` | `v113-10fps` | 不同车型二进制可能不同 |
| `AvmForegroundMonitor` | 3 个包名 + 1 个 Activity + `VIDEO_REQUEST_AVM` | 360 识别失效则卡死 |
| `MainActivity` | `activity_main` + cam 映射 + 360 intent | 布局/机位需重配 |
| `SettingsFragment` | 按"24/25 款"隐藏 Camera2 设置 | 26 款若有 Camera2 无法开启 |

## 2. 设计

新增包 `com.kooo.evcam.car`：

```text
car/
├── CarProfile.java          // 纯数据接口（只读）
├── CarProfiles.java         // 注册表 + 检测 + 持久化覆盖
├── HaoyueL2025Profile.java  // 24/25 款（默认，行为与现在完全一致）
└── HaoyueL2026Profile.java  // 26 款（先留 TODO，实车确认后填）
```

### 2.1 `CarProfile` 字段

```java
public interface CarProfile {
    String id();                    // "haoyue_l_2025"
    String displayName();           // "24/25 款豪越 L"

    // 采集
    boolean evsEnabled();           // true = 走 EVS，不开 Camera2
    int cameraCount();              // 4
    int laneWidth();                // 1280
    int laneHeight();               // 800
    String[] positions();           // {"back","right","left","front"}
    int[] laneToView();             // cam index -> 界面格子 index
    String daemonAsset();           // "evs_hook/evs_camera_daemon"
    String daemonVersion();         // "v113-10fps-haoyue2025"（见风险 3）

    // 原生 360 / 倒车
    String[] avmPackages();
    String defaultAvmActivity();
    String avmProperty();           // "VIDEO_REQUEST_AVM"

    // 能力
    boolean hasCamera2();           // 是否有可用 Camera2
    boolean hideCamera2Settings();  // 设置页是否隐藏
    int layoutRes();                // R.layout.activity_main

    // 默认值（仅首次安装/迁移时使用）
    int defaultQuality();           // AppConfig.EVS_QUALITY_CLEAR
    int defaultSegmentMinutes();    // 5
    int defaultStorageCapGb();      // 10
}
```

### 2.2 注册与检测

```java
public final class CarProfiles {
    private static final CarProfile[] ALL = {
            new HaoyueL2026Profile(),   // 先注册，命中才返回
            new HaoyueL2025Profile(),   // 兜底
    };

    public static CarProfile resolve(Context ctx) {
        String forced = new AppConfig(ctx).getCarProfileId();   // 允许手动覆盖
        if (forced != null) { /* 按 id 查找 */ }
        String fp = (Build.DEVICE + " " + Build.PRODUCT + " " + Build.MODEL).toLowerCase();
        for (CarProfile p : ALL) if (p.matches(fp)) return p;
        return new HaoyueL2025Profile();
    }
}
```

原则：
- **检测失败必须回落到 24/25**，宁可少支持也不能白屏。
- 允许 `AppConfig` 持久化覆盖（调试/多车型共用一台测试机时用）。

### 2.3 迁移步骤（每一步都能独立编译、独立回归）

| 步骤 | 改动 | 验证 |
|---|---|---|
| 1 | 新增 `car/` 四个文件，不接线 | 编译通过，行为不变 |
| 2 | `AppConfig.isEvsModeEnabled()` / `getCameraCount()` 改为查 Profile | 24/25 上行为与改前一致 |
| 3 | `EvsRecordingManager` 用 `laneWidth/laneHeight/positions` | 四路画面方向正确、文件命名不变 |
| 4 | `AvmForegroundMonitor` 用 profile 的包名/Activity/属性名 | 360 进出能暂停/恢复 |
| 5 | `EvsCaptureStarter` 用 `daemonAsset/daemonVersion` | 覆盖安装后 daemon 正常升级 |
| 6 | `MainActivity` 用 `layoutRes/laneToView`，删掉 Build 字符串判断 | 预览四格映射正确 |
| 7 | `SettingsFragment` 用 `hideCamera2Settings` | 设置页显示项符合预期 |
| 8 | 新增 `HaoyueL2026Profile` 并填入实测值 | 26 款实车回归 |

不要一步到位：第 2 步之后就应该跑一次完整回归，确认没改变 24/25 行为。

## 3. 26 款实车采集清单

到车后按顺序执行，把结果填进 `HaoyueL2026Profile`：

```bash
# 1. 身份
adb shell getprop ro.product.device
adb shell getprop ro.product.model
adb shell getprop ro.build.fingerprint
adb shell getprop ro.build.version.release

# 2. EVS 能力
adb shell 'lshal | grep -i evs'
adb shell 'dumpsys media.camera | head -40'      # Camera2 是否仍为 0 路

# 3. 原生 EVS 进程
adb shell 'ps -A | grep -E "evsapp|evsrenderengine|evs_camera_daemon"'
adb shell 'ls -l /vendor/bin | grep -i evs'

# 4. 360 / 倒车
adb shell 'dumpsys activity activities | grep -i -E "parking|avm|surround"'
adb shell 'getprop | grep -i -E "avm|evs|surround"'

# 5. 画面布局（最重要）
# 装上当前 APK → 菜单 → 系统 → 原始四路测试 → 截图
# 确认：横幅分辨率是否仍 5120×800、四路左右顺序、单路是否 1280×800
```

判定 26 款能否复用现有 daemon：

- EVS camera 名仍为 `avm`；
- 横幅仍是 5120×800 YUYV；
- 四路切分仍是等宽 4×1280×800；
- 若任一不满足 → 需要新的 daemon 构建（`../avm_probe/`），并给 Profile 独立 `daemonVersion`。

## 4. 验收清单

### 24/25 款回归（每次改 Profile 层都要跑）

- [ ] 四路预览方向正确（前/后/左/右与标签一致）
- [ ] 录制生成 4 个同时间戳文件，可回放
- [ ] 360 进入暂停、退出 4 s 静默期后恢复
- [ ] 开机自动录制
- [ ] 存储到 10GB 后整段清理
- [ ] 画质切换在下一分段生效

### 26 款验收

- [ ] daemon 能启动且 socket 可连
- [ ] 四路画面方向与标签一致
- [ ] 360 避让生效（包名/Activity 命中）
- [ ] 录制文件命名与回放分组正确
- [ ] 设置页隐藏项正确（有无 Camera2）
- [ ] 远程指令行为与当前版本一致（注意现有 EVS 模式缺陷）

## 5. 风险

1. **持久化脏状态**：`AppConfig.isEvsModeEnabled()` 是持久化布尔，老用户机器上已是 `true`。
   切 Profile 时不要用它反推车型，只作为"曾成功出流"的提示。
2. **布局复用**：26 款若沿用 `activity_main`，只需改 `laneToView`；若布局不同，新增
   `activity_main_2026.xml`，不要改旧布局。
3. **daemon 版本号**：`DAEMON_VERSION` 是全局字符串。若两个车型用不同二进制但同一版本号，
   会陷入"每次都升级/不升级"的错误状态。建议格式 `<daemon版本>-<profile id>`。
4. **asset 冲突**：`app/src/main/assets/evs_hook/` 下按 profile 分目录，避免覆盖。
5. **不要顺手重构**：本分支只做车型抽象，Camera2 清理、远程 EVS 支持等另开分支。
