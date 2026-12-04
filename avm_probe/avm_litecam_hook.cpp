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
// Two listeners are published:
//   @evcam_avm        - 40-byte header + YUYV, one block per camera (EVCam frames)
//   @evcam_avm_state  - 24-byte vehicle state records (gear / indicators / speed)
//
// v5 (cold start): both listeners bind from the constructor, before the first
// camera frame. EVCam can therefore connect as soon as the hooking process
// starts instead of waiting for the AVM camera thread to deliver a banner.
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
#include <atomic>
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
constexpr const char* kStateSocketName = evcam_avm::kStateSocket;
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

// State wire record (little endian, 24 bytes):
//   magic, version, sequence, gear, indicators, reserved, uptime_ms, source
constexpr uint32_t kStateWireMagic = evcam_avm::kStateMagic;
constexpr uint32_t kStateWireVersion = evcam_avm::kStateVersion;

// The vendor toolchain ignores pack attributes, so the record is laid out as a
// raw byte buffer with explicit little-endian stores.
constexpr int kStateWireSize = 24;

static inline void put_u32(uint8_t* out, uint32_t value) {
    out[0] = (uint8_t)(value);
    out[1] = (uint8_t)(value >> 8);
    out[2] = (uint8_t)(value >> 16);
    out[3] = (uint8_t)(value >> 24);
}

static inline void put_u64(uint8_t* out, uint64_t value) {
    put_u32(out, (uint32_t)value);
    put_u32(out + 4, (uint32_t)(value >> 32));
}

constexpr std::memory_order kRelaxed = std::memory_order_relaxed;
constexpr std::memory_order kAcquire = std::memory_order_acquire;
constexpr std::memory_order kRelease = std::memory_order_release;
constexpr std::memory_order kAcqRel = std::memory_order_acq_rel;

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
uint8_t* g_pool[kPoolBuffers] = {};
bool g_pool_busy[kPoolBuffers] = {};
static int g_pool_ready = 0;

int64_t g_last_send_ms = 0;
static int g_stream_ready = 0;

// ---- vehicle state plane ---------------------------------------------------
static int g_state_ready = 0;
pthread_mutex_t g_state_mutex = PTHREAD_MUTEX_INITIALIZER;
int g_state_clients[kMaxClients];
int g_state_client_count = 0;
std::atomic<uint32_t> g_state_gear{evcam_avm::kGearUnknown};
std::atomic<uint32_t> g_state_indicators{0};
std::atomic<uint32_t> g_state_sequence{0};
std::atomic<bool> g_state_dirty{true};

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

uint64_t now_uptime_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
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

void release_buffer(uint8_t* buffer) {
    if (!buffer) return;
    for (int i = 0; i < kPoolBuffers; i++) {
        if (g_pool[i] == buffer) {
            __atomic_store_n(&g_pool_busy[i], false, kRelease);
            return;
        }
    }
}

uint8_t* acquire_buffer() {
    if (!__atomic_load_n(&g_pool_ready, kAcquire)) return nullptr;
    for (int i = 0; i < kPoolBuffers; i++) {
        bool expected = false;
        if (g_pool[i] && __atomic_compare_exchange_n(&g_pool_busy[i], &expected, true,
                                                     false, kAcquire, kRelaxed)) {
            return g_pool[i];
        }
    }
    return nullptr;
}

void allocate_pool() {
    int expected = 0;
    if (!__atomic_compare_exchange_n(&g_pool_ready, &expected, 1, false,
                                     kAcqRel, kRelaxed)) {
        return;
    }
    for (int i = 0; i < kPoolBuffers; i++) {
        g_pool[i] = static_cast<uint8_t*>(malloc(4 * kFrameBytes));
        g_pool_busy[i] = false;
    }
}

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
    LOGI("frame client closed fd=%d clients=%d", fd, g_client_count);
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

// The wrapper exports this before exec(). It is how EVCam tells "hook loaded but
// failed to install" (symbol missing / bind failed) apart from "process inherited
// the environment" when the hook library itself is missing.
constexpr const char* kEnvHookLoaded = "EVCAM_AVM_HOOK_LOADED";

void mark_loaded() {
    setenv(kEnvHookLoaded, "1", 1);
}

void* frame_server_thread(void*) {
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        LOGE("frame socket failed errno=%d", errno);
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
    __atomic_store_n(&g_stream_ready, 1, kRelease);
    LOGI("listening @%s (before first frame)", kSocketName);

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
        if (g_client_count >= kMaxClients) close_client_locked(g_clients[0]);
        g_clients[g_client_count++] = client;
        LOGI("frame client connected fd=%d clients=%d", client, g_client_count);
        pthread_mutex_unlock(&g_client_mutex);
    }
    close(server);
    return nullptr;
}

// ---- state plane -----------------------------------------------------------

void close_state_client_locked(int fd) {
    close(fd);
    for (int i = 0; i < g_state_client_count; i++) {
        if (g_state_clients[i] == fd) {
            for (int j = i; j + 1 < g_state_client_count; j++) {
                g_state_clients[j] = g_state_clients[j + 1];
            }
            g_state_client_count--;
            break;
        }
    }
    LOGI("state client closed fd=%d clients=%d", fd, g_state_client_count);
}

// Pushes the current state to every connected EVCam client. Called on change and
// periodically as a heartbeat so a late client gets a record immediately.
void broadcast_state() {
    uint8_t record[kStateWireSize];
    memset(record, 0, sizeof(record));
    const uint32_t sequence = g_state_sequence.fetch_add(1, kRelaxed) + 1;
    put_u32(record + 0, kStateWireMagic);
    put_u32(record + 4, kStateWireVersion);
    put_u32(record + 8, sequence);
    put_u32(record + 12, g_state_gear.load(kRelaxed));
    put_u32(record + 16, g_state_indicators.load(kRelaxed));
    put_u64(record + 20, now_uptime_ms());

    pthread_mutex_lock(&g_state_mutex);
    for (int i = 0; i < g_state_client_count;) {
        if (send_all(g_state_clients[i], record, kStateWireSize)) {
            i++;
        } else {
            close_state_client_locked(g_state_clients[i]);
        }
    }
    pthread_mutex_unlock(&g_state_mutex);
}

void* state_server_thread(void*) {
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        LOGE("state socket failed errno=%d", errno);
        return nullptr;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, kStateSocketName, strlen(kStateSocketName));
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(kStateSocketName);
    if (bind(server, reinterpret_cast<struct sockaddr*>(&addr), len) != 0) {
        LOGE("bind @%s failed errno=%d", kStateSocketName, errno);
        close(server);
        return nullptr;
    }
    listen(server, 4);
    __atomic_store_n(&g_state_ready, 1, kRelease);
    LOGI("listening @%s", kStateSocketName);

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
        pthread_mutex_lock(&g_state_mutex);
        if (g_state_client_count >= kMaxClients) {
            close_state_client_locked(g_state_clients[0]);
        }
        g_state_clients[g_state_client_count++] = client;
        LOGI("state client connected fd=%d clients=%d", client, g_state_client_count);
        pthread_mutex_unlock(&g_state_mutex);
        g_state_dirty.store(true, kRelease);
    }
    close(server);
    return nullptr;
}

void* state_tick_thread(void*) {
    while (g_running) {
        usleep(500000);
        if (g_state_client_count > 0) broadcast_state();
    }
    return nullptr;
}

// ---- frame plane -----------------------------------------------------------

void enqueue_banner(const ImgBuffer& buffer) {
    if (!buffer.va || buffer.width != kBannerW || buffer.height != kBannerH) return;
    // VF11 reports stride in pixels; also accept a stride expressed in bytes.
    const uint64_t row_bytes = buffer.stride >= kBannerW * 2
                               ? buffer.stride : uint64_t{buffer.stride} * 2;
    if (row_bytes < kBannerW * 2 ||
        buffer.size < (kCamH - 1) * row_bytes + kBannerW * 2) return;

    // No frame client and nothing to publish -> only touch the timestamp.
    if (__atomic_load_n(&g_client_count, kRelaxed) == 0) return;

    int64_t now = now_ms();
    int64_t previous = __atomic_load_n(&g_last_send_ms, kRelaxed);
    if (now - previous < kSendIntervalMs ||
        !__atomic_compare_exchange_n(&g_last_send_ms, &previous, now, false,
                                     kRelaxed, kRelaxed)) return;

    uint8_t* data = acquire_buffer();
    if (!data) return;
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

    if (pthread_mutex_trylock(&g_queue_mutex) != 0) {
        release_buffer(data);
        return;
    }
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
}

ImgBuffer get_img_buffer_hook(void* self) {
    ImgBuffer buffer = g_orig(self);
    enqueue_banner(buffer);
    return buffer;
}

// ---- state hooks -----------------------------------------------------------
//
// AvmStateManger receives decoded vehicle commands from the VHAL bridge. We do
// not change its behaviour: the original method runs first and we only mirror
// the value it was given. Signature (per the mangled name / AVM log):
//     void AvmStateManger::onVehicleEventGear(uint8_t*, uint8_t)
// The second argument is the raw signal byte (0x05 = P in the stock log).

using OnVehicleEventFn = void (*)(void* self, uint8_t* value, uint8_t length);
OnVehicleEventFn g_orig_gear = nullptr;
OnVehicleEventFn g_orig_turn = nullptr;

void on_vehicle_event_gear_hook(void* self, uint8_t* value, uint8_t length) {
    if (g_orig_gear) g_orig_gear(self, value, length);
    if (value && length >= 1) {
        uint32_t gear = value[0];
        if (gear != g_state_gear.exchange(gear, kRelaxed)) {
            LOGI("gear=0x%02x", gear);
            broadcast_state();
        }
    }
}

void on_vehicle_event_turn_light_hook(void* self, uint8_t* value, uint8_t length) {
    if (g_orig_turn) g_orig_turn(self, value, length);
    if (value && length >= 1) {
        uint32_t indicators = value[0];
        if (indicators != g_state_indicators.exchange(indicators, kRelaxed)) {
            LOGI("turn_light=0x%02x", indicators);
            broadcast_state();
        }
    }
}

// Patches a vtable slot that we cannot reach by name. The frame hook uses its
// own exact-match installation below; this helper is only used for the optional
// vehicle-state vtable, where a repeated patch simply returns false.
bool patch_vtable_if_present(const char* lib, const char* vtable_symbol,
                             void* target, void* replacement) {
    void* handle = dlopen(lib, RTLD_NOW);
    if (!handle) return false;
    void* vt = dlsym(handle, vtable_symbol);
    if (!vt || !target) return false;
    auto** entries = reinterpret_cast<void**>(vt);
    for (int i = 2; i < 40; i++) {
        if (entries[i] != target) continue;
        uintptr_t page = reinterpret_cast<uintptr_t>(&entries[i]) & ~static_cast<uintptr_t>(0xfff);
        if (mprotect(reinterpret_cast<void*>(page), 0x1000, PROT_READ | PROT_WRITE) != 0) {
            return false;
        }
        entries[i] = replacement;
        mprotect(reinterpret_cast<void*>(page), 0x1000, PROT_READ);
        __builtin___clear_cache(reinterpret_cast<char*>(&entries[i]),
                                reinterpret_cast<char*>(&entries[i]) + sizeof(void*));
        return true;
    }
    return false;
}
void install_state_hooks() {
    void* handle = dlopen(evcam_avm::kLibAvmStateManger, RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGI("libAvmStateManger unavailable: %s", dlerror());
        return;
    }
    g_orig_gear = reinterpret_cast<OnVehicleEventFn>(
            dlsym(handle, evcam_avm::kSymStateOnGear));
    g_orig_turn = reinterpret_cast<OnVehicleEventFn>(
            dlsym(handle, evcam_avm::kSymStateOnTurnLight));
    if (!g_orig_gear && !g_orig_turn) {
        LOGE("no vehicle-event symbols in libAvmStateManger");
        return;
    }
    // The AVM state manager is a singleton reached through virtual dispatch, so
    // resolve its vtable and patch the slots that point at our targets.
    const bool gear = g_orig_gear &&
            patch_vtable_if_present(evcam_avm::kLibAvmStateManger,
                                    evcam_avm::kSymStateVtable,
                                    reinterpret_cast<void*>(g_orig_gear),
                                    reinterpret_cast<void*>(&on_vehicle_event_gear_hook));
    const bool turn = g_orig_turn &&
            patch_vtable_if_present(evcam_avm::kLibAvmStateManger,
                                    evcam_avm::kSymStateVtable,
                                    reinterpret_cast<void*>(g_orig_turn),
                                    reinterpret_cast<void*>(&on_vehicle_event_turn_light_hook));
    LOGI("state hooks gear=%d turn=%d", gear ? 1 : 0, turn ? 1 : 0);
}

// ---- install ---------------------------------------------------------------

void spawn(void* (*fn)(void*), const char* name) {
    pthread_t tid;
    if (pthread_create(&tid, nullptr, fn, nullptr) != 0) {
        LOGE("pthread_create %s failed errno=%d", name, errno);
        return;
    }
    pthread_detach(tid);
}

// Installed from hook_init() before install_state_hooks(); see the definition.
void install_frame_hook();

__attribute__((constructor)) void hook_init() {
    mark_loaded();    // 1) Publish both listeners immediately. The constructor runs before
    //    ecarx_avm's main(), so EVCam can attach even when the AVM camera
    //    thread has not produced a single banner yet (cold start).

    // The constructor runs once per dlopen, and the AVM binary dlopens helper
    // copies of this library (several times inside one process, then in the
    // process after a restart). Every copy used to spawn its own listener set and
    // re-patch the vtable with "its" orig pointer, which silently undid the patch
    // installed by the previous copy. Only the first initialisation in this
    // address space may touch the queue, sockets and vtable after that.
    static int init_state = 0;
    int expected = 0;
    if (!__atomic_compare_exchange_n(&init_state, &expected, 1, false,
                                     __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
        if (expected == 2) {
            LOGI("hook already initialised in this address space, skip duplicate");
        } else {
            LOGI("hook initialisation in progress, skip duplicate");
        }
        return;
    }

    // 2) Publish the listeners before touching the vtable, so a client that
    //    connects during startup is queued and served once frames arrive.
    allocate_pool();
    spawn(frame_server_thread, "frame_server");
    spawn(state_server_thread, "state_server");
    spawn(state_tick_thread, "state_tick");
    spawn(sender_thread, "sender");

    // 3) Install the data-plane hook on the camera frame vtable.
    install_frame_hook();

    // 4) Mirror gear / turn-light out of the AVM state machine, when available.
    install_state_hooks();
    __atomic_store_n(&init_state, 2, __ATOMIC_RELEASE);
}

// Installs the data-plane hook on the camera frame vtable. Every failure is
// logged; the listener keeps running so the app can report "connected, no data"
// instead of silently believing capture works.
void install_frame_hook() {
    void* handle = dlopen("liblitecamdev.so", RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGE("dlopen liblitecamdev.so failed: %s", dlerror());
        return;
    }
    void* orig = dlsym(handle, evcam_avm::kSymFrameGetImgBuffer);
    void* vtable = dlsym(handle, evcam_avm::kSymFrameVtable);
    LOGI("orig=%p vtable=%p", orig, vtable);
    if (!orig || !vtable) {
        LOGE("getImgBuffer/vtable symbol missing");
        return;
    }
    g_orig = reinterpret_cast<GetImgBufferFn>(orig);

    // The same vtable may already carry our hook from an earlier load in this
    // process; then there is nothing to do.
    auto** entries = reinterpret_cast<void**>(vtable);
    const uintptr_t ours = reinterpret_cast<uintptr_t>(&get_img_buffer_hook);
    int slot = -1;
    for (int i = 2; i < 20; i++) {
        uintptr_t entry = reinterpret_cast<uintptr_t>(entries[i]);
        if (entry == ours) {
            LOGI("vtable slot %d already hooked, skip", i);
            return;
        }
        if (entry == reinterpret_cast<uintptr_t>(orig)) {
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
        LOGE("mprotect RW failed errno=%d", errno);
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
