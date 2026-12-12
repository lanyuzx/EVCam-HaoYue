// LD_PRELOAD hook for evsrenderengine — 精确 JUMP_SLOT GOT hook 版本。
//
// 思路（这台车机实测结论）：
//   - 不能执行匿名内存（写对、读对、执行错）→ 排除 entry-hook 跳板
//   - 引擎内 patch 代码会在首次 deliverFrame 时 SIGSEGV → 排除 inline hook
//   - 正确方式：patch 引擎自身的 PLT GOT 槽
//
// 关键符号（车上 disasm 确认）:
//   StreamHandler::deliverFrame 内部有
//     bl _ZN7android8hardware11hidl_handleaSERKS1_@plt
//   调用时 x0 = 队列里的 hidl_handle*, x1 = desc + 0x20
//   BufferDesc: 0x00 w 0x04 h 0x08 fmt 0x0c usage 0x10 stride 0x20 handle
//
// Build: ./avm_probe/build_evs_hook.sh
// Run:   ./avm_probe/start_evs_capture.sh

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <linux/dma-buf.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <cstdarg>
#include <cerrno>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <vector>

#define LOG_TAG "EvsHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

static const char* TARGET_SYMBOL =
    "_ZN7android8hardware11hidl_handleaSERKS1_";

typedef void* (*hidl_assign_fn)(void* self, const void* other);
static hidl_assign_fn g_real_assign = nullptr;
static int64_t g_wrap_calls = 0;

// ---------- 简单文件日志 ----------
static void flog(const char* fmt, ...) {
    FILE* f = fopen("/data/local/tmp/hook_trace.log", "a");
    if (f == nullptr) return;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tmv;
    localtime_r(&ts.tv_sec, &tmv);
    fprintf(f, "%02d:%02d:%02d.%03ld ", tmv.tm_hour, tmv.tm_min, tmv.tm_sec,
            ts.tv_nsec / 1000000);
    va_list ap;
    va_start(ap, fmt);
    vfprintf(f, fmt, ap);
    va_end(ap);
    fputc('\n', f);
    fclose(f);
}

// ---------- SAFEST 远程读 ----------
static bool safe_read(const void* remote, void* out, size_t bytes) {
    struct iovec local;
    struct iovec remote_iov;
    memset(&local, 0, sizeof(local));
    memset(&remote_iov, 0, sizeof(remote_iov));
    remote_iov.iov_base = const_cast<void*>(remote);
    remote_iov.iov_len = bytes;
    local.iov_base = out;
    local.iov_len = bytes;
    ssize_t n = process_vm_readv(getpid(), &local, 1, &remote_iov, 1, 0);
    return n == (ssize_t)bytes;
}

// ---------- client socket ----------
static std::mutex g_client_mutex;
static int g_client_fd = -1;

// ---------- pending frame (single slot, newest wins) ----------
static std::mutex g_queue_mutex;
static std::condition_variable g_queue_cv;
#pragma pack(push, 1)
struct WireHeader {
    uint32_t magic;
    uint32_t camera_id;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t stride;
    uint32_t size;
    uint32_t flags;
    uint64_t timestamp_ns;
};
#pragma pack(pop)
static_assert(sizeof(WireHeader) == 40, "wire header must stay 40 bytes");

struct PendingFrame {
    WireHeader header;
    std::vector<uint8_t> data;
};
static PendingFrame g_pending;
static bool g_pending_valid = false;
static bool g_stop_sender = false;

// ---------- per camera throttle / counters ----------
static pthread_mutex_t g_camera_lock = PTHREAD_MUTEX_INITIALIZER;
static void* g_camera_self[8] = {nullptr};
static int g_camera_count = 0;
static int64_t g_last_send_ms[8] = {0};
static int g_sent_frames[8] = {0};
static int g_dumped_frames[8] = {0};

static const uint32_t FRAME_MAGIC = 0x45564331;
static const uint32_t FLAG_MMAP_FAILED = 1;

static int64_t g_send_interval_ms = 100;
static long g_max_frames_per_camera = 0;  // 0 = unlimited
static char g_socket_name[96] = "evcam_evs";
static const size_t MAX_FRAME_BYTES = 32u * 1024u * 1024u;
static const int DUMP_FRAMES_PER_CAMERA = 2;

// ION 横幅（车上实测）：5120x800、YUYV 2B/px，四路相机各占 1280 宽。
static const uint32_t BANNER_W = 5120;
static const uint32_t BANNER_H = 800;
static const uint32_t CAM_W = 1280;
static const uint32_t YUYV_FOURCC = 0x56595559;  // App 端 formatName=YUYV

// 共享内存 PoC：hook 把横幅写入 mmap 文件，只通过 socket 发小 header。
static const char* SHM_PATH =
        "/storage/emulated/0/Android/data/com.kooo.evcam/files/evcam_hook_shm";
static const uint32_t SHM_MAGIC = 0x45565332;       // "EVS2" control
static const uint32_t FRAME_MAGIC_SHM = 0x45564332; // banner in shm
static const uint32_t SHM_SLOT_COUNT = 4;
static const size_t SHM_CONTROL_BYTES = 4096;

static int g_shm_fd = -1;
static uint8_t* g_shm_base = nullptr;
static bool g_shm_ok = false;
static std::atomic<bool> g_client_shm{false};
static uint64_t g_shm_seq = 0;

// 原厂渲染停止后继续重发最后一帧横幅：
// 转向灯/360 关闭时引擎不再调用 assign，App 的 hook 链路会在 1.5s 后判 stale，
// 而 daemon 重启 + openCamera 还要 ~2.5s，中间会出现约 2–3s 预览/录像空窗。
// 这里在最后一次真实 assign 后，按 send_interval 重发同一 shm slot，
// 最多 RESEND_GRACE_MS；daemon 接管后自然切回。
static int64_t g_last_banner_ms = 0;
static int64_t g_last_resend_ms = 0;
static uint32_t g_last_shm_slot = 0;
static bool g_resend_logged = false;
static const int64_t RESEND_GRACE_MS = 4000;
static const int64_t RESEND_IDLE_MS = 150;

static int64_t now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static uint64_t now_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

// ---------- 每帧驻留计时（上机首测埋点） ----------
// hook 在引擎 deliverFrame 线程里做 mmap + DMA_BUF sync + 切片/拷贝 + 发送。
// 这段耗时直接叠加在原厂 360 的渲染线程上，是"共存是否掉帧"的唯一硬指标。
// 只统计真正发出的帧，按 256 帧窗口算 p50/p99/max，每 100 帧汇总一次。
// 开销：每帧 3 次 clock_gettime + 每 100 帧一次 256 元素排序，可忽略。
static const int TIMING_CAP = 256;
static const int TIMING_FLUSH_EVERY = 100;

struct FrameTiming {
    uint32_t copy_us[TIMING_CAP];    // 入口 → 拷贝完成（shm 路径为纯显存拷贝）
    uint32_t produce_us[TIMING_CAP]; // 入口 → 本 hook 全部工作结束（含发送/munmap）
    uint32_t total_us[TIMING_CAP];   // 入口 → 原函数返回（引擎线程真实驻留）
    int idx;
    int count;
    long long sent;
    long long throttled;             // 被 100ms 间隔限制掉的帧
};
static FrameTiming g_timing;
static std::atomic<uint64_t> g_shm_copy_ns{0};
static std::atomic<long long> g_queue_overwrites{0};

static uint32_t us_between(uint64_t from_ns, uint64_t to_ns) {
    if (to_ns <= from_ns) return 0;
    uint64_t us = (to_ns - from_ns) / 1000ULL;
    return us > 0xFFFFFFFFULL ? 0xFFFFFFFFu : (uint32_t)us;
}

static void timing_percentiles(const uint32_t* src, int n,
                               uint32_t* p50, uint32_t* p99, uint32_t* mx) {
    uint32_t tmp[TIMING_CAP];
    if (n > TIMING_CAP) n = TIMING_CAP;
    if (n <= 0) {
        *p50 = *p99 = *mx = 0;
        return;
    }
    memcpy(tmp, src, (size_t)n * sizeof(uint32_t));
    // 插入排序：n<=256，且仅在每 100 帧汇总时执行。
    for (int i = 1; i < n; i++) {
        uint32_t v = tmp[i];
        int j = i - 1;
        while (j >= 0 && tmp[j] > v) {
            tmp[j + 1] = tmp[j];
            j--;
        }
        tmp[j + 1] = v;
    }
    *p50 = tmp[(n - 1) * 50 / 100];
    *p99 = tmp[(n - 1) * 99 / 100];
    *mx = tmp[n - 1];
}

static void timing_flush() {
    int n = g_timing.count;
    if (n <= 0) return;
    uint32_t c50, c99, cmx, p50, p99, pmx, t50, t99, tmx;
    timing_percentiles(g_timing.copy_us, n, &c50, &c99, &cmx);
    timing_percentiles(g_timing.produce_us, n, &p50, &p99, &pmx);
    timing_percentiles(g_timing.total_us, n, &t50, &t99, &tmx);
    LOGI("frame timing n=%d copy=%u/%u/%u us produce=%u/%u/%u us "
         "total=%u/%u/%u us sent=%lld throttled=%lld queue_overwrite=%lld",
         n, c50, c99, cmx, p50, p99, pmx, t50, t99, tmx,
         g_timing.sent, g_timing.throttled,
         (long long)g_queue_overwrites.load());
    flog("timing n=%d copy=%u/%u/%u produce=%u/%u/%u total=%u/%u/%u "
         "sent=%lld throttled=%lld qover=%lld",
         n, c50, c99, cmx, p50, p99, pmx, t50, t99, tmx,
         g_timing.sent, g_timing.throttled,
         (long long)g_queue_overwrites.load());
    g_timing.count = 0;
    g_timing.idx = 0;
}

static void timing_record(uint32_t copy_us, uint32_t produce_us,
                          uint32_t total_us) {
    int i = g_timing.idx;
    g_timing.copy_us[i] = copy_us;
    g_timing.produce_us[i] = produce_us;
    g_timing.total_us[i] = total_us;
    g_timing.idx = (i + 1) % TIMING_CAP;
    if (g_timing.count < TIMING_CAP) g_timing.count++;
    g_timing.sent++;
    if (g_timing.sent % TIMING_FLUSH_EVERY == 0) timing_flush();
}

static int camera_index_for(void* self) {
    pthread_mutex_lock(&g_camera_lock);
    for (int i = 0; i < g_camera_count; i++) {
        if (g_camera_self[i] == self) {
            pthread_mutex_unlock(&g_camera_lock);
            return i;
        }
    }
    int idx = g_camera_count < 8 ? g_camera_count : 7;
    if (g_camera_count < 8) {
        g_camera_self[g_camera_count++] = self;
    }
    pthread_mutex_unlock(&g_camera_lock);
    return idx;
}

static void close_client_locked() {
    if (g_client_fd >= 0) {
        LOGI("client closed fd=%d", g_client_fd);
        close(g_client_fd);
        g_client_fd = -1;
    }
    g_client_shm.store(false);
}

static bool send_all(int fd, const void* data, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(data);
    size_t left = len;
    while (left > 0) {
        ssize_t n = send(fd, p, left, MSG_NOSIGNAL);
        if (n > 0) {
            p += n;
            left -= (size_t)n;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        return false;
    }
    return true;
}

static void enqueue(PendingFrame&& frame) {
    {
        std::lock_guard<std::mutex> lock(g_queue_mutex);
        // 单槽"最新帧胜出"：上一帧还没被发送线程取走就被覆盖 = 真实丢帧。
        if (g_pending_valid) g_queue_overwrites.fetch_add(1);
        g_pending = std::move(frame);
        g_pending_valid = true;
    }
    g_queue_cv.notify_one();
}

static bool init_shm() {
    const size_t banner_bytes = (size_t)BANNER_W * BANNER_H * 2;
    const size_t total = SHM_CONTROL_BYTES + banner_bytes * SHM_SLOT_COUNT;
    int fd = open(SHM_PATH, O_RDWR | O_CREAT | O_TRUNC, 0666);
    if (fd < 0) {
        LOGI("shm open failed path=%s errno=%d", SHM_PATH, errno);
        return false;
    }
    if (ftruncate(fd, (off_t)total) != 0) {
        LOGI("shm ftruncate failed errno=%d", errno);
        close(fd);
        return false;
    }
    void* p = mmap(nullptr, total, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        LOGI("shm mmap failed errno=%d", errno);
        close(fd);
        return false;
    }
    uint8_t* c = static_cast<uint8_t*>(p);
    uint32_t fields[8] = {
        SHM_MAGIC, 1, SHM_SLOT_COUNT, (uint32_t)banner_bytes,
        BANNER_W, BANNER_H, BANNER_W * 2, YUYV_FOURCC
    };
    memcpy(c, fields, sizeof(fields));
    g_shm_fd = fd;
    g_shm_base = c;
    g_shm_ok = true;
    g_last_banner_ms = 0;
    g_last_resend_ms = 0;
    g_last_shm_slot = 0;
    g_resend_logged = false;
    LOGI("shm ready path=%s size=%zu", SHM_PATH, total);
    flog("shm ready size=%zu", total);
    return true;
}

static bool send_banner_shm(const uint8_t* p, size_t fdsize) {
    const size_t banner_bytes = (size_t)BANNER_W * BANNER_H * 2;
    if (!g_shm_ok || p == nullptr || fdsize < banner_bytes) return false;
    std::lock_guard<std::mutex> lock(g_client_mutex);
    if (g_client_fd < 0 || !g_client_shm.load()) return false;
    uint32_t slot = (uint32_t)(g_shm_seq % SHM_SLOT_COUNT);
    uint8_t* dst = g_shm_base + SHM_CONTROL_BYTES + (size_t)slot * banner_bytes;
    memcpy(dst, p, banner_bytes);
    g_shm_copy_ns.store(now_ns());

    WireHeader h;
    memset(&h, 0, sizeof(h));
    h.magic = FRAME_MAGIC_SHM;
    h.camera_id = 0xFFFFFFFFu;
    h.width = BANNER_W;
    h.height = BANNER_H;
    h.format = YUYV_FOURCC;
    h.stride = BANNER_W * 2;
    h.size = (uint32_t)banner_bytes;
    h.flags = slot;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    h.timestamp_ns = (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
    bool ok = send_all(g_client_fd, &h, sizeof(h));
    if (!ok) close_client_locked();
    else {
        g_shm_seq++;
        g_last_shm_slot = slot;
        g_last_banner_ms = now_ms();
        g_resend_logged = false;
    }
    return ok;
}

// 最后一次真实横幅之后，按 10fps 重发同一个 slot；只重发 header，不重复拷贝。
static bool send_last_banner_shm() {
    if (!g_shm_ok) return false;
    std::lock_guard<std::mutex> lock(g_client_mutex);
    if (g_client_fd < 0 || !g_client_shm.load()) return false;
    int64_t now = now_ms();
    if (g_last_banner_ms <= 0) return false;
    int64_t age = now - g_last_banner_ms;
    if (age < RESEND_IDLE_MS || age > RESEND_GRACE_MS) return false;
    if (now - g_last_resend_ms < g_send_interval_ms) return false;
    if (!g_resend_logged) {
        g_resend_logged = true;
        LOGI("assign stopped %lldms ago, resend last banner (slot=%u, grace=%lldms)",
             (long long)age, g_last_shm_slot, (long long)RESEND_GRACE_MS);
    }
    WireHeader h;
    memset(&h, 0, sizeof(h));
    h.magic = FRAME_MAGIC_SHM;
    h.camera_id = 0xFFFFFFFFu;
    h.width = BANNER_W;
    h.height = BANNER_H;
    h.format = YUYV_FOURCC;
    h.stride = BANNER_W * 2;
    h.size = (uint32_t)((size_t)BANNER_W * BANNER_H * 2);
    h.flags = g_last_shm_slot;
    h.timestamp_ns = now_ns();
    bool ok = send_all(g_client_fd, &h, sizeof(h));
    if (!ok) close_client_locked();
    else g_last_resend_ms = now;
    return ok;
}

static void* queue_sender_thread(void*) {
    while (true) {
        PendingFrame frame;
        {
            std::unique_lock<std::mutex> lock(g_queue_mutex);
            if (!g_queue_cv.wait_for(lock, std::chrono::milliseconds(100),
                                     [] { return g_pending_valid || g_stop_sender; })) {
                // 没有真实 assign 时，按 100ms 节奏重发最后一帧 shm 横幅。
                lock.unlock();
                send_last_banner_shm();
                continue;
            }
            if (g_stop_sender) break;
            frame = std::move(g_pending);
            g_pending_valid = false;
        }

        std::lock_guard<std::mutex> client_lock(g_client_mutex);
        if (g_client_fd < 0) continue;
        bool ok = send_all(g_client_fd, &frame.header, sizeof(frame.header));
        if (ok && frame.header.size > 0) {
            ok = send_all(g_client_fd, frame.data.data(), frame.header.size);
        }
        if (!ok) close_client_locked();
    }
    return nullptr;
}

static void* server_thread(void*) {
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        LOGI("socket failed errno=%d", errno);
        return nullptr;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    const char* name = g_socket_name;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, strlen(name));
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name);
    if (bind(server, (struct sockaddr*)&addr, len) != 0) {
        LOGI("bind @%s failed errno=%d", name, errno);
        close(server);
        return nullptr;
    }
    listen(server, 4);
    LOGI("EVS socket listening @%s", name);
    flog("evs socket listening");

    while (true) {
        int client = accept(server, nullptr, nullptr);
        if (client < 0) {
            if (errno == EINTR) continue;
            usleep(100000);
            continue;
        }
        struct timeval tv;
        tv.tv_sec = 3;
        tv.tv_usec = 0;
        setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

        // PoC 握手：支持共享内存的客户端先发 "EVS2"；否则走旧 payload 协议。
        char hello[4] = {0};
        struct timeval rtv;
        rtv.tv_sec = 0;
        rtv.tv_usec = 500000;
        setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &rtv, sizeof(rtv));
        ssize_t hn = recv(client, hello, sizeof(hello), MSG_WAITALL);
        bool use_shm = (hn == 4 && memcmp(hello, "EVS2", 4) == 0 && g_shm_ok);

        {
            std::lock_guard<std::mutex> lock(g_client_mutex);
            close_client_locked();
            g_client_shm.store(use_shm);
            g_client_fd = client;
        }
        LOGI("EVS client connected fd=%d shm=%d", client, use_shm ? 1 : 0);
    }
    return nullptr;
}

static void dump_raw(int camera_id, const void* data, size_t size, uint32_t w,
                     uint32_t h, uint32_t fmt, uint32_t stride) {
    char path[160];
    snprintf(path, sizeof(path),
             "/data/local/tmp/evs_cam%d_%ux%u_fmt%u_stride%u_fd%zuB.raw",
             camera_id, w, h, fmt, stride, size);
    int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0644);
    if (fd < 0) {
        LOGI("open %s failed errno=%d", path, errno);
        return;
    }
    size_t written = 0;
    while (written < size) {
        ssize_t n = write(fd, (const uint8_t*)data + written, size - written);
        if (n <= 0) break;
        written += (size_t)n;
    }
    close(fd);
    LOGI("dumped %s bytes=%zu", path, written);
}

// 从 ION 横幅切出一路 quarter，做成一条带 YUYV fourcc 的消息入队。
static void enqueue_quarter(uint32_t cam_id, const uint8_t* banner,
                            size_t banner_rows) {
    size_t rows = banner_rows < BANNER_H ? banner_rows : BANNER_H;
    PendingFrame frame;
    memset(&frame.header, 0, sizeof(frame.header));
    frame.header.magic = FRAME_MAGIC;
    frame.header.camera_id = cam_id;
    frame.header.width = CAM_W;
    frame.header.height = BANNER_H;
    frame.header.format = YUYV_FOURCC;
    frame.header.stride = CAM_W * 2;  // bytes/row (协议 stride 与 App 端一致按字节)
    frame.header.size = (uint32_t)(CAM_W * 2 * BANNER_H);
    frame.header.flags = 0;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    frame.header.timestamp_ns =
        (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
    frame.data.resize((size_t)CAM_W * 2 * BANNER_H);
    uint8_t* dst = frame.data.data();
    for (size_t y = 0; y < rows; y++) {
        const uint8_t* src =
            banner + (y * BANNER_W + cam_id * CAM_W) * 2;
        memcpy(dst + y * CAM_W * 2, src, (size_t)CAM_W * 2);
    }
    enqueue(std::move(frame));
}

// 横幅模式：HAL 在同一个 8MB ION 里循环覆写，直接拷贝会抓到半新半旧的行（撕裂）。
// 策略：全量拷贝 A → 睡 20ms → 回读 8 个行组与 A 比对；全部一致才切片发送，
// 不稳定则全量重拷一次发送（B 的相位与 A 不同，撕裂概率大减）。
static int64_t g_fdump_seq = 0;

static bool save_fdump(uint32_t cam, const void* data, size_t bytes) {
    if (mkdir("/data/local/tmp/fdump", 0755) != 0 && errno != EEXIST) {
        return false;
    }
    char path[160];
    snprintf(path, sizeof(path),
             "/data/local/tmp/fdump/cam%u_s%lld.raw", cam,
             (long long)g_fdump_seq);
    int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0644);
    if (fd < 0) return false;
    size_t written = 0;
    while (written < bytes) {
        ssize_t n = write(fd, (const uint8_t*)data + written,
                          bytes - written);
        if (n <= 0) break;
        written += (size_t)n;
    }
    close(fd);
    return written == bytes;
}

static void send_banner_frames_stable(void* base, size_t fdsize, int buf_fd) {
    (void) buf_fd;
    size_t banner_rows = fdsize / ((size_t)BANNER_W * 2);
    if (banner_rows == 0) return;
    if (banner_rows > BANNER_H) banner_rows = BANNER_H;
    const uint8_t* p = static_cast<const uint8_t*>(base);
    size_t banner_bytes = banner_rows * BANNER_W * 2;

    // 调用方已做 DMA_BUF_IOCTL_SYNC(READ|START)。这里直接按四路切片，
    // 不再整幅复制 + 20ms 稳定比对：省掉每帧约 16MB 的额外拷贝和延迟。
    if (g_fdump_seq < 16 && save_fdump(9, p, banner_bytes)) {
        flog("fdump seq=%lld direct", (long long)g_fdump_seq);
    }
    for (uint32_t cam = 0; cam < 4; cam++) {
        enqueue_quarter(cam, p, banner_rows);
    }
    g_fdump_seq++;
}

// 非横幅回退：按 desc 字段发单帧。
static void send_single_frame(int camera, const void* base, size_t size,
                              uint32_t w, uint32_t h, uint32_t fmt,
                              uint32_t stride) {
    PendingFrame frame;
    memset(&frame.header, 0, sizeof(frame.header));
    frame.header.magic = FRAME_MAGIC;
    frame.header.camera_id = (uint32_t)camera;
    frame.header.width = w;
    frame.header.height = h;
    frame.header.format = fmt;
    frame.header.stride = stride;
    frame.header.size = (uint32_t)size;
    frame.header.flags = 0;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    frame.header.timestamp_ns =
        (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
    frame.data.resize(size);
    memcpy(frame.data.data(), base, size);
    enqueue(std::move(frame));
}

// hidl_handle::operator= 替身。deliverFrame 调用时 x1 = desc + 0x20。
static void install_svm_deinit_hook();
static void* hook_hidl_assign(void* self, const void* other) {
    const uint64_t t_entry_ns = now_ns();
    bool frame_sent = false;
    bool copied_shm = false;
    if (other != nullptr) g_wrap_calls++;
    // 首次 assign 时 libvc_avm/libSurroundViewSim 已加载（sdk init 完成），
    // 安装 svm_3rdparty_init 的 GOT wrapper，修复 vendor 二次 init 无 deinit
    // 导致的 abort（引擎进程退出 → 帧流中断）。
    install_svm_deinit_hook();    if (g_wrap_calls <= 20 || (g_wrap_calls % 30 == 0)) {
        flog("assign in self=%p other=%p calls=%lld", self, other,
             (long long)g_wrap_calls);
    }

    const uint8_t* desc = (const uint8_t*)other - 0x20;
    uint8_t head[0x28];
    bool ok = (other != nullptr &&
               safe_read(desc, head, sizeof(head)));
    uint32_t w = 0, h = 0, fmt = 0, usage = 0, stride = 0;
    const void* handle = nullptr;
    if (ok) {
        memcpy(&w, head + 0x00, 4);
        memcpy(&h, head + 0x04, 4);
        memcpy(&fmt, head + 0x08, 4);
        memcpy(&usage, head + 0x0c, 4);
        memcpy(&stride, head + 0x10, 4);
        memcpy(&handle, head + 0x20, 8);
    }

    bool sane = ok && (w > 0 && w <= 4096) && (h > 0 && h <= 8192) &&
                (stride > 0 && stride <= 32768) && (fmt != 0);

    // 前 12 个调用打一次完整 header + handle dump，帮助确定布局
    static int dumped_headers = 0;
    if (ok && dumped_headers < 12) {
        dumped_headers++;
        flog("desc[%d] self=%p other=%p:", dumped_headers, self, other);
        flog("  hdr: %08x %08x %08x %08x  %08x %08x %08x %08x", w, h, fmt,
             usage, stride, *(const uint32_t*)(head + 0x14),
             *(const uint32_t*)(head + 0x18), *(const uint32_t*)(head + 0x1c));
        const int* nh = (const int*)handle;
        int nhv[8] = {0};
        if (safe_read(handle, nhv, sizeof(nhv))) {
            flog("  handle: v=%d nfds=%d nints=%d d0=%08x d1=%08x d2=%08x d3=%08x",
                 nhv[0], nhv[1], nhv[2], nhv[3], nhv[4], nhv[5], nhv[6],
                 nhv[7]);
        } else {
            flog("  handle unreadable");
        }
        uint8_t fd_probe[64];
        int buf_fd = nhv ? nhv[3] : -1;
        if (buf_fd > 0 && safe_read((void*)(uintptr_t)1, fd_probe, 0)) {
            // placeholder, 不读 fd（fd 我们直接 mmap）
        }
        if (buf_fd > 0) {
            void* m = mmap(nullptr, 4096, PROT_READ, MAP_SHARED, buf_fd, 0);
            if (m != MAP_FAILED) {
                flog("  buf@fd=%d first 64 bytes:", buf_fd);
                uint8_t* b = (uint8_t*)m;
                flog("   %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x",
                     b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8],
                     b[9], b[10], b[11], b[12], b[13], b[14], b[15]);
                flog("   %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x",
                     b[16], b[17], b[18], b[19], b[20], b[21], b[22], b[23],
                     b[24], b[25], b[26], b[27], b[28], b[29], b[30], b[31]);
                munmap(m, 4096);
            } else {
                flog("  buf@fd=%d mmap failed errno=%d", buf_fd, errno);
            }
        }
    }

    if (!sane) {
        if (g_real_assign) return g_real_assign(self, other);
        return self;
    }

    int camera = camera_index_for(self);
    if (camera < 0 || camera > 3) camera = 0;
    int64_t now = now_ms();
    if (g_wrap_calls < 40 || (g_wrap_calls % 100 == 0)) {
        LOGI("assign cam=%d calls=%lld %ux%u fmt=%u usage=%u stride=%u",
             camera, (long long)g_wrap_calls, w, h, fmt, usage, stride);
    }

    if (now - g_last_send_ms[camera] >= g_send_interval_ms &&
        (g_max_frames_per_camera <= 0 ||
         g_sent_frames[camera] < g_max_frames_per_camera)) {
        g_last_send_ms[camera] = now;
        g_sent_frames[camera]++;
        frame_sent = true;

        int fd = -1;
        int num_fds = 0;
        int num_ints = 0;
        if (handle != nullptr) {
            const int* nh = static_cast<const int*>(handle);
            num_fds = nh[1];
            num_ints = nh[2];
            if (num_fds > 0) fd = nh[3];
        }

        if (fd >= 0) {
            // vendor desc 的 width/height/stride 不可信（实测 1280x3200 fmt1280）。
            // 真实 buffer 是 ION 横幅：5120x800、2B/px（YUYV），四路各占 1280 宽。
            // fd 大小 == 8196096 (=5120*800*2 + 4096 页尾) 时按横幅切片发送。
            size_t fdsize = (size_t)lseek(fd, 0, SEEK_END);
            lseek(fd, 0, SEEK_SET);
            if (fdsize == 0 || fdsize > MAX_FRAME_BYTES) {
                fdsize = (size_t)stride * (size_t)h;
            }
            size_t size = fdsize;
            bool banner = fdsize >= BANNER_W * BANNER_H * 2;
            if (size <= MAX_FRAME_BYTES) {
                void* base = mmap(nullptr, size, PROT_READ, MAP_SHARED, fd, 0);
                if (base != MAP_FAILED) {
                    if (g_dumped_frames[camera] < DUMP_FRAMES_PER_CAMERA) {
                        g_dumped_frames[camera]++;
                        dump_raw(camera, base, size, w, h, fmt, stride);
                    }
                    if (banner) {
                        // 读前做 dma-buf 同步：DMA 直写内存而 CPU 缓存可能
                        // 留着旧行（读出半新半旧行带 = 常见控制器缺陷），
                        // BEGIN+READ 让内核失效缓存，保证读到真实内存。
                        struct dma_buf_sync ds;
                        memset(&ds, 0, sizeof(ds));
                        ds.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START;
                        if (ioctl(fd, DMA_BUF_IOCTL_SYNC, &ds) != 0) {
                            static bool warned = false;
                            if (!warned) {
                                flog("dmabuf sync READ|START failed errno=%d",
                                     errno);
                                warned = true;
                            }
                        }
                        if (!(g_client_shm.load()
                              && send_banner_shm((const uint8_t*)base, fdsize))) {
                            send_banner_frames_stable(base, fdsize, fd);
                        } else {
                            copied_shm = true;
                        }
                        ds.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END;
                        ioctl(fd, DMA_BUF_IOCTL_SYNC, &ds);
                    } else {
                        send_single_frame(camera, base, size, w, h, fmt,
                                          stride);
                    }
                    munmap(base, size);
                } else {
                    LOGI("mmap cam=%d failed errno=%d", camera, errno);
                }
            } else {
                LOGI("frame too large cam=%d size=%zu", camera, size);
            }
        } else {
            LOGI("assign cam=%d numFds=%d numInts=%d (no fd)", camera, num_fds,
                 num_ints);
        }
    }

    if (!frame_sent) g_timing.throttled++;
    const uint64_t t_produce_ns = now_ns();
    void* ret = nullptr;
    if (g_real_assign) ret = g_real_assign(self, other);
    if (frame_sent) {
        uint32_t copy_us = copied_shm
                ? us_between(t_entry_ns, g_shm_copy_ns.load())
                : us_between(t_entry_ns, t_produce_ns);
        timing_record(copy_us,
                      us_between(t_entry_ns, t_produce_ns),
                      us_between(t_entry_ns, now_ns()));
    }
    return g_real_assign ? ret : self;
}

// ---------- 进程判定 ----------
static char g_exe_path[256] = {0};

static bool is_engine_process() {
    ssize_t n = readlink("/proc/self/exe", g_exe_path, sizeof(g_exe_path) - 1);
    if (n <= 0) return false;
    g_exe_path[n] = '\0';
    return strstr(g_exe_path, "evsrenderengine") != nullptr;
}

static bool is_evsapp_process() {
    ssize_t n = readlink("/proc/self/exe", g_exe_path, sizeof(g_exe_path) - 1);
    if (n <= 0) return false;
    g_exe_path[n] = '\0';
    return strstr(g_exe_path, "evsapp") != nullptr;
}

// TEST ONLY: evsapp --test 在无 VHAL 环境会空指针崩溃（subscribeToVHal）。
// 用 EVCAM_PATCH_EVSAPP=1 启动时把 main 里的 subscribeVehicle 调用 NOP 掉，
// 让它继续进入相机流。生产环境不要打开。
static uintptr_t find_exe_base_from_maps(const char* exe) {
    FILE* f = fopen("/proc/self/maps", "r");
    if (f == nullptr) return 0;
    char line[512];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), f) != nullptr) {
        if (strstr(line, exe) == nullptr) continue;
        unsigned long s = 0;
        unsigned long e = 0;
        unsigned long off = 0;
        if (sscanf(line, "%lx-%lx %*s %lx", &s, &e, &off) == 3) {
            if (off == 0) {
                base = (uintptr_t)s;
                break;
            }
        }
    }
    fclose(f);
    return base;
}

static void patch_evsapp_test_call() {
    flog("evsapp patch enter");
    if (getenv("EVCAM_PATCH_EVSAPP") == nullptr) {
        flog("evsapp patch env not set");
        return;
    }
    uintptr_t base = find_exe_base_from_maps("/system/bin/evsapp");
    flog("evsapp patch base=%p", (void*)base);
    if (base == 0) return;

    const uintptr_t kCall = 0x268d8;  // bl subscribeVehicle in main
    uintptr_t target = base + kCall;
    uintptr_t page = target & ~(uintptr_t)4095;
    if (mprotect((void*)page, 4096, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        LOGI("evsapp patch mprotect failed errno=%d", errno);
        flog("evsapp patch mprotect failed errno=%d", errno);
        return;
    }
    uint32_t before = *(uint32_t*)target;
    *(uint32_t*)target = 0xD503201F;  // nop
    __builtin___clear_cache((char*)target, (char*)target + 4);
    uint32_t after = *(uint32_t*)target;
    mprotect((void*)page, 4096, PROT_READ | PROT_EXEC);
    LOGI("evsapp test patch applied at %p before=0x%08x after=0x%08x",
         (void*)target, before, after);
    flog("evsapp test patch applied at %p before=0x%08x after=0x%08x",
         (void*)target, before, after);

    // TEST ONLY: checkCalibrationLoop 在没有 VHAL 的 --test 环境会空指针。
    // 直接 ret，跳过校准轮询线程。
    uintptr_t calib = base + 0x36ae0;  // RenderAvmInsideViewVX11::checkCalibrationLoop
    uintptr_t calibPage = calib & ~(uintptr_t)4095;
    if (mprotect((void*)calibPage, 4096,
                 PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
        *(uint32_t*)calib = 0xD65F03C0;  // ret
        __builtin___clear_cache((char*)calib, (char*)calib + 4);
        mprotect((void*)calibPage, 4096, PROT_READ | PROT_EXEC);
        LOGI("evsapp calibration loop patched at %p", (void*)calib);
        flog("evsapp calibration loop patched at %p", (void*)calib);
    }
}

// ---------- vaddr -> img offset ----------
static bool vaddr_to_img(const uint8_t* img, uintptr_t vaddr, size_t* off) {
    const Elf64_Ehdr* eh = (const Elf64_Ehdr*)img;
    for (int i = 0; i < eh->e_phnum; i++) {
        const Elf64_Phdr* ph =
            (const Elf64_Phdr*)(img + eh->e_phoff + (size_t)i * eh->e_phentsize);
        if (ph->p_type != PT_LOAD) continue;
        if (vaddr < ph->p_vaddr) continue;
        if (vaddr >= ph->p_vaddr + ph->p_memsz) continue;
        *off = ph->p_offset + (vaddr - ph->p_vaddr);
        return true;
    }
    return false;
}

// ---------- maps 里找 slot 段的 perms ----------
static bool get_maps_info(uintptr_t addr, char* perms, uintptr_t* region_start,
                          uintptr_t* region_end) {
    FILE* f = fopen("/proc/self/maps", "r");
    if (f == nullptr) return false;
    char line[512];
    bool ok = false;
    while (fgets(line, sizeof(line), f) != nullptr) {
        unsigned long s = 0;
        unsigned long e = 0;
        char p[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &s, &e, p) == 3) {
            if (addr >= (uintptr_t)s && addr < (uintptr_t)e) {
                snprintf(perms, 8, "%s", p);
                *region_start = (uintptr_t)s;
                *region_end = (uintptr_t)e;
                ok = true;
                break;
            }
        }
    }
    fclose(f);
    return ok;
}

static int prot_from_perms(const char* perms) {
    int prot = PROT_NONE;
    if (perms[0] == 'r') prot |= PROT_READ;
    if (perms[1] == 'w') prot |= PROT_WRITE;
    if (perms[2] == 'x') prot |= PROT_EXEC;
    return prot;
}

static int patch_lib_got_slots(const char* lib_path_sub, const void* real_fn,
                               const void* shim_fn, const char* tag) {
    FILE* f = fopen("/proc/self/maps", "r");
    if (f == nullptr) return -1;
    int hits = 0;
    char line[512];
    while (fgets(line, sizeof(line), f) != nullptr) {
        if (strstr(line, lib_path_sub) == nullptr) continue;
        // 只扫 r-*（r-x 数据不太可能，但读也安全）
        if (strstr(line, "r-x") != nullptr) continue;

        unsigned long sAddr = 0;
        unsigned long eAddr = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &sAddr, &eAddr, perms) != 3) continue;
        if (eAddr - sAddr > 32u * 1024u * 1024u) continue;

        volatile void** p = (volatile void**)sAddr;
        size_t words = (eAddr - sAddr) / sizeof(void*);
        for (size_t i = 0; i < words; i++) {
            if ((const void*)p[i] != real_fn) continue;
            uintptr_t slot = sAddr + i * sizeof(void*);
            char perms2[8] = {0};
            uintptr_t rs = 0;
            uintptr_t re = 0;
            if (!get_maps_info(slot, perms2, &rs, &re)) continue;
            int prot = prot_from_perms(perms2);
            uintptr_t page = slot & ~(uintptr_t)4095;
            bool need_prot = (prot & PROT_WRITE) == 0;
            if (need_prot) {
                if (mprotect((void*)page, 4096, prot | PROT_WRITE) != 0) {
                    LOGI("[%s] mprotect failed errno=%d slot=%p", tag, errno,
                         (void*)slot);
                    continue;
                }
            }
            const_cast<void**>(p)[i] = const_cast<void*>(shim_fn);
            if (need_prot) mprotect((void*)page, 4096, prot);
            hits++;
            LOGI("[%s] slot %s @%p patched -> %p", tag, perms2, (void*)slot,
                 shim_fn);
            flog("[%s] slot @%p patched", tag, (void*)slot);
        }
    }
    fclose(f);
    flog("[%s] pointer scan hits=%d", tag, hits);
    return hits;
}

// ---------- svm_3rdparty_init double-init fix ----------
// vendor bug：车门/车窗状态 transact 触发 init_sdk 二次调用，svm_3rdparty_init
// 检测到"未 deinit 再次 init"直接 abort（引擎进程退出 → 帧流中断）。
// 解法：patch libvc_avm 里指向 svm_3rdparty_init 的 GOT 槽，wrapper 在第二次
// 及以后调用前先调用 svm_3rdparty_deinit()（vendor 自己的 deinit 路径同款）。
static int (*g_real_svm_init)(int mode);
static void (*g_real_svm_deinit)(void);
static volatile int g_svm_init_calls = 0;
static bool g_svm_hook_installed = false;

static int svm3p_init_shim(int mode) {
    int n = __sync_add_and_fetch(&g_svm_init_calls, 1);
    if (n > 1 && g_real_svm_deinit != nullptr) {
        flog("svm re-init n=%d, deinit first", n);
        g_real_svm_deinit();
    }
    return g_real_svm_init(mode);
}

static void install_svm_deinit_hook() {
    if (g_svm_hook_installed) return;
    g_svm_hook_installed = true;
    void* pInit = dlsym(RTLD_DEFAULT, "svm_3rdparty_init");
    void* pDeinit = dlsym(RTLD_DEFAULT, "svm_3rdparty_deinit");
    if (pInit == nullptr || pDeinit == nullptr) {
        flog("svm hook dlsym failed init=%p deinit=%p", pInit, pDeinit);
        return;
    }
    g_real_svm_init = (int (*)(int))pInit;
    g_real_svm_deinit = (void (*)(void))pDeinit;
    int hits = patch_lib_got_slots("libvc_avm.so", pInit,
                                   (const void*)&svm3p_init_shim,
                                   "svm-init");
    LOGI("svm init hook installed hits=%d", hits);
    flog("svm hook installed hits=%d", hits);
}

// 在引擎全部可读段里找指向 g_real_assign 的槽。理论上注册表仅 1 个：
// 就是该函数的 GOT/JUMP_SLOT 槽（重定位后的值 == dlsym 地址）。
static int patch_engine_got_slots(void* hook_addr) {
    return patch_lib_got_slots(g_exe_path, (const void*)g_real_assign,
                               hook_addr, "hidl-assign");
}

static void patch_engine_keep_stream(uintptr_t base) {
    if (getenv("EVCAM_KEEP_STREAM") == nullptr) return;
    struct Patch { uintptr_t off; const char* name; };
    const Patch patches[] = {
        {0x1b724, "asyncStopStream"},
        {0x1b534, "shutdown"},
    };
    for (const auto& p : patches) {
        uintptr_t target = base + p.off;
        uintptr_t page = target & ~(uintptr_t)4095;
        if (mprotect((void*)page, 4096, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
            LOGI("keep-stream mprotect %s failed errno=%d", p.name, errno);
            flog("keep-stream mprotect %s failed errno=%d", p.name, errno);
            continue;
        }
        *(uint32_t*)target = 0xD65F03C0;  // ret
        __builtin___clear_cache((char*)target, (char*)target + 4);
        mprotect((void*)page, 4096, PROT_READ | PROT_EXEC);
        LOGI("keep-stream patched %s at %p", p.name, (void*)target);
        flog("keep-stream patched %s at %p", p.name, (void*)target);
    }
}

__attribute__((constructor)) static void init_hook() {
    LOGI("libevs_hook loaded pid=%d", getpid());
    if (is_evsapp_process()) {
        patch_evsapp_test_call();
        return;
    }
    if (!is_engine_process()) {
        LOGI("not evsrenderengine, skip hook");
        return;
    }
    flog("init hook pid=%d", getpid());

    const char* socket_env = getenv("EVCAM_HOOK_SOCKET");
    if (socket_env != nullptr && socket_env[0] != '\0' &&
        strlen(socket_env) < sizeof(g_socket_name)) {
        snprintf(g_socket_name, sizeof(g_socket_name), "%s", socket_env);
    }
    const char* interval_env = getenv("EVCAM_HOOK_INTERVAL_MS");
    if (interval_env != nullptr) {
        long value = strtol(interval_env, nullptr, 10);
        if (value >= 20 && value <= 1000) g_send_interval_ms = value;
    }
    const char* max_env = getenv("EVCAM_HOOK_MAX_FRAMES");
    if (max_env != nullptr) {
        long value = strtol(max_env, nullptr, 10);
        if (value >= 0) g_max_frames_per_camera = value;
    }
    LOGI("hook config socket=@%s interval=%lldms max_frames=%ld",
         g_socket_name, (long long)g_send_interval_ms, g_max_frames_per_camera);
    flog("config socket=%s interval=%lld max=%ld", g_socket_name,
         (long long)g_send_interval_ms, g_max_frames_per_camera);
    init_shm();

    struct BaseCtx {
        uintptr_t base;
    } ctx{0};
    dl_iterate_phdr(
        [](struct dl_phdr_info* info, size_t, void* data) -> int {
            ((BaseCtx*)data)->base = (uintptr_t)info->dlpi_addr;
            return 1;
        },
        &ctx);
    uintptr_t base = ctx.base;
    LOGI("engine base=%p", (void*)base);
    patch_engine_keep_stream(base);

    void* real = dlsym(RTLD_DEFAULT, TARGET_SYMBOL);
    if (real == nullptr) {
        LOGI("dlsym failed: %s", dlerror());
        return;
    }
    g_real_assign = (hidl_assign_fn)real;
    LOGI("target symbol %p", real);
    flog("symbol=%p", real);

    int hits = patch_engine_got_slots((void*)&hook_hidl_assign);
    LOGI("got slots patched=%d hook=%p", hits, (void*)&hook_hidl_assign);
    flog("patched=%d", hits);
    if (hits == 0) {
        LOGI("no got slot patched, hook inactive");
        return;
    }

    pthread_t server;
    if (pthread_create(&server, nullptr, server_thread, nullptr) == 0) {
        pthread_detach(server);
    }
    pthread_t sender;
    if (pthread_create(&sender, nullptr, queue_sender_thread, nullptr) == 0) {
        pthread_detach(sender);
    }
}
