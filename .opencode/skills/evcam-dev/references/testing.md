# 测试策略

> 事实更新（2026-12-06，v161）：`app/src/androidTest` 已有 **5 个测试类、13 个用例**；
> `app/src/test` 仍仅一个占位 `ExampleUnitTest`，无实质 JVM 单测。
> 已有依赖：JUnit 4.13.2、androidx.test.ext:junit 1.3.0、espresso 3.7.0（`build.gradle.kts`）。

## 1. 现有测试清单

| 文件 | 用例数 | 代表方法/覆盖点 |
|---|---|---|
| `EvsFramePoolTest` | 2 | `refCountAndReuse`（引用计数复用）、`poolLimit`（池上限） |
| `EvsRawClientPreviewTest` | 1 | `previewFrameFromFakeDaemon`（假 daemon 帧 → 预览管线） |
| `EvsYuvNativeTest` | 3 | `yuyvGrayToArgbHalfSize`、`yuyvGrayToRgb565HalfSize`、`yuyvGrayToArgbStep3` |
| `TrialAndLicenseTest` | 6 | `trialStartsAndExpires`、`trialSurvivesPrefsClear`、`trialHighWaterPreventsClockRollback`、`legacyMasterCodesOnlyWorkWhenAlreadyActivated` 等 |
| `ExampleInstrumentedTest` | 1 | `useAppContext` |

## 2. 可测点与抽取原则

仍按性价比排序可继续抽取（示例）：分段键解析 `StorageCleanupManager.segmentKey()`、版本比较 `VersionUpdateManager`、
YUYV→NV12（`EvsVideoRecorder.convertToYuv()`，YUYV→NV12 优先、I420 兜底，UV 取偶数行 4:2:0 下采样）、
远程时长解析、文件前缀匹配 `MediaFileFinder`、心跳签名与 vehicleId 生成。
抽取原则：纯静态、只依赖 `String/byte[]`；行为不变（先加测试再挪代码）；每抽一个加对应用例。

## 3. 最小骨架（沿用）

```java
public class VersionComparatorTest {
    @Test public void testBuildBeatsReleaseOnSameBase() {
        assertTrue(VersionComparator.compare("1.7.3-test-11251430", "1.7.3") > 0);
    }
    @Test public void newerTimestampWins() {
        assertTrue(VersionComparator.compare("1.7.3-test-11260000", "1.7.3-test-11251430") > 0);
    }
}
```

执行：

```bash
# macOS（主力机）
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew testDebugUnitTest
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew connectedAndroidTest
# Windows
gradlew.bat testDebugUnitTest
gradlew.bat connectedAndroidTest
```

报告：`app/build/reports/tests/testDebugUnitTest/index.html`。

## 4. 真机验证矩阵（不可自动化）

每次改 EVS 链路至少跑一遍；EVS 部分见 `references/architecture.md` §2、§12：EVS 侧 gate = 激活或试用有效（activation OR trial）；服务内每 60 s 复查试用、未激活且逾期即 `stopSelf()`。

| # | 场景 | 判定 |
|---|---|---|
| 1 | 冷启动 → 自动出流 | 状态条 `帧=` 递增 |
| 2 | 录制 5 分钟 | 4 个文件同时增长，换段后 `.mp4` 可播（HEVC ×0.62 码率预期见 `EvsVideoRecorder`） |
| 3 | 录制中进 360 | 通知变「已暂停」，退出 7 s 静默期后恢复 |
| 4 | 录制中倒车 | 同上，且原生倒车影像不卡 |
| 5 | 直接熄火/重启 | 开机自动录制 |
| 6 | U 盘拔插 | 切换目录，不丢当前段 |
| 7 | 存储写满 | 按段清理，最新段保留 |
| 8 | 画质切换 | 下个分段生效：标准 2 Mbps/GOV 2s，清晰 4 Mbps/GOP 2s，证据 6 Mbps/GOP 1s |
| 9 | 授权码激活 | keygen 按安装码生成的 9 位注册码应通过激活；任何固定万能码、旧 6 位码或长授权码输入后**必须被拒绝**，App 已无长码输入入口 |
| 10 | 试用时钟回拨 | 调系统时间不延长试用（last_seen 高水位） |
| 11 | 试用内卸载重装 | 任一外部/临时文件保留即不计为全新试用 |

## 5. 覆盖率现实目标

- instrumented 13 用例跑绿为底线；
- 抽取出的纯 Util 用 JUnit 补 JVM 单测；
- 仍不引入 jacoco 等新插件（AGP 9 兼容性未验证）。
