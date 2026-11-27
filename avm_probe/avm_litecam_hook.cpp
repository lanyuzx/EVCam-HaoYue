// LD_PRELOAD hook for ecarx_avm (23-model VF11-A2 / IHU518G).
//
// Intercepts Mtk::LiteCameraFrame::getImgBuffer() through the LiteCameraFrame
// vtable in liblitecamdev.so, slices the 5120x800 YUY2 banner into four
// 1280x800 lanes and streams them over abstract socket @evcam_avm using the
// same 40-byte wire protocol as EVCam's EVS daemon (@evcam_evs):
//
//   magic=0x45564331, camera_id, width, height, format, stride, size, flags,
//   timestamp_ns, then size bytes of YUYV.
//
// Camera mapping (2026-11-27: front->right, right->left, left->front;
// back unchanged). EVCam ids: cam0=back, cam1=right, cam2=left, cam3=front.
//   lane 0 -> cam 0 (back)
//   lane 1 -> cam 1 (right)   [old front]
//   lane 2 -> cam 2 (left)    [old right]
//   lane 3 -> cam 3 (front)   [old left]
//
// The hook only copies frames; the original return value is passed through
// untouched, so native 360 rendering keeps working.
//
// Build (Windows, NDK 28):
//   aarch64-linux-android28-clang++ -O2 -fPIC -shared -fno-exceptions -fno-rtti \
//     -nostdlib++ -o libavm_litecam_hook.so avm_litecam_hook.cpp -ldl -llog
//
// Load: see avm_litecam_hook_start.sh (bind-mount over an unused vendor lib,
// because the vendor linker namespace only permits /odm and /vendor).

#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "avm_hook_points.h"

#define LOG_TAG "AvmHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char* kSocketName = evcam_avm::kClientSocket;
constexpr uint32_t kMagic = evcam_avm::kMagic;
constexpr uint32_t kCamW = evcam_avm::kCamWidth;
constexpr uint32_t kCamH = evcam_avm::kCamHeight;
constexpr uint32_t kBannerW = evcam_avm::kBannerWidth;
constexpr uint32_t kBannerH = evcam_avm::kBannerHeight;
constexpr uint32_t kYuyv = evcam_avm::kYuyv;
constexpr int kFrameBytes = kCamW * kCamH * 2;
constexpr int kSendIntervalMs = evcam_avm::kSendIntervalMs;
constexpr int kQueueCapacity = 8;
constexpr int kMaxClients = 4;

// EVCam cam index -> banner lane index (vendor CAMERA_SEQ).
constexpr int kLaneForCam[4] = {evcam_avm::kLaneForCam[0], evcam_avm::kLaneForCam[1],
                                evcam_avm::kLaneForCam[2], evcam_avm::kLaneForCam[3]};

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
} __attribute__((packed));
static_assert(sizeof(WireHeader) == 40, "wire header must be 40 bytes");

// Mirrors the 0x40-byte return value of LiteCameraFrame::getImgBuffer().
struct ImgBuffer {
    uint32_t width;    // 0x00
    uint32_t height;   // 0x04
    uint32_t stride;   // 0x08
    uint32_t r0c;      // 0x0c
    uint32_t format;   // 0x10
    uint32_t r14;      // 0x14
    uint32_t r18;      // 0x18
    uint32_t r1c;      // 0x1c
    uint32_t r20;      // 0x20
    uint32_t r24;      // 0x24
    uint32_t mID;      // 0x28
    uint32_t r2c;      // 0x2c
    uint64_t size;     // 0x30
    void* va;          // 0x38
};
static_assert(sizeof(ImgBuffer) == 0x40, "ImgBuffer ABI must stay 0x40");
static_assert(offsetof(ImgBuffer, width) == evcam_avm::kImgOffWidth, "width offset");
static_assert(offsetof(ImgBuffer, height) == evcam_avm::kImgOffHeight, "height offset");
static_assert(offsetof(ImgBuffer, stride) == evcam_avm::kImgOffStride, "stride offset");
static_assert(offsetof(ImgBuffer, format) == evcam_avm::kImgOffFormat, "format offset");
static_assert(offsetof(ImgBuffer, mID) == evcam_avm::kImgOffMid, "mID offset");
static_assert(offsetof(ImgBuffer, size) == evcam_avm::kImgOffSize, "size offset");
static_assert(offsetof(ImgBuffer, va) == evcam_avm::kImgOffVa, "va offset");

using GetImgBufferFn = ImgBuffer (*)(void* self);
GetImgBufferFn g_orig = nullptr;

struct Packet {
    WireHeader headers[4];
    uint8_t* data;
};

pthread_mutex_t g_queue_mutex = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t g_queue_cond = PTHREAD_COND_INITIALIZER;
Packet g_queue[kQueueCapacity];
int g_queue_head = 0;
int g_queue_count = 0;
bool g_running = true;

pthread_mutex_t g_client_mutex = PTHREAD_MUTEX_INITIALIZER;
int g_clients[kMaxClients];
int g_client_count = 0;

// Preallocated frame buffers: the camera thread only copies, never allocates.
// If all buffers are busy (slow client), frames are dropped instead of
// blocking the AVM camera thread.
constexpr int kPoolBuffers = 4;
pthread_mutex_t g_pool_mutex = PTHREAD_MUTEX_INITIALIZER;
uint8_t* g_pool[kPoolBuffers] = {};
bool g_pool_busy[kPoolBuffers] = {};

int g_total_frames = 0;
int64_t g_last_send_ms = 0;
int g_streaming_started = 0;

int64_t now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

uint64_t now_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

bool send_all(int fd, const void* data, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(data);
    size_t left = len;
    while (left > 0) {
        ssize_t n = send(fd, p, left, MSG_NOSIGNAL);
        if (n > 0) {
            p += n;
            left -= (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return false;
        }
    }
    return true;
}

uint8_t* acquire_buffer();
void release_buffer(uint8_t* buffer);

void close_client_locked(int fd) {
    close(fd);
    for (int i = 0; i < g_client_count; i++) {
        if (g_clients[i] == fd) {
            for (int j = i; j + 1 < g_client_count; j++) {
                g_clients[j] = g_clients[j + 1];
            }
            g_client_count--;
            break;
        }
    }
    LOGI("client closed fd=%d clients=%d", fd, g_client_count);
}

void* sender_thread(void*) {
    while (g_running) {
        Packet packet;
        pthread_mutex_lock(&g_queue_mutex);
        while (g_running && g_queue_count == 0) {
            pthread_cond_wait(&g_queue_cond, &g_queue_mutex);
        }
        if (!g_running) {
            pthread_mutex_unlock(&g_queue_mutex);
            break;
        }
        packet = g_queue[g_queue_head];
        g_queue_head = (g_queue_head + 1) % kQueueCapacity;
        g_queue_count--;
        pthread_mutex_unlock(&g_queue_mutex);

        pthread_mutex_lock(&g_client_mutex);
        for (int i = 0; i < g_client_count;) {
            int fd = g_clients[i];
            bool ok = true;
            for (int cam = 0; cam < 4 && ok; cam++) {
                if (!send_all(fd, &packet.headers[cam], sizeof(WireHeader))) {
                    ok = false;
                    break;
                }
                if (!send_all(fd, packet.data + (size_t)cam * kFrameBytes, kFrameBytes)) {
                    ok = false;
                }
            }
            if (ok) {
                i++;
            } else {
                close_client_locked(fd);
            }
        }
        pthread_mutex_unlock(&g_client_mutex);
        release_buffer(packet.data);
    }
    return nullptr;
}

void* server_thread(void*) {
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        LOGE("socket failed errno=%d", errno);
        return nullptr;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, kSocketName, strlen(kSocketName));
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(kSocketName);
    if (bind(server, reinterpret_cast<struct sockaddr*>(&addr), len) != 0) {
        LOGE("bind @%s failed errno=%d", kSocketName, errno);
        close(server);
        return nullptr;
    }
    listen(server, 4);
    LOGI("listening @%s", kSocketName);

    while (g_running) {
        int client = accept(server, nullptr, nullptr);
        if (client < 0) {
            if (errno == EINTR) continue;
            usleep(100000);
            continue;
        }
        struct timeval tv;
        tv.tv_sec = 0;
        tv.tv_usec = 200000;
        setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

        pthread_mutex_lock(&g_client_mutex);
        if (g_client_count >= kMaxClients) {
            close_client_locked(g_clients[0]);
        }
        g_clients[g_client_count++] = client;
        LOGI("client connected fd=%d clients=%d", client, g_client_count);
        pthread_mutex_unlock(&g_client_mutex);
    }
    close(server);
    return nullptr;
}

void start_streaming_locked() {
    if (g_streaming_started) return;
    g_streaming_started = 1;
    pthread_mutex_lock(&g_pool_mutex);
    for (int i = 0; i < kPoolBuffers; i++) {
        if (!g_pool[i]) {
            g_pool[i] = static_cast<uint8_t*>(malloc(4 * kFrameBytes));
        }
    }
    pthread_mutex_unlock(&g_pool_mutex);
    LOGI("frame pool ready: %d x %d bytes", kPoolBuffers, 4 * kFrameBytes);
    pthread_t tid;
    pthread_create(&tid, nullptr, server_thread, nullptr);
    pthread_create(&tid, nullptr, sender_thread, nullptr);
}

uint8_t* acquire_buffer() {
    uint8_t* result = nullptr;
    pthread_mutex_lock(&g_pool_mutex);
    for (int i = 0; i < kPoolBuffers; i++) {
        if (g_pool[i] && !g_pool_busy[i]) {
            g_pool_busy[i] = true;
            result = g_pool[i];
            break;
        }
    }
    pthread_mutex_unlock(&g_pool_mutex);
    return result;
}

void release_buffer(uint8_t* buffer) {
    if (!buffer) return;
    pthread_mutex_lock(&g_pool_mutex);
    for (int i = 0; i < kPoolBuffers; i++) {
        if (g_pool[i] == buffer) {
            g_pool_busy[i] = false;
            break;
        }
    }
    pthread_mutex_unlock(&g_pool_mutex);
}

int client_count() {
    pthread_mutex_lock(&g_client_mutex);
    int n = g_client_count;
    pthread_mutex_unlock(&g_client_mutex);
    return n;
}

void enqueue_banner(const ImgBuffer& buffer) {
    if (!buffer.va || buffer.width != kBannerW || buffer.height != kBannerH) return;
    int64_t now = now_ms();
    if (now - g_last_send_ms < kSendIntervalMs) return;

    pthread_mutex_lock(&g_client_mutex);
    if (!g_streaming_started) {
        // Bind the socket on the first real frame (only the process that owns
        // the cameras reaches this point), even before any client connects.
        start_streaming_locked();
    }
    bool has_clients = g_client_count > 0;
    pthread_mutex_unlock(&g_client_mutex);
    if (!has_clients) return;

    g_last_send_ms = now;

    uint8_t* data = acquire_buffer();
    if (!data) return;

    // stride is reported in pixels on this unit (5120), but tolerate bytes.
    int row_bytes = buffer.stride >= buffer.width * 2
                            ? (int)buffer.stride
                            : (int)buffer.stride * 2;
    const auto* base = static_cast<const uint8_t*>(buffer.va);
    for (int cam = 0; cam < 4; cam++) {
        uint8_t* dst = data + (size_t)cam * kFrameBytes;
        const uint8_t* lane = base + (size_t)kLaneForCam[cam] * kCamW * 2;
        for (uint32_t y = 0; y < kCamH; y++) {
            memcpy(dst + (size_t)y * kCamW * 2, lane + (size_t)y * row_bytes, kCamW * 2);
        }
    }

    Packet packet;
    memset(&packet, 0, sizeof(packet));
    uint64_t ts = now_ns();
    for (int cam = 0; cam < 4; cam++) {
        WireHeader& h = packet.headers[cam];
        h.magic = kMagic;
        h.camera_id = (uint32_t)cam;
        h.width = kCamW;
        h.height = kCamH;
        h.format = kYuyv;
        h.stride = kCamW * 2;
        h.size = kFrameBytes;
        h.flags = 0;
        h.timestamp_ns = ts;
    }
    packet.data = data;

    pthread_mutex_lock(&g_queue_mutex);
    if (g_queue_count == kQueueCapacity) {
        release_buffer(g_queue[g_queue_head].data);
        g_queue_head = (g_queue_head + 1) % kQueueCapacity;
        g_queue_count--;
    }
    int tail = (g_queue_head + g_queue_count) % kQueueCapacity;
    g_queue[tail] = packet;
    g_queue_count++;
    pthread_cond_signal(&g_queue_cond);
    pthread_mutex_unlock(&g_queue_mutex);

    int n = ++g_total_frames;
    if (n == 1 || n % 300 == 0) {
        LOGI("streamed frames=%d", n);
    }
}

ImgBuffer get_img_buffer_hook(void* self) {
    ImgBuffer buffer = g_orig(self);
    enqueue_banner(buffer);
    return buffer;
}

__attribute__((constructor)) void hook_init() {
    void* handle = dlopen("liblitecamdev.so", RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGE("dlopen liblitecamdev.so failed: %s", dlerror());
        return;
    }
    void* orig = dlsym(handle, "_ZN3Mtk15LiteCameraFrame12getImgBufferEv");
    void* vtable = dlsym(handle, "_ZTVN3Mtk15LiteCameraFrameE");
    LOGI("orig=%p vtable=%p", orig, vtable);
    if (!orig || !vtable) {
        LOGE("getImgBuffer/vtable symbol missing");
        return;
    }
    g_orig = reinterpret_cast<GetImgBufferFn>(orig);

    auto** entries = reinterpret_cast<void**>(vtable);
    int slot = -1;
    for (int i = 2; i < 20; i++) {
        if (entries[i] == orig) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        LOGE("getImgBuffer not found in vtable");
        return;
    }

    uintptr_t page = reinterpret_cast<uintptr_t>(&entries[slot]) & ~static_cast<uintptr_t>(0xfff);
    if (mprotect(reinterpret_cast<void*>(page), 0x1000, PROT_READ | PROT_WRITE) != 0) {
        LOGE("mprotect RW failed");
        return;
    }
    entries[slot] = reinterpret_cast<void*>(&get_img_buffer_hook);
    mprotect(reinterpret_cast<void*>(page), 0x1000, PROT_READ);
    __builtin___clear_cache(reinterpret_cast<char*>(&entries[slot]),
                            reinterpret_cast<char*>(&entries[slot]) + sizeof(void*));
    LOGI("patched LiteCameraFrame vtable slot %d -> %p", slot,
         reinterpret_cast<void*>(&get_img_buffer_hook));
}

}  // namespace
