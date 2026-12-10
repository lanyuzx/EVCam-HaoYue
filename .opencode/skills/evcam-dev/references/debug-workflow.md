# 排障、取证与实施方案规范

> 适用：EVCam 所有 bug、性能问题、车型适配、分支回归。
> 核心原则：**先出方案，再按最大可实施性/成功率执行；不要一上来改代码。**

---

## 一、强制流程

```text
现象确认
  → 取证（ADB 可用：落盘到本机仓库；ADB 不可用：历史经验 + 代码走查）
  → 假设排序
  → 方案 A/B（成功率、风险、回滚）
  → 用户确认
  → 最小改动
  → L0/L1 本地验证
  → 实车验证（可用 ADB 时）
  → 文档 + 提交 + 版本
```

用户没有明确说“直接改”时，**先给方案，不动代码**。

---

## 二、方案必须包含

1. **现象**：截图/日志/复现条件；
2. **影响**：P0/P1/P2；
3. **当前分支与主分支差异**：`git diff master..HEAD`、`git log`；
4. **证据**：ADB 日志、dumpsys、截图、历史文档；
5. **假设排序**：高/中/低，每条给依据；
6. **候选方案 A/B**：
   - 成功率估计（区间，不写 100%）；
   - 风险；
   - 回滚方式；
   - 是否需要实车；
7. **推荐方案**：为什么它“最大可实施性”；
8. **验收标准**：可量化，例如 5 次冷启动、10 次 360 进出、PSS 范围。

---

## 三、ADB 可用：先取证，再改代码

### 3.1 证据目录

统一落到本机仓库：

```text
docs/evidence/YYYYMMDD_<topic>/
  logcat.txt
  dumpsys_activity.txt
  dumpsys_meminfo.txt
  getprop.txt
  ps.txt
  files.txt
  evs_daemon.log
  screenshots/
```

### 3.2 采集命令

```bash
# 基础
adb devices -l
adb logcat -d > logcat.txt
adb shell dumpsys activity activities > dumpsys_activity.txt
adb shell dumpsys meminfo com.kooo.evcam > dumpsys_meminfo.txt
adb shell getprop > getprop.txt
adb shell ps -A > ps.txt
adb shell 'su 0 ls -lt /storage/emulated/0/DCIM/EVCam_Video' > files.txt

# EVS
adb shell getprop init.svc.evsrenderengine
adb shell getprop init.svc.evsapp
adb shell pidof evsapp evsrenderengine evs_camera_daemon
adb shell 'grep -E "@evcam_evs|@evcam_evs_hook" /proc/net/unix'
adb shell cat /data/local/tmp/evs_camera_daemon.log > evs_daemon.log

# 截图
adb exec-out screencap -p > screenshots/01.png
```

### 3.3 产出文档

```text
docs/排障记录_YYYYMMDD_<topic>.md
```

必须包含：

- 时间线；
- 复现步骤；
- 原始命令和输出；
- 截图路径；
- 结论；
- 待实车确认项；
- 关联提交/版本。

> 不允许只在终端看一眼 logcat 就下结论。

---

## 四、ADB 不可用：经验取证

按顺序读：

1. `docs/项目调研记忆.md`；
2. 历史测试报告 / 修复说明 / 车型适配清单；
3. `git log --oneline`、`git diff master..HEAD`；
4. 当前分支与 master 的启动/取流路径差异；
5. 本地模拟器、静态检查、`./gradlew test`。

结论必须标注置信度：

| 标签 | 含义 |
|---|---|
| 已实测 | 有实车/模拟器证据 |
| 代码走查/高置信 | 调用链明确，尚未实车 |
| 经验判定/待实车 | 结合历史，需实车确认 |
| 未验证 | 只有猜测 |

**禁止**把“经验判定”写成“已通过”。

---

## 五、最大可实施性 / 最大成功率

优先级：

1. 复用已验证路径（master / 上一稳定版本 / 已有模式）；
2. 小改优先，不动系统分区、不改 init/wrapper；
3. 多方案时先 A/B，不直接合并；
4. 不确定的修复要加兜底，但不能用兜底掩盖根因；
5. 启动类回归先做“与 master 路径对齐”的 A/B；
6. 360/倒车始终原厂优先，任何改动必须能回退 stock。

选择方案时写清楚：

```text
方案 A：最小改动，成功率约 xx%，风险低，可回滚
方案 B：更彻底，成功率约 xx%，风险中，需要实车
推荐：先 A，A 不通过再 B
```

---

## 六、Bug 文档模板

```text
# <问题标题>

> 日期 / 分支 / 版本 / 设备 / ADB 状态

## 1. 现象
## 2. 影响
## 3. 复现步骤
## 4. 证据
## 5. 当前分支 vs master 差异
## 6. 假设排序
## 7. 候选方案 A/B
## 8. 推荐方案与理由
## 9. 实施记录
## 10. 验证结果
## 11. 未验证/风险
## 12. 关联提交
```

---

## 七、验证分层

| 层 | 环境 | 内容 |
|---|---|---|
| L0 | 本机（Windows/macOS） | 构建、单测、Manifest/资源静态检查 |
| L1 | 模拟器 | UI、设置、图标、调试手势、无 EVS 路径 |
| L2 | 实车 + ADB | EVS 四路、录像、360/倒车、水印 |
| L3 | 实车长稳 | 冷启动 5 次、360 进出 10/50 次、长时间录像 |

ADB 不可用时只能完成 L0/L1；L2/L3 必须标注“待实车”。

---

## 八、近期案例

### 首启无 360 取不到流

- 主分支无 `restoreIfHooked()`；当前分支多了一步 hook 清理；
- 该步骤可能启动 stock、抢占 `avm`，或卡 ADB；
- 方案 A：hook 关闭且无 marker 时完全不碰 ADB/stock，启动路径退回 master；
- 方案 B：有 marker 时先恢复 stock，等 3 秒再起 daemon，必要时 force ensure；
- 先 A/B 实车验证，再决定是否合并。

### 首启 FGS 超时

- 权限/桌面图标弹窗触发 `onPause`；
- `onPause` 只看服务 `sRecording`，误停还没置位的服务；
- 修复后需 `pm clear` 冷启动验证。

### GPU 水印倒置

- 片元着色器多翻转一次 Y；
- 先静态走查 + 抽帧验证，不在没有证据时改 CPU 路径。
