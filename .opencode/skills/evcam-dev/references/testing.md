# 测试策略

> 事实：`app/src/test` 与 `app/src/androidTest` **都是空目录**，项目当前零测试。
> 已有依赖：JUnit 4.13.2、androidx.test.ext:junit 1.3.0、espresso 3.7.0（`build.gradle.kts`）。

## 1. 为什么现在测不了

- 核心类强依赖 `Context`、`Camera2`、`MediaCodec`、`WindowManager`；
- 大量逻辑写在 `MainActivity` / `SystemService` 里，没有可注入点；
- 真机行为（EVS 出流、360 避让）无法在 JVM 里模拟。

结论：**不要试图给 Service/Activity 补单测**。先做"逻辑抽取 → 纯函数测试"，其余靠真机矩阵。

## 2. 可测点（按性价比排序）

| 优先级 | 目标 | 现状位置 | 抽取方式 | 关键用例 |
|---|---|---|---|---|
| P0 | 分段键解析 | `StorageCleanupManager.segmentKey()`（private static） | 抽成 `SegmentKey.of(fileName)` | `20261125_120000_front.mp4`、`.mp4.tmp`、`xxx_evs.jpg`、无下划线、多下划线 |
| P0 | 版本比较 | `VersionUpdateManager` 私有比较 | 抽成 `VersionComparator.compare(a,b)` | `1.7.3` vs `1.7.3-test-11251430`、两个 test 版比时间戳、主版本优先、非数字后缀 |
| P1 | YUYV→NV12 | `EvsVideoRecorder.convertToYuv()` | 抽成 `YuyvConverter`（纯静态） | size 不足返回 0、Y 平面长度、UV 交错顺序、奇数高度 |
| P1 | 远程时长解析 | 三个 BotManager 各自解析 | 抽成 `RemoteCommandParser.parseDuration()` | `录制 30`、`录制30`、`record 5`、越界 600/700/0、非数字 |
| P2 | 文件前缀匹配 | `MediaFileFinder` | 抽成 `FileNameMatcher` | 时间戳前缀、多时间戳去重、空目录 |
| P2 | 心跳签名 | `HeartbeatApiClient.generateSignature()` | 保持静态可测 | 固定输入 → 固定十六进制；空密钥 |
| P2 | 心跳车辆 ID | `HeartbeatConfig.getVehicleId()` | 注入设备串 | 长度、前缀 `EV-`、稳定性 |

抽取原则：
- 纯静态 + 只依赖 `String/byte[]` 的方法才抽；
- 抽取时**行为不变**（先加测试，再挪代码）；
- 每抽一个就在 `app/src/test/java/com/kooo/evcam/...` 加对应用例。

## 3. 最小骨架

```java
// app/src/test/java/com/kooo/evcam/util/SegmentKeyTest.java
package com.kooo.evcam.util;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class SegmentKeyTest {
    @Test public void fourLanesShareOneKey() {
        assertEquals("20261125_120000", SegmentKey.of("20261125_120000_front.mp4"));
        assertEquals("20261125_120000", SegmentKey.of("20261125_120000_back.mp4"));
    }

    @Test public void tempFileStripsTmpFirst() {
        assertEquals("20261125_120000", SegmentKey.of("20261125_120000_left.mp4.tmp"));
    }

    @Test public void nonLaneFileKeepsOwnKey() {
        assertEquals("20261125_120000_evs", SegmentKey.of("20261125_120000_evs.jpg"));
    }
}
```

```java
// app/src/test/java/com/kooo/evcam/util/VersionComparatorTest.java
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
gradlew.bat test                    # JVM 单测
gradlew.bat connectedAndroidTest    # 真机/模拟器 instrumentation
```

报告：`app/build/reports/tests/testDebugUnitTest/index.html`。

## 4. 真机验证矩阵（不可自动化）

每次改 EVS 链路，至少跑一遍：

| # | 场景 | 判定 |
|---|---|---|
| 1 | 冷启动 → 自动出流 | 状态条 `帧=` 递增 |
| 2 | 录制 5 分钟 | 4 个文件同时增长，换段后 `.mp4` 可播 |
| 3 | 录制中进 360 | 通知变「已暂停」，退出 4 s 后恢复 |
| 4 | 录制中倒车 | 同上，且原生倒车影像不卡 |
| 5 | 直接熄火/重启 | 开机自动录制 |
| 6 | U 盘拔插 | 切换目录，不丢当前段 |
| 7 | 存储写满 | 按段清理，最新段保留 |
| 8 | 画质切换 | 下一分段码率变化（`segment open bitrate=`） |
| 9 | 远程状态指令 | 返回帧计数 |
| 10 | 后台 30 分钟 | 通知常驻、帧计数持续 |

## 5. 覆盖率怎么算

项目没有覆盖率插件。`dev` 技能要求 90% 覆盖，但这里要现实：

- **纯逻辑层**（抽出来的 Util）：目标 90%；
- **Android 层**：不追覆盖率，用上面的真机矩阵兜底；
- 每加一个 Util，`jacoco` 可后续接入（当前不要为覆盖率引入新插件，AGP 9 兼容性未验证）。

## 6. 新增测试的命名

```text
app/src/test/java/com/kooo/evcam/util/      纯逻辑
app/src/test/java/com/kooo/evcam/remote/    解析类
app/src/androidTest/java/com/kooo/evcam/    需要真机的
```

类名 `<被测类>Test`，方法名英文小驼峰描述行为（`testBuildBeatsReleaseOnSameBase`），
与项目代码的中文注释风格不冲突（断言消息可以用中文）。
