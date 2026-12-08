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
#include <stdlib.h>
#include <sys/syscall.h>

#include <cstdarg>
#include <cerrno>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <vector>

#define LOG_TAG "EvsHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// bionic API 30 才有 memfd_create，Android 9 用系统调用兜底（arm64 syscall 279）。
#ifndef __NR_memfd_create
#define __NR_memfd_create 279
#endif
extern "C" int memfd_create(const char* name, unsigned int flags) {
    return (int)syscall(__NR_memfd_create, name, flags);
}

static const char* TARGET_SYMBOL =
    "_ZN7android8hardware11hidl_handleaSERKS1_";

typedef void* (*hidl_assign_fn)(void* self, const void* other);
static hidl_assign_fn g_real_assign = nullptr;
static int64_t g_wrap_calls = 0;

// ---------- 简单文件日志 ----------
static void flog(const char* fmt, ...) {
    // 长时间运行不要让 trace 无限增长：超过 512KB 轮转一次。
    static int s_writes = 0;
    if ((++s_writes & 0x3f) == 0) {
        struct stat st;
        if (stat("/data/local/tmp/hook_trace.log", &st) == 0 &&
            st.st_size > 512 * 1024) {
            rename("/data/local/tmp/hook_trace.log",
                   "/data/local/tmp/hook_trace.old.log");
        }
    }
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
static pthread_mutex_t g_client_mutex = PTHREAD_MUTEX_INITIALIZER;
static int g_clients[8];
static int g_client_count = 0;
/** 监听 fd。fork 出来的子进程会继承它，必须在子进程里关闭，否则父进程退出后
 *  @evcam_evs 仍被占用，新引擎 bind 会 EADDRINUSE。 */
static int g_server_fd = -1;
static void close_server_in_child() {
    if (g_server_fd >= 0) {
        close(g_server_fd);
        g_server_fd = -1;
    }
}

// ---------- pending frame (single slot, newest wins) ----------
static pthread_mutex_t g_queue_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_queue_cv = PTHREAD_COND_INITIALIZER;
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
    uint8_t* data;
};
static PendingFrame g_queue[8];
static int g_q_head = 0;
static int g_q_count = 0;
static bool g_stop_sender = false;

// ---------- raw 帧队列：引擎线程只做 dup + 入队，重活交给 worker ----------
// 原实现直接在 evsengine 的 deliverFrame 线程里 mmap + 20ms 休眠 + 8MB 比对，
// 每 100ms 阻塞原生管线约 30ms。挂倒挡时引擎要做 rvc 管线切换，这段阻塞会
// 放大成超时/卡死。现在引擎线程只 dup 一个 fd（微秒级），worker 再做稳定帧
// 判断和切片，原生线程不再被录像逻辑拖住。
struct RawFrame {
    int fd;
    int camera;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t stride;
    int64_t timestamp_ns;
};
static const int RAW_QUEUE_SIZE = 4;
static RawFrame g_raw[RAW_QUEUE_SIZE];
static int g_raw_head = 0;
static int g_raw_count = 0;
static bool g_stop_capture = false;
static pthread_mutex_t g_raw_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_raw_cv = PTHREAD_COND_INITIALIZER;
static const char* PAUSE_FILE = "/data/local/tmp/evcam_hook_pause";

static void raw_enqueue(const RawFrame& frame) {
    pthread_mutex_lock(&g_raw_mutex);
    if (g_raw_count >= RAW_QUEUE_SIZE) {
        // 队列满：丢最旧一帧，保证延迟有界；worker 处理不过来时只丢帧不阻塞。
        close(g_raw[g_raw_head].fd);
        g_raw_head = (g_raw_head + 1) % RAW_QUEUE_SIZE;
        g_raw_count--;
    }
    int tail = (g_raw_head + g_raw_count) % RAW_QUEUE_SIZE;
    g_raw[tail] = frame;
    g_raw_count++;
    pthread_mutex_unlock(&g_raw_mutex);
    pthread_cond_signal(&g_raw_cv);
}

static void* capture_thread(void*);
static void install_svm_deinit_hook();

// ---------- per camera throttle / counters ----------
static pthread_mutex_t g_camera_lock = PTHREAD_MUTEX_INITIALIZER;
static void* g_camera_self[8] = {nullptr};
static int g_camera_count = 0;

static const uint32_t FRAME_MAGIC = 0x45564331;
static const uint32_t FLAG_MMAP_FAILED = 1;

static const size_t MAX_FRAME_BYTES = 32u * 1024u * 1024u;

// ION 横幅（Android 9 VX11-A5 实测）：5120x800、YUYV 2B/px，四路各占 1280 宽。
// 注：BufferDesc 的 height 字段报 720 是假的，真实 buffer 大小 fdsize=8192000
//      = 5120*800*2，以 fdsize 为准。
// BufferDesc 布局 = width(0x00) height(0x04) stride(0x08) pixelSize(0x0c)
//      format(0x10) usage(0x14) bufferId(0x18) memHandle(0x20)。
static const uint32_t BANNER_W = 5120;
static const uint32_t BANNER_H = 800;
static const uint32_t CAM_W = 1280;
static const uint32_t YUYV_FOURCC = 0x56595559;  // App 端 formatName=YUYV

static int64_t now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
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

static void remove_client_locked(int fd) {
    for (int i = 0; i < g_client_count; i++) {
        if (g_clients[i] == fd) {
            close(fd);
            g_clients[i] = g_clients[g_client_count - 1];
            g_client_count--;
            LOGI("client closed fd=%d", fd);
            return;
        }
    }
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

static void enqueue(PendingFrame* frame) {
    pthread_mutex_lock(&g_queue_mutex);
    if (g_q_count >= 8) {
        // 队列满：丢最旧一帧，保证延迟有界（编码端跟不上时丢帧）。
        free(g_queue[g_q_head].data);
        g_queue[g_q_head].data = nullptr;
        g_q_head = (g_q_head + 1) & 7;
        g_q_count--;
    }
    int tail = (g_q_head + g_q_count) & 7;
    g_queue[tail] = *frame;
    frame->data = nullptr;
    g_q_count++;
    pthread_mutex_unlock(&g_queue_mutex);
    pthread_cond_signal(&g_queue_cv);
}

static void* queue_sender_thread(void*) {
    while (true) {
        PendingFrame frame;
        frame.data = nullptr;
        pthread_mutex_lock(&g_queue_mutex);
        while (g_q_count == 0 && !g_stop_sender) {
            pthread_cond_wait(&g_queue_cv, &g_queue_mutex);
        }
        if (g_stop_sender) {
            pthread_mutex_unlock(&g_queue_mutex);
            break;
        }
        frame = g_queue[g_q_head];
        g_queue[g_q_head].data = nullptr;
        g_q_head = (g_q_head + 1) & 7;
        g_q_count--;
        pthread_mutex_unlock(&g_queue_mutex);

        if (frame.data == nullptr || frame.header.size == 0 ||
            (frame.header.format == YUYV_FOURCC &&
             (uint64_t)frame.header.stride * frame.header.height > frame.header.size)) {
            free(frame.data);
            continue;
        }

        pthread_mutex_lock(&g_client_mutex);
        for (int i = 0; i < g_client_count; ) {
            int fd = g_clients[i];
            bool ok = send_all(fd, &frame.header, sizeof(frame.header));
            if (ok && frame.header.size > 0 && frame.data != nullptr) {
                ok = send_all(fd, frame.data, frame.header.size);
            }
            if (ok) {
                i++;
            } else {
                remove_client_locked(fd);
            }
        }
        pthread_mutex_unlock(&g_client_mutex);
        if (frame.data != nullptr) free(frame.data);
    }
    return nullptr;
}

static void* server_thread(void*) {
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        LOGI("socket failed errno=%d", errno);
        return nullptr;
    }
    g_server_fd = server;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    const char* name = "evcam_evs";
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, strlen(name));
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name);

    // 旧引擎/子进程可能还占着抽象名字。最多重试 3 秒，等 Java 侧的 kill 循环生效。
    int bind_tries = 0;
    while (bind(server, (struct sockaddr*)&addr, len) != 0) {
        if (errno == EADDRINUSE && bind_tries++ < 30) {
            LOGI("bind @%s EADDRINUSE, retry %d", name, bind_tries);
            usleep(100000);
            continue;
        }
        LOGI("bind @%s failed errno=%d", name, errno);
        close(server);
        g_server_fd = -1;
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

        pthread_mutex_lock(&g_client_mutex);
        if (g_client_count < 8) {
            g_clients[g_client_count++] = client;
        } else {
            close(client);   // 客户端过多，拒绝新连接
            client = -1;
        }
        pthread_mutex_unlock(&g_client_mutex);
        if (client >= 0) {
            LOGI("EVS client connected fd=%d clients=%d", client, g_client_count);
        }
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
                            size_t banner_rows, int64_t timestamp_ns) {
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
    frame.header.timestamp_ns = (uint64_t)timestamp_ns;
    frame.data = (uint8_t*)malloc((size_t)CAM_W * 2 * BANNER_H);
    if (frame.data == nullptr) return;
    uint8_t* dst = frame.data;
    for (size_t y = 0; y < rows; y++) {
        const uint8_t* src =
            banner + (y * BANNER_W + cam_id * CAM_W) * 2;
        memcpy(dst + y * CAM_W * 2, src, (size_t)CAM_W * 2);
    }
    enqueue(&frame);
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

static void send_banner_frames_stable(void* base, size_t fdsize, int buf_fd,
                                      int64_t timestamp_ns) {
    size_t banner_rows = fdsize / ((size_t)BANNER_W * 2);
    if (banner_rows == 0) return;
    if (banner_rows > BANNER_H) banner_rows = BANNER_H;
    const uint8_t* p = static_cast<const uint8_t*>(base);
    size_t banner_bytes = banner_rows * BANNER_W * 2;

    static uint8_t* copyA = nullptr;
    static size_t copyA_cap = 0;
    if (copyA_cap < banner_bytes) {
        free(copyA);
        copyA = (uint8_t*)malloc(banner_bytes);
        copyA_cap = banner_bytes;
    }
    memcpy(copyA, p, banner_bytes);

    // 睡 20ms 后重新失效缓存读一次全量比对：0 差异说明拷贝窗口
    // 内 buffer 没被覆写且缓存也一致（真正稳定帧）。
    usleep(20000);
    struct dma_buf_sync ds;
    memset(&ds, 0, sizeof(ds));
    ds.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START;
    ioctl(buf_fd, DMA_BUF_IOCTL_SYNC, &ds);
    bool stable = memcmp(copyA, p, banner_bytes) == 0;
    ds.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END;
    ioctl(buf_fd, DMA_BUF_IOCTL_SYNC, &ds);

    if (!stable) {
        // A 的相位不佳：再全量拷一份 B 直接发送（相位不同，撕裂概率大减）。
        memcpy(copyA, p, banner_bytes);
    }
    for (uint32_t cam = 0; cam < 4; cam++) {
        enqueue_quarter(cam, copyA, banner_rows, timestamp_ns);
    }
    if (!stable) flog("banner unstable, sent copy B");
}

// 非横幅回退：按 desc 字段发单帧。
static void send_single_frame(int camera, const void* base, size_t size,
                              uint32_t w, uint32_t h, uint32_t fmt,
                              uint32_t stride, int64_t timestamp_ns) {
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
    frame.header.timestamp_ns = (uint64_t)timestamp_ns;
    frame.data = (uint8_t*)malloc(size);
    memcpy(frame.data, base, size);
    enqueue(&frame);
}

// 采集 worker：稳定帧判断、四路切片、入发送队列都在这里做。
// 引擎线程只负责 dup + 入队，不再被 20ms 比对和 16MB 拷贝阻塞。
static void* capture_thread(void*) {
    while (true) {
        RawFrame rf;
        pthread_mutex_lock(&g_raw_mutex);
        while (g_raw_count == 0 && !g_stop_capture) {
            pthread_cond_wait(&g_raw_cv, &g_raw_mutex);
        }
        if (g_stop_capture) {
            pthread_mutex_unlock(&g_raw_mutex);
            break;
        }
        rf = g_raw[g_raw_head];
        g_raw_head = (g_raw_head + 1) % RAW_QUEUE_SIZE;
        g_raw_count--;
        pthread_mutex_unlock(&g_raw_mutex);

        // 已经拿到真实帧，说明 vendor SDK/AVM 管线初始化完成。
        // 此时才装 svm 重复 init 保护，第一次拦截到的 init 一定是 re-init。
        install_svm_deinit_hook();

        // 倒挡/360 切换期间由 App 放一个暂停标记：只停镜像采集，
        // 不碰 evsengine，原生 360 仍独占管线，避免反复倒挡时争抢。
        if (access(PAUSE_FILE, F_OK) == 0) {
            close(rf.fd);
            continue;
        }

        size_t fdsize = (size_t)lseek(rf.fd, 0, SEEK_END);
        lseek(rf.fd, 0, SEEK_SET);
        if (fdsize == 0 || fdsize > MAX_FRAME_BYTES) {
            fdsize = (size_t)rf.stride * (size_t)rf.height;
        }
        if (fdsize == 0 || fdsize > MAX_FRAME_BYTES) {
            close(rf.fd);
            continue;
        }

        bool banner = fdsize >= BANNER_W * BANNER_H * 2;
        void* base = mmap(nullptr, fdsize, PROT_READ, MAP_SHARED, rf.fd, 0);
        if (base == MAP_FAILED) {
            close(rf.fd);
            continue;
        }

        if (banner) {
            struct dma_buf_sync ds;
            memset(&ds, 0, sizeof(ds));
            ds.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START;
            if (ioctl(rf.fd, DMA_BUF_IOCTL_SYNC, &ds) != 0) {
                static bool warned = false;
                if (!warned) {
                    flog("dmabuf sync READ|START failed errno=%d", errno);
                    warned = true;
                }
            }
            send_banner_frames_stable(base, fdsize, rf.fd, rf.timestamp_ns);
            ds.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END;
            ioctl(rf.fd, DMA_BUF_IOCTL_SYNC, &ds);
        } else {
            send_single_frame(rf.camera, base, fdsize, rf.width, rf.height,
                              rf.format, rf.stride, rf.timestamp_ns);
        }
        munmap(base, fdsize);
        close(rf.fd);
    }
    return nullptr;
}

// hidl_handle::operator= 替身。deliverFrame 调用时 x1 = desc + 0x20。
static void install_svm_deinit_hook();
static void* hook_hidl_assign(void* self, const void* other) {
    if (other != nullptr) g_wrap_calls++;
    if (g_wrap_calls <= 20) {
        flog("assign in self=%p other=%p calls=%lld", self, other,
             (long long)g_wrap_calls);
    }

    const uint8_t* desc = (const uint8_t*)other - 0x20;
    uint8_t head[0x28];
    bool ok = (other != nullptr &&
               safe_read(desc, head, sizeof(head)));
    uint32_t w = 0, h = 0, fmt = 0, usage = 0, stride = 0;
    uint32_t pixel_size = 0, buffer_id = 0;
    const void* handle = nullptr;
    if (ok) {
        // Android 9 vendor BufferDesc（实机反汇编确认 memHandle 在 0x20）：
        //   0x00 width / 0x04 height / 0x08 stride / 0x0c pixelSize
        //   0x10 format / 0x14 usage / 0x18 bufferId / 0x20 memHandle
        // 注意：与 Android 11 的字段顺序不同，不能复用 A11 偏移。
        memcpy(&w, head + 0x00, 4);
        memcpy(&h, head + 0x04, 4);
        memcpy(&stride, head + 0x08, 4);
        memcpy(&pixel_size, head + 0x0c, 4);
        memcpy(&fmt, head + 0x10, 4);
        memcpy(&usage, head + 0x14, 4);
        memcpy(&buffer_id, head + 0x18, 4);
        memcpy(&handle, head + 0x20, 8);
    }

    bool sane = ok && (w > 0 && w <= 8192) && (h > 0 && h <= 8192) &&
                (stride > 0 && stride <= 32768) && (fmt != 0);

    // 前 12 个调用打一次完整 header + handle dump，帮助确定布局
    static int dumped_headers = 0;
    if (ok && dumped_headers < 12) {
        dumped_headers++;
        flog("desc[%d] self=%p other=%p:", dumped_headers, self, other);
        flog("  hdr: w=%u h=%u stride=%u pixel=%u fmt=%u usage=%u id=%u",
             w, h, stride, pixel_size, fmt, usage, buffer_id);
        int nh_head[3] = {0};
        int dbg_fd = -1;
        if (handle != nullptr && safe_read(handle, nh_head, sizeof(nh_head))) {
            flog("  handle: v=%d nfds=%d nints=%d",
                 nh_head[0], nh_head[1], nh_head[2]);
            if (nh_head[1] == 1) {
                int fdv = 0;
                if (safe_read((const uint8_t*)handle + sizeof(nh_head),
                              &fdv, sizeof(fdv))) {
                    dbg_fd = fdv;
                }
            }
        } else {
            flog("  handle unreadable");
        }
        if (dbg_fd > 0) {
            void* m = mmap(nullptr, 4096, PROT_READ, MAP_SHARED, dbg_fd, 0);
            if (m != MAP_FAILED) {
                flog("  buf@fd=%d first 32 bytes:", dbg_fd);
                uint8_t* b = (uint8_t*)m;
                flog("   %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x",
                     b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8],
                     b[9], b[10], b[11], b[12], b[13], b[14], b[15]);
                munmap(m, 4096);
            } else {
                flog("  buf@fd=%d mmap failed errno=%d", dbg_fd, errno);
            }
        }
    }

    if (!sane) {
        if (g_real_assign) return g_real_assign(self, other);
        return self;
    }

    // 先完成原生赋值：录像 hook 绝不能挡在 evsengine 的帧线程前面。
    // 后面的 dup + 入队都是微秒级操作，真正的拷贝/比对在 capture_thread。
    void* ret = g_real_assign ? g_real_assign(self, other) : self;

    int camera = camera_index_for(self);
    int64_t now = now_ms();
    if (g_wrap_calls < 10) {
        LOGI("assign cam=%d calls=%lld w=%u h=%u stride=%u fmt=%u usage=%u",
             camera, (long long)g_wrap_calls, w, h, stride, fmt, usage);
    }

    // 一帧 5120x800 横幅里已经包含全部 4 路，所以对“横幅捕获”做全局限频即可：
    //   - 每路帧率 = EVCAM_HOOK_FPS（默认 10，与 App 编码目标一致）
    //   - 不再依赖 camera_index_for(self)：self 是 CameraDevice 的环形槽 handle，
    //     同一路会落到不同槽，按 self 限频会失效
    //   - deliverFrame / updateFrame 共用同一个 GOT 槽，全局限频天然去掉重复入队
    // 用 next_due 累加而不是 last=now：源帧约 40ms 一帧，若按 last+100ms 判定，
    // 实际会落到 120ms（8.3fps）。next_due 累加可保证长期平均 10fps。
    static int64_t s_next_capture_ms = 0;
    static int64_t s_capture_interval_ms = -1;
    if (s_capture_interval_ms < 0) {
        int fps = 10;
        const char* fps_env = getenv("EVCAM_HOOK_FPS");
        if (fps_env != nullptr) {
            int v = atoi(fps_env);
            if (v >= 1 && v <= 30) fps = v;
        }
        s_capture_interval_ms = 1000 / fps;
        flog("capture interval=%lldms (fps=%d)", (long long)s_capture_interval_ms,
             fps);
    }
    if (s_next_capture_ms == 0) {
        s_next_capture_ms = now;
    }
    if (now < s_next_capture_ms) {
        return ret;
    }
    // 用计划时间作为帧时间戳：App 按 100ms 槽位量化 PTS，时间戳均匀才能稳定 10fps。
    int64_t capture_ms = s_next_capture_ms;
    s_next_capture_ms += s_capture_interval_ms;
    if (s_next_capture_ms <= now) {
        // 落后超过一个周期（例如注入后停顿），重新对齐，避免追帧风暴。
        s_next_capture_ms = now + s_capture_interval_ms;
    }

    int fd = -1;
    int num_fds = 0;
    int num_ints = 0;
    if (handle != nullptr) {
        int nh_head[3] = {0};
        if (safe_read(handle, nh_head, sizeof(nh_head))) {
            num_fds = nh_head[1];
            num_ints = nh_head[2];
            if (num_fds == 1) {
                int fdv = 0;
                if (safe_read((const uint8_t*)handle + sizeof(nh_head),
                              &fdv, sizeof(fdv))) {
                    fd = fdv;
                }
            }
        }
    }

    if (fd >= 0) {
        // dup 一份 fd 交给 worker，原生 HAL 随后关闭原 fd 也不影响采集。
        int dupfd = dup(fd);
        if (dupfd >= 0) {
            RawFrame rf;
            rf.fd = dupfd;
            rf.camera = camera;
            rf.width = w;
            rf.height = h;
            rf.format = fmt;
            rf.stride = stride;
            rf.timestamp_ns = capture_ms * 1000000LL;
            raw_enqueue(rf);
        }
    } else if (g_wrap_calls < 10) {
        LOGI("assign cam=%d numFds=%d numInts=%d (no fd)", camera, num_fds,
             num_ints);
    }

    return ret;
}

// ---------- 进程判定 ----------
static char g_exe_path[256] = {0};

static bool is_engine_process() {
    ssize_t n = readlink("/proc/self/exe", g_exe_path, sizeof(g_exe_path) - 1);
    if (n <= 0) return false;
    g_exe_path[n] = '\0';
    return strstr(g_exe_path, "evsengine") != nullptr ||
           strstr(g_exe_path, "evsrenderengine") != nullptr;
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
static volatile int g_svm_last_mode = -1;
static bool g_svm_hook_installed = false;

static int svm3p_init_shim(int mode) {
    int n = __sync_add_and_fetch(&g_svm_init_calls, 1);
    if (n == 1) {
        // hook 是在引擎第一帧之后才装上的，此时 vendor SDK 已经 init 过。
        // 第一次被我们拦到的 init 实际上是“重复 init”，必须先 deinit，
        // 否则 vendor 会直接 abort（表现为反复倒挡后 360 卡死）。
        if (g_real_svm_deinit != nullptr) {
            flog("svm first hooked init mode=%d, deinit stale state", mode);
            g_real_svm_deinit();
        }
    } else if (mode == g_svm_last_mode) {
        // 同一模式重复 init：VHAL 状态刷新（车门/挡位）会反复触发。
        // 之前每次都 deinit+init，反复倒挡时等于反复拆装 AVM 管线，
        // 原生 360 很容易卡死。同模式直接幂等返回，保留现有管线。
        flog("svm re-init n=%d mode=%d same, skip", n, mode);
        return 0;
    } else if (g_real_svm_deinit != nullptr) {
        // 模式真正变化（如 avm <-> rvc）才按 vendor 约定先 deinit。
        flog("svm re-init n=%d mode=%d->%d, deinit first",
             n, g_svm_last_mode, mode);
        g_real_svm_deinit();
    }
    g_svm_last_mode = mode;
    return g_real_svm_init(mode);
}

static void install_svm_deinit_hook() {
    if (g_svm_hook_installed) return;
    // 失败重试要限流：这里跑在引擎帧线程上，pointer scan 不能每帧做。
    static int64_t last_try_ms = 0;
    int64_t now = now_ms();
    if (last_try_ms != 0 && now - last_try_ms < 2000) return;
    last_try_ms = now;

    void* pInit = dlsym(RTLD_DEFAULT, "svm_3rdparty_init");
    void* pDeinit = dlsym(RTLD_DEFAULT, "svm_3rdparty_deinit");
    if (pInit == nullptr || pDeinit == nullptr) {
        // 库可能还没加载完；不要锁死 installed，2 秒后再试。
        static int miss_logs = 0;
        if (miss_logs++ < 3) {
            flog("svm hook dlsym pending init=%p deinit=%p", pInit, pDeinit);
        }
        return;
    }
    g_real_svm_init = (int (*)(int))pInit;
    g_real_svm_deinit = (void (*)(void))pDeinit;

    // 调用方可能不只在 libvc_avm.so：把 AVM/SurroundView/引擎自身
    // 所有指向 svm_3rdparty_init 的 GOT 槽都换掉，避免漏掉某个入口
    // 在倒挡时再次触发 vendor 的重复 init abort。
    const char* libs[] = {
        "libvc_avm.so",
        "libSurroundView",
        "libavm",
        "evsengine",
    };
    int hits = 0;
    for (const char* lib : libs) {
        hits += patch_lib_got_slots(lib, pInit,
                                    (const void*)&svm3p_init_shim,
                                    "svm-init");
    }
    if (hits == 0) {
        static int retry_logs = 0;
        if (retry_logs++ < 3) flog("svm hook no caller slot yet");
        return;
    }
    g_svm_hook_installed = true;
    LOGI("svm init hook installed hits=%d", hits);
    flog("svm hook installed hits=%d", hits);
}

// 在引擎全部可读段里找指向 g_real_assign 的槽。理论上注册表仅 1 个：
// 就是该函数的 GOT/JUMP_SLOT 槽（重定位后的值 == dlsym 地址）。
static int patch_engine_got_slots(void* hook_addr) {
    int hits = patch_lib_got_slots(g_exe_path, (const void*)g_real_assign,
                                   hook_addr, "hidl-assign-exe");
    // Android 9：调用 hidl_handle::operator= 的是 libevs_service.so 里的
    // CameraDeviceClient::updateFrame，不在引擎可执行文件里，单独再 patch 一次。
    hits += patch_lib_got_slots("libevs_service.so",
                                (const void*)g_real_assign,
                                hook_addr, "hidl-assign-service");
    return hits;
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
        LOGI("not evsengine/evsrenderengine, skip hook");
        return;
    }
    flog("init hook pid=%d", getpid());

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

    // 子进程不继承监听 socket，避免父进程退出后 @evcam_evs 仍被占用。
    pthread_atfork(nullptr, nullptr, close_server_in_child);

    pthread_t server;
    if (pthread_create(&server, nullptr, server_thread, nullptr) == 0) {
        pthread_detach(server);
    }
    pthread_t sender;
    if (pthread_create(&sender, nullptr, queue_sender_thread, nullptr) == 0) {
        pthread_detach(sender);
    }
    pthread_t capture;
    if (pthread_create(&capture, nullptr, capture_thread, nullptr) == 0) {
        pthread_detach(capture);
    }
}
