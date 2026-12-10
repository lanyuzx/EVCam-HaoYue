# EVCam 知识库

> 适用项目：吉利豪越 L（24/25 款，ECARX VX11_A3，Android 11）四路 EVS 行车记录仪
> 快照：**2026-12-09**｜分支 `feature/avm-hook-share`｜HEAD `6381d01`
> 版本：线上 **v163 / `1.7.3`**；当前测试 **v164 / `1.7.3-test-12082150`**（首启 A/B 修复，待实车 5 次冷启动验证）
> 代码规模：171 个 Java 类，约 7.5 万行；原生 daemon 源码在 `avm_probe/`

本目录把分散在源码、`docs/` 历史文档、`.opencode/skills/evcam-dev/` 开发规范中的知识，整理成**可顺序阅读、可按症状检索**的知识库。

---

## 1. 事实优先级（冲突时按此判断）

| 优先级 | 来源 | 说明 |
|---:|---|---|
| 1 | **当前分支源码** | 唯一运行时事实。版本号、默认值、常量以 `app/src/main/java/` 为准 |
| 2 | 本知识库 + `.opencode/skills/evcam-dev/` | 2026-12 整理的结论与经验；发现与源码冲突时应回写修正 |
| 3 | `docs/` 下带日期的调研/测试/排障文档 | 保留当时证据；版本号和路径可能已过期 |
| 4 | 根 `README.md`、`docs/README.md` 的版本列表 | **已明显滞后**（仍停留在 v113/v152），只用于追溯历史 |
| 5 | 外层归档、`replica/`、早期 hook 记录 | 不是当前 App 行为依据 |

> 结论必须标注置信度：**已实测 / 代码确认 / 经验判定待实车 / 未验证**。禁止把“经验判定”写成“已通过”。

---

## 2. 当前状态一句话版

- 实车 Camera2 摄像头数为 **0**，正式链路只能是 **root EVS HAL daemon → 抽象 socket `@evcam_evs`**。
- 四路 `1280×800@10fps` 预览/录像/回看；3 分钟分段；默认 10GB 上限（5/10/15 可配）。
- **预览机位 = 录像机位**：勾选才建编码器；未勾选灰色占位，省 CPU/存储。
- **停录只停录像**，保留 daemon、预览与补盲；`isRecording()` 与 `isRunning()` 分离。
- 原厂 360/倒车 **永远优先**：检测到就暂停 EVS；旁路 hook 默认关闭，仅保留实验开关。
- 时间水印默认开启（左上角“机位 + 时间”），GPS 第二行默认关闭。
- 授权只有一种：**绑定 9 位安装码的 9 位 HMAC 注册码**，无万能码；首次 1 天试用。
- 远程（钉钉/Telegram/飞书）在 EVS 模式下**录制/拍照不可用**，仅状态、前后台、退出等可用（代码确认，见 `06-remote.md`）。

---

## 3. 推荐阅读路径

### 第一次接手（约 40 分钟）

1. 本页 → `01-product.md`（产品边界与当前状态）
2. `02-architecture.md`（运行模型、服务、线程）
3. `03-evs-capture.md`（取流主链路与 360 避让）
4. `04-recording.md`（录制、编码、存储）
5. `13-code-map.md`（按任务找类）

### 接到一个 Bug

1. `11-troubleshooting.md` 的**强制流程**：先方案、后代码
2. 按症状查表 → 对应专题页的“故障模式”
3. ADB 可用先取证，落 `docs/evidence/YYYYMMDD_<topic>/`
4. 结论写回 `docs/排障记录_YYYYMMDD_<topic>.md`

### 要加功能

1. `02-architecture.md` 的分层职责
2. `08-config-contracts.md`（配置键、文件命名、协议、Intent）
3. `.opencode/skills/evcam-dev/references/conventions.md`（编码规范）
4. `09-build-release.md`（构建与版本号）

### 要出包/装车

`09-build-release.md` → `10-license-trial.md` → `11-troubleshooting.md`

---

## 4. 目录

| 文件 | 内容 |
|---|---|
| `01-product.md` | 产品定位、车型限制、能力矩阵、明确不支持项、版本与验收口径 |
| `02-architecture.md` | 进程/服务/线程模型、启动链路、包职责、保活与权限 |
| `03-evs-capture.md` | EVS HAL、daemon、socket 协议、机位映射、看门狗、360/倒车避让、hook 旁路 |
| `04-recording.md` | 录制服务状态机、分段、编码参数、GPU/CPU、水印、存储清理、U 盘 |
| `05-blindspot.md` | 补盲与车信号：三种信号源、自动探测、触发/显示、副屏限制与现状 |
| `06-remote.md` | 钉钉/Telegram/飞书、指令、上传限额、心跳、推流、扫码互传、在线更新 |
| `07-ui-playback.md` | 主界面/导航、回放分组、播放器、设置页、主题与资源约束 |
| `08-config-contracts.md` | SharedPreferences、Intent、文件名、协议、权限矩阵、改动影响速查 |
| `09-build-release.md` | JDK/SDK/Gradle、flavor、签名、release.bat、APK 命名、安装与常见失败 |
| `10-license-trial.md` | 安装码/注册码算法、试用 4 处落盘、防回拨、防爆破、售后流程 |
| `11-troubleshooting.md` | 排障工作流、症状→检查→根因表、证据采集命令、回归清单 |
| `12-history.md` | 版本演进、关键决策、已废弃/勿回退清单 |
| `13-code-map.md` | 包/类职责、关键入口方法、按任务定位 |
| `14-glossary.md` | EVS/AVM/VHAL/hook/stock/marker 等术语 |

配套但不重复的资料：

- `.opencode/skills/evcam-dev/SKILL.md`：操作规范（13 条铁律、分支策略、工作流）
- `.opencode/skills/evcam-dev/references/`：性能实测、分支、诊断、权限、数据契约、UI、测试等专题
- `docs/`：带日期的原始证据与历史方案
  - `docs/方案_原车360流旁路复制_20261209.md`：原厂 360 流复制（深/浅拷贝）调研、卡死机理与 P0–P4 路线
  - `docs/方案_360与EVCam共存_20261209.md`：四路共存架构（引擎旁路/运行期注入/接管时机）、状态机、实验清单；已吸收历史"双客户端/备用摄像头/V4L2/第二 Surface 已否决"结论
  - `docs/实施方案_360共存稳定_20261209.md`：**执行手册**（A 取证 → B 止血 → C 零阻塞 → D 共存 → E 加固 → F 发布），含证据台账、未知项、门禁与回滚
  - `docs/调研方案_无车机台架验证_20261209.md`：**无车机 ADB 期间的台架调研**（模拟器 + mock 帧源 + `setprop` 驱动 AVM），五个工作流、12 个二值断言用例、成功率与外推规则
- `docs/evidence/`：调研与审计产出
  - `docs/evidence/基线_实车数据汇总_20261209.md`：W0 产出——既有实车数据的收口（CPU/内存/温度/帧率/码率/权限通道/缺陷修复状态/未知项更新）
  - `docs/evidence/审计_状态机穷举_20261209.md`：W1 产出——12 格状态矩阵 + S-01–S-09 问题清单（全部锚代码行号，归属 P0/P1）
  - `docs/evidence/台架结果_20261209.md`：W2/W3 执行记录——T01–T05 全过（T05 按修正后断言）；分段 180 s 准点、断连 6.1 s 恢复、孤儿 tmp 进 Recovered；shm 极限 75 fps/路不崩；发现 T01-F1/F3、T02-F1、T04-F1、T05-F1/F2
  - `docs/evidence/缺陷_JNI_splitBannerDirect_20261209.md`：T05-F1 缺陷单——`splitBannerDirect` 临界区违规 → debug 包 shm 路径 SIGABRT；含根因、补丁、R1–R6 回归（R1–R5 台架全过，R6 待实车；补丁未提交）
- `avm_probe/mock_evsource.c`（+ `.x86_64`/`.arm64` 已编译产物、`build_mock_evsource.sh`）：W2 台架 mock 帧源，协议与 daemon/hook 逐字节一致，含首帧延迟/停发/跳帧测试开关
- `docs/台架手册_模拟器验证_20261209.md`：W2 操作手册（模拟器启动、mock 部署、`setprop` 驱动 AVM、T01–T05 断言命令、模拟器/车机差异清单）
- `tools/car_probe_kit.sh` + `tools/run_car_probe.ps1`：W5 上车一键取证（快照 + repro 双模式，产出 tgz 包；PC 侧一条命令完成推送/执行/拉回）
- `tools/avd_t01_avm_cycle.ps1`：台架 T01 一键用例（`setprop` 驱动 N 次 AVM 进出 + 自动 PASS/FAIL 断言）
  - `docs/共享方案评估_原厂渲染旁路_20261205.md`：hook PoC 与 Phase 2 接入、双客户端/第二 Surface/备用摄像头实测否决
  - `docs/C方案_探测结果.md`：2026-12-05 实测 `avm` 独占、`apa`/`rvc` 不可用、被抢的 360 不自动恢复

---

## 5. 维护约定

1. **改代码必须同步本知识库中受影响的事实**（常量、默认值、协议、流程）。
2. 新增/修改结论时写清：日期、分支/提交、证据来源、置信度。
3. 每个 bug 一份 `docs/排障记录_YYYYMMDD_<topic>.md`，修复提交与文档互相引用。
4. 测试包更新 `versionName = "1.7.3-test-MMddHHmm"`；正式发布才 +1 `versionCode`。
5. Windows shell 参数只用英文；中文放代码注释和文档。
6. 不要提交 `build/`、`local.properties`、个人 keystore。

---

## 6. 免责声明

本项目为实验性项目，视频可能延迟、卡顿、撕裂或中断，**不能替代原厂后视镜、倒车影像或盲区监测**，严禁用于实际驾驶决策。原厂 360/倒车功能始终优先。