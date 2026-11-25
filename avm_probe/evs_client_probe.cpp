// EVS HAL direct client probe.
// Build with NDK against generated HIDL headers and device libs.
//
// Goal: enumerate cameras, open one, start a stream, receive one frame,
// map the gralloc buffer, dump it, and count frames for 60 seconds.

#include <android/hardware/automotive/evs/1.0/IEvsEnumerator.h>
#include <android/hardware/automotive/evs/1.0/IEvsCamera.h>
#include <android/hardware/automotive/evs/1.0/IEvsCameraStream.h>
#include <android/hardware/automotive/evs/1.0/types.h>
#include <hidl/HidlTransportSupport.h>

#include <android/log.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

#undef LOG_TAG
#define LOG_TAG "EvsClientProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

using namespace android;
using namespace android::hardware;
using namespace android::hardware::automotive::evs::V1_0;

static std::atomic<int> gFrames{0};
static std::atomic<int> gDumped{0};
static sp<IEvsCamera> gCamera;
static std::atomic<bool> gRunning{true};

class Stream : public IEvsCameraStream {
public:
    Return<void> deliverFrame(const BufferDesc& buffer) override {
        int n = ++gFrames;
        if (n <= 2 || n % 50 == 0) {
            LOGI("frame #%d id=%u %ux%u stride=%u fmt=%u usage=%u",
                 n, buffer.bufferId, buffer.width, buffer.height,
                 buffer.stride, buffer.format, buffer.usage);
        }

        const native_handle_t* handle = buffer.memHandle.getNativeHandle();
        int fd = -1;
        if (handle != nullptr && handle->numFds > 0) {
            fd = handle->data[0];
        }
        if (n <= 2) {
            LOGI("handle=%p numFds=%d numInts=%d fd=%d",
                 handle, handle ? handle->numFds : -1,
                 handle ? handle->numInts : -1, fd);
        }

        if (fd >= 0 && gDumped.load() < 1) {
            int size = (int)lseek(fd, 0, SEEK_END);
            if (size <= 0) size = (int)(buffer.stride * buffer.height * 2);
            LOGI("dump attempt fd=%d size=%d", fd, size);
            struct dma_buf_sync sync;
            memset(&sync, 0, sizeof(sync));
            sync.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START;
            ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync);
            void* base = mmap(nullptr, size, PROT_READ, MAP_SHARED, fd, 0);
            if (base == MAP_FAILED) {
                LOGE("mmap failed fd=%d size=%d errno=%d", fd, size, errno);
            } else {
                char path[128];
                snprintf(path, sizeof(path),
                         "/data/local/tmp/evs_probe_cam%u.raw", buffer.bufferId);
                int out = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0644);
                if (out >= 0) {
                    ssize_t written = write(out, base, size);
                    close(out);
                    LOGI("dumped %s bytes=%zd", path, written);
                }
                munmap(base, size);
                gDumped.store(1);
            }
            sync.flags = DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END;
            ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync);
        }

        if (gRunning.load() && gCamera != nullptr) {
            gCamera->doneWithFrame(buffer);
        }
        return Return<void>();
    }
};

int main() {
    LOGI("probe start pid=%d", getpid());
    configureRpcThreadpool(4, true);

    sp<IEvsEnumerator> service = IEvsEnumerator::getService();
    if (service == nullptr) {
        LOGE("IEvsEnumerator::getService() returned null");
        return 1;
    }
    LOGI("service got");

    std::vector<CameraDesc> cameras;
    Return<void> r = service->getCameraList(
        [&](const hidl_vec<CameraDesc>& list) {
            for (size_t i = 0; i < list.size(); i++) {
                LOGI("camera[%zu] id=%s flags=%d", i,
                     list[i].cameraId.c_str(), list[i].vendorFlags);
                cameras.push_back(list[i]);
            }
        });
    if (!r.isOk()) {
        LOGE("getCameraList failed");
        return 2;
    }
    if (cameras.empty()) {
        LOGE("no cameras");
        return 3;
    }

    Return<sp<IEvsCamera>> camRet = service->openCamera(cameras[0].cameraId);
    if (!camRet.isOk()) {
        LOGE("openCamera failed");
        return 4;
    }
    sp<IEvsCamera> camera = camRet;
    if (camera == nullptr) {
        LOGE("openCamera returned null");
        return 4;
    }
    gCamera = camera;
    LOGI("openCamera ok: %s", cameras[0].cameraId.c_str());

    Return<EvsResult> maxRet = gCamera->setMaxFramesInFlight(4);
    EvsResult maxVal = maxRet.isOk() ? (EvsResult)maxRet : EvsResult::UNDERLYING_SERVICE_ERROR;
    LOGI("setMaxFramesInFlight: %d", (int)maxVal);

    sp<IEvsCameraStream> stream = new Stream();
    Return<EvsResult> startRet = gCamera->startVideoStream(stream);
    if (!startRet.isOk() || (EvsResult)startRet != EvsResult::OK) {
        EvsResult startVal = startRet.isOk() ? (EvsResult)startRet : EvsResult::UNDERLYING_SERVICE_ERROR;
        LOGE("startVideoStream failed: ok=%d val=%d",
             startRet.isOk(), (int)startVal);
        return 5;
    }
    LOGI("startVideoStream ok");

    for (int i = 0; i < 60 && gFrames.load() == 0; i++) {
        std::this_thread::sleep_for(std::chrono::seconds(1));
    }
    LOGI("initial frames=%d", gFrames.load());

    // Keep receiving for 20 more seconds to observe continuity.
    std::this_thread::sleep_for(std::chrono::seconds(20));
    gRunning.store(false);
    LOGI("total frames=%d", gFrames.load());

    gCamera->stopVideoStream();
    service->closeCamera(gCamera);
    gCamera = nullptr;
    LOGI("probe done");
    return 0;
}
