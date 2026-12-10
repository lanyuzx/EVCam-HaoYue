# 分支策略与“代码丢失”排查（2026-12-09 更新）

> 适用：EVCam 仓库（当前工作区 `D:\HaoYue\EVCam-HaoYue`；macOS 历史路径仅作参考）
> 目的：避免“昨天做的功能今天不见了”，并给出恢复/移植路径。

---

## 一、当前分支地图

| 分支 | 用途 | 2026-12-09 位置 |
|---|---|---|
| `master` | 共用基线；24/25 款主线 | `3e08c94`（= `origin/master`） |
| `feature/avm-hook-share` | **当前工作分支**；360 hook、GPU 直送、停录保留预览、自动补盲、GPS 水印 | `6381d01`（= `origin/feature/avm-hook-share`） |
| `origin/feature/haoyue-l-2026` | 26 款；右上角纯时间水印、清晰 3 Mbps、9 位注册码复用、扫码日志回放 | `9a441af` |
| ~~`feature/haoyue-l-2026-bug`~~ | 26 款问题修复（历史分支，当前本地/远端已无） | — |
| `origin/feature/haoyue-l-2023` | 24/25 款共享功能同步 | `b2fd2c2` |
| ~~`bugfix/haoyue-l-2023-avm-cold-boot`~~ | 冷启动 AVM hook 修复（历史分支，当前本地/远端已无） | — |
| `origin/feature/haoyue-USB` | U 盘相关历史线 | `45d58fe` |

常用检查：

```bash
git branch --show-current
git log --graph --oneline --decorate --all --simplify-by-decoration
git merge-base master feature/avm-hook-share
git branch -a --contains <commit>
```

当前关键拓扑：

```text
6381d01 feature/avm-hook-share（= origin/feature/avm-hook-share）
3e08c94 master（= origin/master）    ← master 是 avm 的祖先
...
5388c97                           ← avm 与 2026 的共同祖先（2026-12-09 merge-base 复核）
| * 9a441af origin/feature/haoyue-l-2026
| * b2fd2c2 origin/feature/haoyue-l-2023
|/
af5de72 ...
```

结论：

- `feature/avm-hook-share` **确实基于 master**（master 是祖先）。
- `feature/haoyue-l-2026` 是从更早的 `5388c97` 分出去的，**不是** master tip。
- 基于 master ≠ 包含所有侧分支功能。

---

## 二、典型“代码丢失”案例：右上角时间水印

用户看到的现象：

- 当前分支只有左上角「机位 + 时间」`TimeWatermark`；
- 之前做的右上角纯时间水印不见了。

真实原因：

- 右上角实现是 `EvsTimestampOverlay.java`；
- 只提交在 `origin/feature/haoyue-l-2026` 的历史里：`c027197` / `b69b217`；
- 从未合并到 `master` 或 `feature/avm-hook-share`；
- 当前分支的 `TimeWatermark` 是 master 上的另一套实现。

验证：

```bash
git branch -a --contains c027197
# 只有 origin/feature/haoyue-l-2026

git branch -a --contains 0b56391
# master、feature/avm-hook-share、origin/master、origin/feature/avm-hook-share、origin/feature/haoyue-USB
```

所以不是文件被删除，也不是装 APK 导致；是**分支未合并**。

---

## 三、必须遵守的分支规则

1. **切分支前先 commit 或 stash**
   ```bash
   git status
   git stash push -m "wip: xxx"
   ```
   不要在未提交状态下 `checkout`/`reset`/`clean`。

2. **共用功能先落 master**
   - 新功能在 `master` 或独立 feature 分支开发；
   - 再 merge/cherry-pick 到 `feature/haoyue-l-2023`、`feature/haoyue-l-2026`、`feature/avm-hook-share`。

3. **并行开发用 worktree，不要来回 checkout**
   ```bash
   git worktree add ../EVCam-avm feature/avm-hook-share
   git worktree add ../EVCam-2026 feature/haoyue-l-2026
   ```

4. **打包前确认分支和版本**
   ```bash
   git branch --show-current
   grep -n "versionCode\|versionName" app/build.gradle.kts
   ```

5. **记录分支→车型/功能对应关系**
   - 2023/24/25 款：`feature/haoyue-l-2023` / `master`
   - 26 款：`feature/haoyue-l-2026`
   - AVM hook 实验：`feature/avm-hook-share`
   - 不要把 2026 专属功能默认合进 2023/AVM 分支。

6. **不要整段 cherry-pick 大分支**
   - `c027197` 带 `EvsVideoRecorder`、授权、H.265、扫码回放等 2026 改动；
   - 与 AVM 分支的 `EvsVideoRecorder` 差异很大（GPU/hook 逻辑）；
   - 只取需要的文件/逻辑，解决冲突后再提交。

---

## 四、推荐的功能移植方式

### A. 只移植水印样式（推荐）

当前分支的 `TimeWatermark` 已支持 CPU/GPU 两条路径。若只要 2026 的视觉效果：

- 位置：`overlayX = width - overlayW - margin`（右上角）；
- 内容：时间-only，或保留机位/GPS；
- 默认开启（v162 已改）；
- 设置文案从“左上角”改为“右上角”。

优点：不碰 CPU-only 的 `EvsTimestampOverlay`，GPU 直送也能显示。

### B. 精确移植 `EvsTimestampOverlay`

- 它是按 **CPU Y 平面**写的；当前默认 GPU 直送；
- 需要把文字贴图接到 `GpuYuyvEncoder` 的 overlay 纹理；
- 改动大，必须实车 A/B（CPU、PSS、码率、四路同步）。

### C. 整分支 merge

只适合两条分支功能高度重合时；当前 AVM 与 2026 差异大，不建议。

---

## 五、排查“代码丢失”的顺序

```text
1. git branch --show-current          # 当前分支对不对
2. git status                         # 有没有未提交/未跟踪
3. git reflog -30                     # 有没有 checkout/reset/rebase
4. git stash list                     # 有没有 stash
5. git log --all --oneline -S "关键字" # 代码在哪个提交
6. git branch -a --contains <commit>  # 在哪些分支
7. git worktree list                  # 是不是在另一个工作区
8. 对比 APK versionName / 构建目录
```

常见误判：

- 装的是 A 分支 APK，源码在 B 分支；
- 工作区是旧目录（外层同名空壳/另一个 worktree）；
- 设置默认值关闭（如时间角标旧默认 false），不是代码丢失；
- 功能在 CPU 路径，当前走 GPU 路径，代码在但不生效。

---

## 六、提交前检查

```bash
git diff --check
git status --short
git branch --show-current
grep -n "versionName" app/build.gradle.kts
```

提交信息建议：

```text
[功能] 豪越L自动补盲并新增GPS水印
[修复] 停录保留EVS预览并修复录像重启丢段
[性能] 修复hook客户端线程泄漏并降低watchdog轮询
[文档] 补充性能/内存/存储经验
```
