// Minimal vendor SDK init/start probe. Run as root with evsapp/evsrenderengine stopped.
// It only calls vision_init / vision_start / vision_stop / vision_deinit and logs
// return codes. No camera buffers or callbacks yet.

#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>

#include <cstdio>

#define LOG_TAG "VisionStartProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef int (*vision_init_fn)(int, void*, void*);
typedef int (*vision_start_fn)(int);
typedef int (*vision_stop_fn)(int);
typedef int (*vision_deinit_fn)();

int main() {
    LOGI("start pid=%d", getpid());
    void* h = dlopen("libvision_sdk.so", RTLD_NOW | RTLD_GLOBAL);
    if (!h) {
        LOGE("dlopen failed: %s", dlerror());
        return 1;
    }
    auto init = (vision_init_fn)dlsym(h, "vision_init");
    auto start = (vision_start_fn)dlsym(h, "vision_start");
    auto stop = (vision_stop_fn)dlsym(h, "vision_stop");
    auto deinit = (vision_deinit_fn)dlsym(h, "vision_deinit");
    LOGI("symbols init=%p start=%p stop=%p deinit=%p", init, start, stop, deinit);
    if (!init || !start) {
        LOGE("missing symbols");
        return 2;
    }

    int r = init(0, nullptr, nullptr);
    LOGI("vision_init(0,nullptr,nullptr) -> %d", r);
    if (r != 0) {
        return 3;
    }
    r = start(0);
    LOGI("vision_start(0) -> %d", r);
    sleep(3);
    if (stop) {
        LOGI("vision_stop(0) -> %d", stop(0));
    }
    if (deinit) {
        LOGI("vision_deinit() -> %d", deinit());
    }
    LOGI("done");
    return 0;
}
