# 缺陷单：`splitBannerDirect` JNI 临界区违规导致 SIGABRT（T05-F1）

> 发现日期：2026-12-09｜发现场景：W3 台架 T05（shm 模式，mock 30fps）
> 影响面：**凡是启用 native shm 横幅拆分的场景**（真车 hook/daemon 的 shm 路径）
> 严重级别：**P0（阻塞 debug 包上 shm/hook 路径的任何验证；release 包为潜在 UB）**

---

## 1. 现象

`--shm` 模式启动 mock 后 30 秒内 App 连续 SIGABRT：

```
F libc  : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 23636 (EvsRawClient)
F DEBUG : Abort message: 'JNI DETECTED ERROR IN APPLICATION: thread
          Thread[3,tid=23636,Runnable,...,"EvsRawClient"] using JNI after critical get
          in call to GetObjectArrayElement
          from int com.kooo.evcam.EvsYuvNative.splitBannerDirect(java.nio.ByteBuffer, int, byte[][], int, int, int, int)'
```

调用栈（关键帧）：

```
#09 CheckJNI::GetObjectArrayElement
#10 ndk_translation::DoTrampoline_JNIEnv_GetObjectArrayElement
#11 <anonymous>   ← libevs_yuv_jni.so: splitBannerDirect
```

崩溃后系统行为：`Scheduling restart of crashed service com.kooo.evcam/.EvsRecordingService in 1800000ms`（**30 分钟退避**，T05-F2）。

---

## 2. 根因（代码级，已逐行核对）

`app/src/main/cpp/evs_yuv_jni.c` L424–490，循环内先对 cam=0 调用 `GetPrimitiveArrayCritical`（进入临界区），随后在**同一临界区内**对 cam=1 调用 `GetObjectArrayElement`：

```c
for (int cam = 0; cam < 4; cam++) {
    lane_refs[cam] = (*env)->GetObjectArrayElement(env, lanes, cam);   // ← 临界区内调 JNI
    ...
    dst[cam] = (*env)->GetPrimitiveArrayCritical(env, lane_refs[cam], NULL);
}
```

JNI 规范明确：`GetPrimitiveArrayCritical` 与 `ReleasePrimitiveArrayCritical` 之间**不得调用其他 JNI 函数**（不得分配、不得阻塞）。ART 的 CheckJNI 直接 `abort()`。

### 为什么台架 T01/T03/T04 没崩、真车也可能"看起来正常"

| 场景 | 走的路径 | 结果 |
|---|---|---|
| TCP 模式 mock（T01/T03/T04） | mock 自己拆横幅，socket 发 4 路帧 | 不进 `splitBannerDirect` → 不崩 |
| shm 模式（生产路径） + **debug 包** | `deliverShmBanner` → `splitBannerDirect` | **必崩**（CheckJNI 开启） |
| shm 模式 + **release 包** | 同上 | CheckJNI 关闭 → 不 abort，但仍是 **未定义行为**（ART 版本/GC 时机变化可能死锁或出错） |

历史实车 hook 录制（11–15fps 四路成片）能跑通，说明当时用的是 release/非 debuggable 包，或该 ROM 未启用 CheckJNI。**这不代表代码正确**——它只是没被检查。

### 同文件其他位置（P2，非本次崩溃点）

| 函数 | 行 | 模式 | 处置 |
|---|---|---|---|
| `yuyvToArgb` | 227–229 | 连续两次 `GetPrimitiveArrayCritical`（src 后 dst） | 本机 ART 实测容忍（预览长期运行未崩），规范上仍属违规；P2 统一整改 |
| `yuyvToRgb565` | 294–296 | 同上 | 同上 |
| `yuyvToNv12Direct` | 182–196 | dst 为直接缓冲 + 单次 critical | 合规，无需改 |

---

## 3. 补丁（待批准后应用）

原则：**两阶段**——先只做 JNI 查询（临界区外），再取数组指针，然后纯 memcpy，最后统一释放。

```c
    jsize count = (*env)->GetArrayLength(env, lanes);
    if (count < 4) return -1;

    jbyteArray lane_refs[4] = {NULL, NULL, NULL, NULL};
    jbyte *dst[4] = {NULL, NULL, NULL, NULL};
    int ok = 1;

    /* 阶段 1：只做 JNI 查询与校验，不进临界区。 */
    for (int cam = 0; cam < 4; cam++) {
        lane_refs[cam] = (jbyteArray) (*env)->GetObjectArrayElement(env, lanes, cam);
        if (lane_refs[cam] == NULL
                || (*env)->GetArrayLength(env, lane_refs[cam]) < lane_bytes) {
            ok = 0;
            break;
        }
    }

    /* 阶段 2：取数组指针（GetByteArrayElements 允许在期间调用 JNI；
       ART 的非移动堆通常返回原指针，不产生额外拷贝）。 */
    if (ok) {
        for (int cam = 0; cam < 4; cam++) {
            dst[cam] = (*env)->GetByteArrayElements(env, lane_refs[cam], NULL);
            if (dst[cam] == NULL) { ok = 0; break; }
        }
    }

    /* 阶段 3：纯内存拷贝，无 JNI 调用。 */
    if (ok) {
        const uint8_t *base = banner + banner_offset;
        for (int y = 0; y < height; y++) {
            const uint8_t *src = base + (size_t) y * banner_stride;
            for (int cam = 0; cam < 4; cam++) {
                memcpy(dst[cam] + (size_t) y * lane_row_bytes,
                       src + (size_t) cam * lane_row_bytes, lane_row_bytes);
            }
        }
    }

    /* 阶段 4：统一释放 + 清本地引用。 */
    for (int cam = 0; cam < 4; cam++) {
        if (dst[cam] != NULL) {
            (*env)->ReleaseByteArrayElements(env, lane_refs[cam], dst[cam],
                                             ok ? 0 : JNI_ABORT);
        }
        if (lane_refs[cam] != NULL) {
            (*env)->DeleteLocalRef(env, lane_refs[cam]);
        }
    }
    return ok ? 0 : -1;
```

**备选（更小改动）**：保留 `GetPrimitiveArrayCritical`，仅把 `GetObjectArrayElement` / `GetArrayLength` 提前到临界区外（两阶段）。本机 ART 实测允许 critical 嵌套（预览路径长期运行佐证），但规范上不干净，**不推荐**作为最终形态。

**风险**：低。语义不变（同尺寸、同布局、返回码不变），只是把 JNI 调用移出临界区；`GetByteArrayElements` 在 ART 非移动堆上不拷贝。

---

## 4. 回归计划（修好后立刻在模拟器执行）

| # | 步骤 | 通过标准 |
|---|---|---|
| R1 | 重新 `assembleStandardDebug` + 装模拟器 | 0 error |
| R2 | `--shm --fps 30` 跑 ≥3 分钟 | **0 次 SIGABRT**，App 进程 PID 不变 |
| R3 | 观察帧计数与 `preview frames` | 四路持续增长；convert 耗时不高于修复前（≥2 倍退化视为回归） |
| R4 | 压到 `--fps 0` | 允许出现 `frame pool exhausted`；**socket 读线程不死、不闪退、录像不断段** |
| R5 | 再跑 T01（realistic 5 循环） | 5/5 断言仍 PASS |
| R6 | 真车（待车机在线） | hook/shm 路径连续录制 ≥10 min，无 abort、无 tombstones |

> 铁律 13：本补丁在 **R2–R5 台架通过 + R6 实车通过** 之前**不提交 git**。

---

## 5. 关联问题

- **T05-F2**：崩溃后 `EvsRecordingService` 被系统 30 分钟退避重启 → 一次崩溃 = 半小时不录（P1）。
  机制已核对：服务已返回 `START_STICKY`（`EvsRecordingService` L387/394/400/404/416），30 min 延迟是 Android 对**连续崩溃服务**的退避保护，换 flag 解决不了。可行方向：不崩（本缺陷修复）+ 外部自愈（前台通知常驻 / AlarmManager 兜底拉起 / 开机与守护侧探活），归入 E 阶段加固。
- 台架 `--shm` 压力用例必须在本缺陷修复后才能给出「帧池耗尽」结论（当前被崩溃掩盖）。

---

## 6. 状态

| 项 | 状态 |
|---|---|
| 缺陷定位（根因 + 影响面） | ✅ 2026-12-09 |
| 补丁编写 | ✅ 2026-12-09（两阶段 + `GetByteArrayElements`） |
| 补丁应用 | ✅ 工作区已应用（**未提交**，铁律 13），`assembleStandardDebug` 编译通过 |
| 台架回归 R1–R5 | ✅ 2026-12-09 全过（shm 30fps/75fps 零 abort；T01 5/5 断言 PASS） |
| 实车回归 R6 | ⬜ 等车机在线 |

### 回归记录（2026-12-09）

| # | 结果 | 证据 |
|---|---|---|
| R1 编译 + 安装 | ✅ | `assembleStandardDebug` BUILD SUCCESSFUL；安装成功，TCP 模式 10fps 四路正常、`recorders started` |
| R2 shm 30fps × 3 min | ✅ | **同一 PID 23342 存活 185 s**（修复前 5 s 内连崩两次）；`Abort message` 计数 **0**；四路 `.tmp` 持续增长（~1.9 MB/路/3 min 段内） |
| R3 转换耗时 | ✅ | shm 路径 `avgConvert=27ms`（TCP 30fps 时 47–58ms；shm 少一次 socket payload 拷贝，符合预期） |
| R4 `--fps 0` 压帧池 | ✅ | 同 PID 2599 存活 95 s，0 abort；四路帧率 **~75 fps/路**（8384→9137 / 10 s）；**帧池耗尽 0 次**；丢帧发生在每路 recorder 队列（`left/right/front/back queue full, dropped=641~784`）——见下 |
| R5 T01 回归 | ✅ | realistic 5 循环（hold/gap 15 s）：pause 5 / resume 5（全部 `ok=true DAEMON_OK`，~5.6 s 恢复）/ 引擎操作 0 / watchdog 0 / 新增 mp4 20（=5×4）→ **5/5 断言 PASS** |

#### R4 附带结论：`frame pool exhausted` 在当前架构下不可达

- 读线程是**单线程同步**：`deliverShmBanner` 取 4 帧 → `handleFrame` → `onRawFrame`（recorder 队列 `offer`，满则立即 `release`）→ 返回后才取下一条横幅。帧不会在池里堆积。
- 真正的背压/丢帧点是 `EvsVideoRecorder` 的 6 格队列（L91/L264–270）：75 fps 下每路 2 分钟丢 600–800 帧，属**设计内丢帧**（保直播、丢历史帧）。
- 因此 T05 原断言「出现 frame pool exhausted」应改为：
  **「不限速输入下 App 不崩、读线程不死、丢帧只发生在 recorder 队列且可观测」**——本次已满足。