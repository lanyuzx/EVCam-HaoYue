// mock_evsource.c — 台架 mock 帧源（调研方案 W2，纯新增文件）
//
// 目的：不依赖 EVS HAL / 真车，在 Android 模拟器上向 EVCam 提供与
// evs_camera_daemon / avm_evs_hook 完全相同协议的合成四路帧，用于验证
// App 侧状态机（AVM 暂停/恢复、切源、分段、断连重连）。
//
// 协议（与 evs_camera_daemon.cpp / avm_evs_hook.cpp 逐字节一致）：
//   - 抽象 unix socket（默认 @evcam_evs；--socket 可改，如 evcam_evs_hook）
//   - payload 模式：每帧 4 路，各 40 字节小端头 + 1280x800 YUYV（2,048,000 B）
//   - shm 模式：客户端连上后发 "EVS2"（且本进程启用 --shm），
//     服务端把整条 5120x800 横幅写入共享内存，socket 只发 40 字节 shm 头
//     （magic=0x45564332, camera_id=-1, size=8,192,000, flags=slot 0..3）
//
// 可测试性开关：
//   --delay-first-ms N   首帧前人为延迟（测 hook 首帧宽限边界，如 3900/4100）
//   --max-frames N       发满 N 帧后停发但保持连接（测断流判定/重试）
//   --skip-banner N      跳过第 N 帧一次（测帧号跳变）
//
// 用法：
//   mock_evsource --fps 10
//   mock_evsource --socket evcam_evs_hook \
//       --shm /sdcard/Android/data/com.kooo.evcam/files/evcam_hook_shm
//   mock_evsource --fps 30                      # 压帧池（T05）
//
// 不碰任何现有运行时代码；构建见 build_mock_evsource.sh。

#include <android/log.h>

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <pthread.h>
#include <sys/time.h>

#define LOG_TAG "MockEvSource"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ==================== 协议常量（与 daemon/hook 一致） ====================

static const uint32_t MAGIC = 0x45564331u;           // payload 帧
static const uint32_t FRAME_MAGIC_SHM = 0x45564332u; // shm 帧
static const uint32_t SHM_MAGIC = 0x45565332u;       // 共享内存控制头
static const uint32_t YUYV = 0x56595559u;

static const uint32_t CAM_W = 1280;
static const uint32_t CAM_H = 800;
static const uint32_t BANNER_W = 5120;   // 4 x 1280
static const uint32_t BANNER_H = 800;
static const size_t BANNER_BYTES = (size_t)BANNER_W * BANNER_H * 2; // 8,192,000
static const size_t CAM_BYTES = (size_t)CAM_W * CAM_H * 2;           // 2,048,000
static const size_t SHM_CONTROL_BYTES = 4096;
static const int SHM_SLOTS = 4;

struct __attribute__((packed)) WireHeader {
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
_Static_assert(sizeof(struct WireHeader) == 40, "header must be 40 bytes");

// ==================== 运行参数 ====================

static volatile sig_atomic_t gRunning = 1;
static const char* gSocketName = "evcam_evs";
static int gFps = 10;
static const char* gShmPath = NULL;
static long gDelayFirstMs = 0;
static long gMaxFrames = 0;    // 0 = 不限
static long gSkipBanner = -1;  // 跳过这一帧（一次）
static const char* gReplayDir = NULL; // 真实帧目录（*.raw / *.bin）
static uint8_t** gReplayFrames = NULL;
static int gReplayCount = 0;
static long gJitterMs = 0;
static long gDropEvery = 0;

static int gShmFd = -1;
static int gListenFd = -1;

#define MAX_CLIENTS 8
struct Client {
    int fd;      // -1 = 空槽
    int use_shm; // 该客户端是否走共享内存
};
static struct Client gClients[MAX_CLIENTS];
static pthread_mutex_t gClientsMu = PTHREAD_MUTEX_INITIALIZER;

static uint8_t* gBanner = NULL; // BANNER_BYTES
static uint8_t* gLanes[4];      // 各 CAM_BYTES

// ==================== 基础工具 ====================

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void sleep_until(uint64_t target_ns) {
    for (;;) {
        uint64_t now = now_ns();
        if (now >= target_ns) return;
        uint64_t diff = target_ns - now;
        struct timespec ts;
        ts.tv_sec = (time_t)(diff / 1000000000ULL);
        ts.tv_nsec = (long)(diff % 1000000000ULL);
        nanosleep(&ts, NULL);
        if (!gRunning) return;
    }
}

static bool send_all(int fd, const void* data, size_t len) {
    const uint8_t* p = (const uint8_t*)data;
    size_t left = len;
    while (left > 0) {
        ssize_t n = send(fd, p, left, MSG_NOSIGNAL);
        if (n > 0) {
            p += (size_t)n;
            left -= (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return false;
        }
    }
    return true;
}

// ==================== 合成帧 ====================

// 每条横幅：横向渐变（随帧号移动）+ 每路独立 U/V 色调，四路肉眼可分。
// 顶部 8 行画帧号二进制条，方便从预览截图直接读帧号。
static void fill_banner(uint8_t* buf, uint32_t frame) {
    for (uint32_t y = 0; y < BANNER_H; y++) {
        uint8_t* row = buf + (size_t)y * BANNER_W * 2;
        for (uint32_t px = 0; px < BANNER_W; px += 2) {
            uint32_t lane = px / CAM_W;
            uint8_t y0 = (uint8_t)((px * 255u / (BANNER_W - 1)) + frame * 4u + (y >> 5));
            uint8_t u = (uint8_t)(64u + lane * 40u);
            uint8_t v = (uint8_t)(96u + lane * 40u);
            if (y < 8) {
                // 帧号条：低 16 位逐位画在第 y 行，位=1 亮 255。
                uint32_t bit = (y * 2u) + (px % 2u);
                uint8_t mark = (bit < 16 && (frame >> bit) & 1u) ? 255u : 32u;
                row[px * 2 + 0] = mark;
                row[px * 2 + 2] = mark;
                row[px * 2 + 1] = 128u;
                row[px * 2 + 3] = 128u;
            } else {
                row[px * 2 + 0] = y0;
                row[px * 2 + 1] = u;
                row[px * 2 + 2] = y0;
                row[px * 2 + 3] = v;
            }
        }
    }
}

static int cmp_name(const void* a, const void* b) {
    return strcmp(*(const char* const*)a, *(const char* const*)b);
}

// 读取真实帧目录：按文件名排序，每个文件取前 BANNER_BYTES。
// 目录里的帧由 evs_frame_capture/evs_client_probe 产生，允许 *.raw / *.bin。
static bool load_replay_dir(const char* dir) {
    DIR* d = opendir(dir);
    if (d == NULL) {
        LOGE("replay opendir failed dir=%s errno=%d", dir, errno);
        return false;
    }
    char* names[256];
    int n = 0;
    struct dirent* e;
    while ((e = readdir(d)) != NULL && n < 256) {
        const char* name = e->d_name;
        size_t len = strlen(name);
        if (len < 5) continue;
        if (strcmp(name + len - 4, ".raw") != 0 && strcmp(name + len - 4, ".bin") != 0) continue;
        names[n] = strdup(name);
        if (names[n] != NULL) n++;
    }
    closedir(d);
    if (n == 0) {
        LOGE("replay dir has no .raw/.bin frames: %s", dir);
        return false;
    }
    qsort(names, n, sizeof(char*), cmp_name);
    gReplayFrames = calloc((size_t)n, sizeof(uint8_t*));
    if (gReplayFrames == NULL) {
        LOGE("replay alloc frames failed");
        return false;
    }
    int loaded = 0;
    for (int i = 0; i < n; i++) {
        char path[PATH_MAX];
        snprintf(path, sizeof(path), "%s/%s", dir, names[i]);
        int fd = open(path, O_RDONLY);
        if (fd < 0) {
            LOGE("replay open failed path=%s errno=%d", path, errno);
            free(names[i]);
            continue;
        }
        uint8_t* buf = malloc(BANNER_BYTES);
        if (buf == NULL) {
            close(fd);
            free(names[i]);
            continue;
        }
        size_t got = 0;
        while (got < BANNER_BYTES) {
            ssize_t r = read(fd, buf + got, BANNER_BYTES - got);
            if (r <= 0) break;
            got += (size_t)r;
        }
        close(fd);
        if (got < BANNER_BYTES) {
            LOGE("replay frame too short: %s got=%zu need=%zu", path, got, BANNER_BYTES);
            free(buf);
            free(names[i]);
            continue;
        }
        gReplayFrames[loaded++] = buf;
        free(names[i]);
    }
    gReplayCount = loaded;
    LOGI("replay loaded dir=%s frames=%d", dir, gReplayCount);
    return gReplayCount > 0;
}

static void free_replay_frames(void) {
    if (gReplayFrames == NULL) return;
    for (int i = 0; i < gReplayCount; i++) free(gReplayFrames[i]);
    free(gReplayFrames);
    gReplayFrames = NULL;
    gReplayCount = 0;
}


// 与 daemon enqueue_slices 相同的切片寻址：假定行距 10240。
// 注意：这也是审计 S-07 的复刻对象——三套实现都不读真实 stride。
static void slice_lanes(void) {
    for (uint32_t cam = 0; cam < 4; cam++) {
        uint8_t* dst = gLanes[cam];
        for (uint32_t y = 0; y < CAM_H; y++) {
            const uint8_t* src = gBanner + ((size_t)y * BANNER_W + cam * CAM_W) * 2;
            memcpy(dst + (size_t)y * CAM_W * 2, src, CAM_W * 2);
        }
    }
}

// ==================== 共享内存 ====================

static int init_shm(const char* path) {
    unlink(path); // 控制头必须由本进程重写，避免读到上一次的旧头
    int fd = open(path, O_CREAT | O_RDWR | O_TRUNC, 0644);
    if (fd < 0) {
        LOGE("open shm failed path=%s errno=%d", path, errno);
        return -1;
    }
    if (ftruncate(fd, (off_t)(SHM_CONTROL_BYTES + (size_t)SHM_SLOTS * BANNER_BYTES)) != 0) {
        LOGE("ftruncate shm failed errno=%d", errno);
        close(fd);
        return -1;
    }
    uint32_t ctl[4] = {SHM_MAGIC, 1u, (uint32_t)SHM_SLOTS, (uint32_t)BANNER_BYTES};
    if (pwrite(fd, ctl, sizeof(ctl), 0) != (ssize_t)sizeof(ctl)) {
        LOGE("write shm control failed errno=%d", errno);
        close(fd);
        return -1;
    }
    LOGI("shm ready path=%s size=%zu", path,
         SHM_CONTROL_BYTES + (size_t)SHM_SLOTS * BANNER_BYTES);
    return fd;
}

static bool write_banner_to_slot(int fd, int slot) {
    off_t off = (off_t)SHM_CONTROL_BYTES + (off_t)slot * (off_t)BANNER_BYTES;
    ssize_t n = pwrite(fd, gBanner, BANNER_BYTES, off);
    return n == (ssize_t)BANNER_BYTES;
}

// ==================== 接受连接（握手与 hook 一致） ====================

static void* accept_thread(void* unused) {
    (void)unused;
    while (gRunning) {
        int c = accept(gListenFd, NULL, NULL);
        if (c < 0) {
            if (errno == EINTR) continue;
            if (!gRunning) break;
            usleep(50000);
            continue;
        }
        // 发送超时与 daemon 相同（200ms），慢客户端只丢帧不拖死发送线程。
        struct timeval tv = {0, 200000};
        setsockopt(c, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

        // 握手：支持共享内存的客户端先发 "EVS2"；否则 payload 协议。
        // App 侧的 isSocketAvailable() 探测是"连上立刻关"，recv 返回 0，
        // 这里直接关掉，不进客户端表。
        char hello[4] = {0};
        struct timeval rtv = {0, 200000};
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &rtv, sizeof(rtv));
        ssize_t n = recv(c, hello, 4, MSG_WAITALL);
        if (n == 0) {
            close(c);
            continue;
        }
        int use_shm = (n == 4 && memcmp(hello, "EVS2", 4) == 0 && gShmFd >= 0);

        pthread_mutex_lock(&gClientsMu);
        int slot = -1;
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (gClients[i].fd < 0) { slot = i; break; }
        }
        if (slot < 0) {
            close(c);
        } else {
            gClients[slot].fd = c;
            gClients[slot].use_shm = use_shm;
            LOGI("client connected fd=%d shm=%d", c, use_shm);
        }
        pthread_mutex_unlock(&gClientsMu);
    }
    return NULL;
}

// ==================== 发送线程 ====================

static void* sender_thread(void* unused) {
    (void)unused;
    uint64_t start = now_ns();
    long frame = 0;
    long sent = 0;
    int stopped_logged = 0;

    while (gRunning) {
        uint64_t target = start + (uint64_t)gDelayFirstMs * 1000000ULL;
        if (gFps > 0) {
            target += (uint64_t)frame * (1000000000ULL / (uint64_t)gFps);
        }
        sleep_until(target);
        if (!gRunning) break;

        if (gJitterMs > 0) {
            long j = gJitterMs > 0 ? (long)(rand() % (int)gJitterMs) : 0;
            if (j > 0) usleep((useconds_t)(j * 1000));
        }

        if (gSkipBanner == frame) {
            LOGI("skip banner %ld (frame jump test)", frame);
            frame++;
            continue;
        }
        if (gDropEvery > 0 && frame > 0 && frame % gDropEvery == 0) {
            LOGI("drop frame %ld (--drop-every %ld)", frame, gDropEvery);
            frame++;
            continue;
        }
        if (gMaxFrames > 0 && frame >= gMaxFrames) {
            if (!stopped_logged) {
                LOGI("max-frames reached (%ld), stop sending, keep sockets", frame);
                stopped_logged = 1;
            }
            usleep(200000);
            continue;
        }

        if (gReplayCount > 0) {
            memcpy(gBanner, gReplayFrames[frame % gReplayCount], BANNER_BYTES);
        } else {
            fill_banner(gBanner, (uint32_t)frame);
        }
        slice_lanes();
        uint64_t ts = now_ns();
        int shm_slot = (int)(frame % SHM_SLOTS);
        bool shm_ok = true;
        if (gShmFd >= 0) {
            shm_ok = write_banner_to_slot(gShmFd, shm_slot);
            if (!shm_ok) LOGE("shm write failed slot=%d errno=%d", shm_slot, errno);
        }

        // 拷贝一份客户端快照，发送不持锁；失败者发送后回收。
        struct Client snap[MAX_CLIENTS];
        int ncli = 0;
        pthread_mutex_lock(&gClientsMu);
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (gClients[i].fd >= 0) snap[ncli++] = gClients[i];
        }
        pthread_mutex_unlock(&gClientsMu);

        for (int i = 0; i < ncli; i++) {
            int fd = snap[i].fd;
            bool ok = true;
            if (snap[i].use_shm) {
                if (shm_ok) {
                    struct WireHeader h;
                    memset(&h, 0, sizeof(h));
                    h.magic = FRAME_MAGIC_SHM;
                    h.camera_id = 0xFFFFFFFFu; // -1：Java 端按 int 读
                    h.size = (uint32_t)BANNER_BYTES;
                    h.flags = (uint32_t)shm_slot;
                    h.timestamp_ns = ts;
                    ok = send_all(fd, &h, sizeof(h));
                } else {
                    ok = false;
                }
            } else {
                for (uint32_t cam = 0; cam < 4 && ok; cam++) {
                    struct WireHeader h;
                    memset(&h, 0, sizeof(h));
                    h.magic = MAGIC;
                    h.camera_id = cam;
                    h.width = CAM_W;
                    h.height = CAM_H;
                    h.format = YUYV;
                    h.stride = CAM_W * 2;
                    h.size = (uint32_t)CAM_BYTES;
                    h.flags = 0;
                    h.timestamp_ns = ts;
                    ok = send_all(fd, &h, sizeof(h))
                         && send_all(fd, gLanes[cam], CAM_BYTES);
                }
            }
            if (!ok) {
                // 客户端死了：关掉并出表。daemon 语义：写失败即断开。
                pthread_mutex_lock(&gClientsMu);
                for (int k = 0; k < MAX_CLIENTS; k++) {
                    if (gClients[k].fd == fd) {
                        close(fd);
                        gClients[k].fd = -1;
                        break;
                    }
                }
                pthread_mutex_unlock(&gClientsMu);
                LOGI("client gone fd=%d", fd);
            }
        }

        frame++;
        sent++;
        if (sent % 100 == 0) {
            int alive = 0;
            pthread_mutex_lock(&gClientsMu);
            for (int k = 0; k < MAX_CLIENTS; k++) {
                if (gClients[k].fd >= 0) alive++;
            }
            pthread_mutex_unlock(&gClientsMu);
            LOGI("sent=%ld frame=%ld clients=%d", sent, frame, alive);
        }
    }
    return NULL;
}

// ==================== 信号与清理 ====================

static void on_signal(int sig) {
    (void)sig;
    gRunning = 0;
}

static void usage(void) {
    fprintf(stderr,
        "usage: mock_evsource [options]\n"
        "  --socket NAME        abstract socket name (default evcam_evs)\n"
        "  --fps N              frames per second (default 10; 0 = unlimited)\n"
        "  --shm PATH           enable shared-memory mode at PATH\n"
        "  --delay-first-ms N   delay before first frame (default 0)\n"
        "  --max-frames N       stop sending after N banners (default 0 = inf)\n"
        "  --skip-banner N      skip banner N once (default off)\n"
        "  --replay DIR         replay real frames (*.raw/*.bin) from DIR\n"
        "  --jitter-ms N        random delay 0..N ms per frame\n"
        "  --drop-every N       drop every Nth frame\n");
}

int main(int argc, char** argv) {
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) {
            gSocketName = argv[++i];
        } else if (strcmp(argv[i], "--fps") == 0 && i + 1 < argc) {
            gFps = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--shm") == 0 && i + 1 < argc) {
            gShmPath = argv[++i];
        } else if (strcmp(argv[i], "--delay-first-ms") == 0 && i + 1 < argc) {
            gDelayFirstMs = atol(argv[++i]);
        } else if (strcmp(argv[i], "--max-frames") == 0 && i + 1 < argc) {
            gMaxFrames = atol(argv[++i]);
        } else if (strcmp(argv[i], "--skip-banner") == 0 && i + 1 < argc) {
            gSkipBanner = atol(argv[++i]);
        } else if (strcmp(argv[i], "--replay") == 0 && i + 1 < argc) {
            gReplayDir = argv[++i];
        } else if (strcmp(argv[i], "--jitter-ms") == 0 && i + 1 < argc) {
            gJitterMs = atol(argv[++i]);
        } else if (strcmp(argv[i], "--drop-every") == 0 && i + 1 < argc) {
            gDropEvery = atol(argv[++i]);
        } else if (strcmp(argv[i], "--help") == 0) {
            usage();
            return 0;
        } else {
            usage();
            return 1;
        }
    }
    if (gFps < 0) gFps = 0;

    // 台架便利：未显式 --replay 时，如果 /data/local/tmp/capture 存在就自动回放；
    // 也支持 EVCAM_REPLAY_DIR 覆盖。车机日常环境没有该目录时仍用合成帧。
    if (gReplayDir == NULL) {
        const char* envDir = getenv("EVCAM_REPLAY_DIR");
        if (envDir != NULL && envDir[0] != '\0') {
            gReplayDir = envDir;
        } else {
            struct stat st;
            if (stat("/data/local/tmp/capture", &st) == 0 && S_ISDIR(st.st_mode)) {
                gReplayDir = "/data/local/tmp/capture";
            }
        }
    }

    gBanner = malloc(BANNER_BYTES);
    for (int i = 0; i < 4; i++) gLanes[i] = malloc(CAM_BYTES);
    if (!gBanner || !gLanes[0] || !gLanes[1] || !gLanes[2] || !gLanes[3]) {
        LOGE("alloc failed");
        return 1;
    }

    srand((unsigned)time(NULL));
    if (gReplayDir != NULL) {
        if (!load_replay_dir(gReplayDir)) {
            LOGE("replay load failed, fallback to synthetic frames");
            gReplayDir = NULL;
        }
    }

    if (gShmPath != NULL) {
        gShmFd = init_shm(gShmPath);
        if (gShmFd < 0) {
            LOGE("shm init failed, continue in payload-only mode");
            gShmPath = NULL;
        }
    }

    // 抽象 socket 绑定：与 evs_camera_daemon.socket_server_thread 相同。
    gListenFd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (gListenFd < 0) {
        LOGE("socket failed errno=%d", errno);
        return 1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, gSocketName, strlen(gSocketName));
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(gSocketName));
    if (bind(gListenFd, (struct sockaddr*)&addr, len) != 0) {
        LOGE("bind @%s failed errno=%d", gSocketName, errno);
        return 1;
    }
    listen(gListenFd, 8);
    LOGI("mock source listening @%s fps=%d shm=%s delayMs=%ld maxFrames=%ld replay=%s frames=%d",
         gSocketName, gFps, gShmPath ? gShmPath : "(off)", gDelayFirstMs, gMaxFrames,
         gReplayDir ? gReplayDir : "(off)", gReplayCount);

    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);

    for (int i = 0; i < MAX_CLIENTS; i++) gClients[i].fd = -1;

    pthread_t acc, snd;
    pthread_create(&acc, NULL, accept_thread, NULL);
    pthread_create(&snd, NULL, sender_thread, NULL);

    while (gRunning) {
        usleep(100000);
    }

    // 唤醒阻塞在 accept 里的线程，然后回收。
    shutdown(gListenFd, SHUT_RDWR);
    close(gListenFd);
    pthread_join(acc, NULL);
    pthread_join(snd, NULL);

    pthread_mutex_lock(&gClientsMu);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (gClients[i].fd >= 0) close(gClients[i].fd);
    }
    pthread_mutex_unlock(&gClientsMu);

    if (gShmFd >= 0) {
        close(gShmFd);
        if (gShmPath) unlink(gShmPath);
    }
    free_replay_frames();
    LOGI("mock source exit");
    return 0;
}
