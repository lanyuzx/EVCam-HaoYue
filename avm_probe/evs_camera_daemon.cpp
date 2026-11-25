// EVS direct camera daemon.
//
// Opens the vendor "avm" EVS camera directly (no evsrenderengine hook, no
// native 360 UI), slices the 5120x800 YUYV banner into four 1280x800 frames,
// and serves them on the abstract Unix socket @evcam_evs using the existing
// EVCam wire protocol.
//
// Build: see build_evs_camera_daemon.sh

#include <android/hardware/automotive/evs/1.0/IEvsEnumerator.h>
#include <android/hardware/automotive/evs/1.0/IEvsCamera.h>
#include <android/hardware/automotive/evs/1.0/IEvsCameraStream.h>
#include <android/hardware/automotive/evs/1.0/types.h>
#include <hidl/HidlTransportSupport.h>

#include <android/log.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <signal.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <chrono>
#include <pthread.h>
#include <sys/time.h>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "EvsCameraDaemon"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

using namespace android;
using namespace android::hardware;
using namespace android::hardware::automotive::evs::V1_0;

static const char* SOCKET_NAME = "evcam_evs";
static const uint32_t MAGIC = 0x45564331;
static const uint32_t CAM_W = 1280;
static const uint32_t CAM_H = 800;
static const uint32_t BANNER_W = 5120;
static const uint32_t BANNER_H = 800;
static const uint32_t YUYV = 0x56595559;
static const int64_t SEND_INTERVAL_MS = 100;  // 10 fps：提高运动画面流畅度；原 200ms/5fps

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
static_assert(sizeof(WireHeader) == 40, "header must be 40 bytes");

struct Packet {
    WireHeader header;
    std::vector<uint8_t> data;
};

static std::atomic<bool> gRunning{true};
static std::atomic<int> gFrameCount{0};
static std::atomic<int64_t> gLastSendMs{0};
static sp<IEvsCamera> gCamera;

static std::mutex gQueueMutex;
static std::condition_variable gQueueCv;
static std::deque<Packet> gQueue;
static const size_t MAX_QUEUE = 8;

static std::mutex gClientMutex;
static std::vector<int> gClients;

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

static bool send_all(int fd, const void* data, size_t len) {
    const uint8_t* p = (const uint8_t*)data;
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

static void close_client_locked(int fd) {
    LOGI("client closed fd=%d", fd);
    close(fd);
    for (auto it = gClients.begin(); it != gClients.end(); ++it) {
        if (*it == fd) {
            gClients.erase(it);
            break;
        }
    }
}

static void close_all_clients_locked() {
    for (int fd : gClients) {
        close(fd);
    }
    gClients.clear();
}

static void* socket_sender_thread(void*) {
    while (gRunning.load()) {
        Packet packet;
        {
            std::unique_lock<std::mutex> lock(gQueueMutex);
            gQueueCv.wait_for(lock, std::chrono::milliseconds(500),
                              [] { return !gQueue.empty() || !gRunning.load(); });
            if (!gRunning.load()) break;
            if (gQueue.empty()) continue;
            packet = std::move(gQueue.front());
            gQueue.pop_front();
        }

        std::lock_guard<std::mutex> lock(gClientMutex);
        if (gClients.empty()) continue;
        std::vector<int> clients = gClients;
        for (int fd : clients) {
            bool ok = send_all(fd, &packet.header, sizeof(packet.header));
            if (ok && packet.header.size > 0) {
                ok = send_all(fd, packet.data.data(), packet.header.size);
            }
            if (!ok) {
                close_client_locked(fd);
            }
        }
    }
    return nullptr;
}

static void* socket_server_thread(void*) {
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        LOGE("socket failed errno=%d", errno);
        return nullptr;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, SOCKET_NAME, strlen(SOCKET_NAME));
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(SOCKET_NAME);
    if (bind(server, (struct sockaddr*)&addr, len) != 0) {
        LOGE("bind @%s failed errno=%d", SOCKET_NAME, errno);
        close(server);
        return nullptr;
    }
    listen(server, 4);
    LOGI("listening @%s", SOCKET_NAME);

    while (gRunning.load()) {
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
        {
            std::lock_guard<std::mutex> lock(gClientMutex);
            if (gClients.size() >= 4) {
                close_client_locked(gClients.front());
            }
            gClients.push_back(client);
        }
        LOGI("client connected fd=%d clients=%zu", client, gClients.size());
    }
    close(server);
    return nullptr;
}

static void enqueue_slices(const uint8_t* banner, uint32_t width, uint32_t height) {
    if (width != BANNER_W || height != BANNER_H) {
        // Fallback: single camera frame, send as camera 0.
        Packet packet;
        memset(&packet.header, 0, sizeof(packet.header));
        packet.header.magic = MAGIC;
        packet.header.camera_id = 0;
        packet.header.width = width;
        packet.header.height = height;
        packet.header.format = YUYV;
        packet.header.stride = width * 2;
        packet.header.size = width * height * 2;
        packet.header.timestamp_ns = now_ns();
        packet.data.assign(banner, banner + packet.header.size);
        std::lock_guard<std::mutex> lock(gQueueMutex);
        if (gQueue.size() >= MAX_QUEUE) gQueue.pop_front();
        gQueue.push_back(std::move(packet));
        gQueueCv.notify_one();
        return;
    }

    for (uint32_t cam = 0; cam < 4; cam++) {
        Packet packet;
        memset(&packet.header, 0, sizeof(packet.header));
        packet.header.magic = MAGIC;
        packet.header.camera_id = cam;
        packet.header.width = CAM_W;
        packet.header.height = CAM_H;
        packet.header.format = YUYV;
        packet.header.stride = CAM_W * 2;
        packet.header.size = CAM_W * 2 * CAM_H;
        packet.header.timestamp_ns = now_ns();
        packet.data.resize(packet.header.size);
        uint8_t* dst = packet.data.data();
        for (uint32_t y = 0; y < CAM_H; y++) {
            const uint8_t* src = banner + (y * BANNER_W + cam * CAM_W) * 2;
            memcpy(dst + y * CAM_W * 2, src, CAM_W * 2);
        }
        std::lock_guard<std::mutex> lock(gQueueMutex);
        if (gQueue.size() >= MAX_QUEUE) gQueue.pop_front();
        gQueue.push_back(std::move(packet));
    }
    gQueueCv.notify_one();
}

class Stream : public IEvsCameraStream {
public:
    Return<void> deliverFrame(const BufferDesc& buffer) override {
        int n = ++gFrameCount;
        int64_t now = now_ms();
        if (now - gLastSendMs.load() < SEND_INTERVAL_MS) {
            if (gCamera != nullptr) gCamera->doneWithFrame(buffer);
            return Return<void>();
        }
        gLastSendMs.store(now);

        const native_handle_t* handle = buffer.memHandle.getNativeHandle();
        int fd = (handle != nullptr && handle->numFds > 0) ? handle->data[0] : -1;
        if (fd < 0) {
            if (gCamera != nullptr) gCamera->doneWithFrame(buffer);
            return Return<void>();
        }

        int size = (int)lseek(fd, 0, SEEK_END);
        if (size <= 0) {
            size = (int)(buffer.stride * buffer.height * 2);
        }

        struct dma_buf_sync sync;
        memset(&sync, 0, sizeof(sync));
        sync.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START;
        ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync);

        void* base = mmap(nullptr, size, PROT_READ, MAP_SHARED, fd, 0);
        if (base != MAP_FAILED) {
            if (size >= (int)(BANNER_W * BANNER_H * 2)) {
                enqueue_slices((const uint8_t*)base, BANNER_W, BANNER_H);
            } else {
                uint32_t w = buffer.width > 0 ? buffer.width : CAM_W;
                uint32_t h = buffer.height > 0 ? buffer.height : CAM_H;
                enqueue_slices((const uint8_t*)base, w, h);
            }
            munmap(base, size);
        } else {
            LOGE("mmap failed size=%d errno=%d", size, errno);
        }

        sync.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END;
        ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync);

        if (gCamera != nullptr) gCamera->doneWithFrame(buffer);

        if (n % 50 == 0) {
            int clientCount;
            {
                std::lock_guard<std::mutex> lock(gClientMutex);
                clientCount = (int)gClients.size();
            }
            LOGI("frames=%d queue=%zu clients=%d", n, gQueue.size(), clientCount);
        }
        return Return<void>();
    }
};

static bool start_camera() {
    sp<IEvsEnumerator> service = IEvsEnumerator::getService();
    if (service == nullptr) {
        LOGE("IEvsEnumerator::getService() null");
        return false;
    }

    std::vector<CameraDesc> cameras;
    service->getCameraList([&](const hidl_vec<CameraDesc>& list) {
        for (size_t i = 0; i < list.size(); i++) {
            LOGI("camera[%zu]=%s", i, list[i].cameraId.c_str());
            cameras.push_back(list[i]);
        }
    });

    std::string target = "avm";
    bool found = false;
    for (const auto& c : cameras) {
        if (target == c.cameraId.c_str()) { found = true; break; }
    }
    if (!found) {
        if (cameras.empty()) {
            LOGE("no cameras");
            return false;
        }
        target = cameras[0].cameraId.c_str();
    }

    Return<sp<IEvsCamera>> camRet = service->openCamera(target);
    if (!camRet.isOk()) {
        LOGE("openCamera(%s) failed", target.c_str());
        return false;
    }
    sp<IEvsCamera> camera = camRet;
    if (camera == nullptr) {
        LOGE("openCamera(%s) null", target.c_str());
        return false;
    }
    gCamera = camera;
    gCamera->setMaxFramesInFlight(4);

    sp<IEvsCameraStream> stream = new Stream();
    Return<EvsResult> startRet = gCamera->startVideoStream(stream);
    if (!startRet.isOk() || (EvsResult)startRet != EvsResult::OK) {
        LOGE("startVideoStream failed");
        gCamera = nullptr;
        return false;
    }
    LOGI("camera %s streaming", target.c_str());
    return true;
}

static void stop_camera() {
    if (gCamera != nullptr) {
        gCamera->stopVideoStream();
        gCamera = nullptr;
    }
}

int main() {
    signal(SIGPIPE, SIG_IGN);
    LOGI("daemon start pid=%d", getpid());
    configureRpcThreadpool(4, true);

    int retries = 0;
    while (!start_camera()) {
        LOGE("start_camera failed, retry %d", ++retries);
        if (retries >= 30) {
            return 1;
        }
        sleep(2);
    }

    pthread_t serverThread;
    pthread_create(&serverThread, nullptr, socket_server_thread, nullptr);
    pthread_detach(serverThread);

    pthread_t senderThread;
    pthread_create(&senderThread, nullptr, socket_sender_thread, nullptr);
    pthread_detach(senderThread);

    while (gRunning.load()) {
        sleep(2);
    }
    stop_camera();
    LOGI("daemon exit");
    return 0;
}
