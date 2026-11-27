// Camera2 probe for the 23-model VF11-A2 / IHU518G head unit (Android 9,
// MTK camera HAL, no EVS). Mirrors avm_probe/vision_probe.cpp style.
//
// Build (Windows, NDK 28):
//   %NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android28-clang++.cmd ^
//     -O2 -fPIE -pie -o camera2_probe camera2_probe.cpp -lcamera2ndk -lmediandk -landroid -llog
//
// Push + run (root):
//   adb push camera2_probe /data/local/tmp/ && adb shell chmod 755 /data/local/tmp/camera2_probe
//   adb shell 'su 0 /data/local/tmp/camera2_probe --list'
//   adb shell 'su 0 /data/local/tmp/camera2_probe --capture 0 1280 720 /data/local/tmp/cam0.jpg'
//   adb shell 'su 0 /data/local/tmp/camera2_probe --yuyv 0 5120 720 /data/local/tmp/cam0_banner.raw'
//
// Notes:
// - --capture uses JPEG output (viewable sample per camera).
// - --yuyv requests HAL_PIXEL_FORMAT_YCbCr_422_I (YUYV/YUY2) to dump the raw
//   four-lane banner on camera 0 (5120x720 on this unit).
// - Does not touch ecarx_avm / evsapp; camera sessions are closed on exit.

#include <android/log.h>
#include <android/native_window.h>
#include <camera/NdkCameraCaptureSession.h>
#include <camera/NdkCameraDevice.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraMetadata.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>
#include <unistd.h>

#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>

#define LOG_TAG "Cam2Probe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_mutex;
std::condition_variable g_cond;
bool g_session_configured = false;

const char* facingName(uint8_t f) {
    switch (f) {
        case ACAMERA_LENS_FACING_FRONT: return "FRONT";
        case ACAMERA_LENS_FACING_BACK: return "BACK";
        case ACAMERA_LENS_FACING_EXTERNAL: return "EXTERNAL";
        default: return "?";
    }
}

const char* hwLevelName(uint8_t l) {
    switch (l) {
        case ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY: return "LEGACY";
        case ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED: return "LIMITED";
        case ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL_FULL: return "FULL";
        case ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL_3: return "LEVEL_3";
        default: return "?";
    }
}

const char* formatName(int32_t f) {
    switch (f) {
        case 33: return "JPEG/BLOB";
        case 34: return "PRIVATE/IMPL";
        case 35: return "YUV_420_888";
        case 20: return "YUY2/YUYV";
        case 32: return "RAW16";
        case 17: return "NV21";
        case 842094169: return "YV12";
        default: return "OTHER";
    }
}

void onDisconnected(void*, ACameraDevice*) {
    LOGE("camera device disconnected");
}

void onError(void*, ACameraDevice*, int error) {
    LOGE("camera device error=%d", error);
}

void onSessionReady(void*, ACameraCaptureSession*) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_session_configured = true;
    g_cond.notify_all();
}

void onSessionActive(void*, ACameraCaptureSession*) {}
void onSessionClosed(void*, ACameraCaptureSession*) {}

bool waitConfigured(int timeout_ms) {
    std::unique_lock<std::mutex> lock(g_mutex);
    return g_cond.wait_for(lock, std::chrono::milliseconds(timeout_ms),
                           [] { return g_session_configured; });
}

void listCameras(ACameraManager* mgr) {
    ACameraIdList* ids = nullptr;
    if (ACameraManager_getCameraIdList(mgr, &ids) != ACAMERA_OK || !ids) {
        LOGE("getCameraIdList failed");
        return;
    }
    LOGI("camera count=%d", ids->numCameras);
    for (int i = 0; i < ids->numCameras; i++) {
        const char* id = ids->cameraIds[i];
        ACameraMetadata* chars = nullptr;
        if (ACameraManager_getCameraCharacteristics(mgr, id, &chars) != ACAMERA_OK || !chars) {
            LOGE("camera %s: getCameraCharacteristics failed", id);
            continue;
        }
        ACameraMetadata_const_entry e;
        LOGI("---------- camera id=%s ----------", id);
        if (ACameraMetadata_getConstEntry(chars, ACAMERA_LENS_FACING, &e) == ACAMERA_OK) {
            LOGI("  lens.facing=%s", facingName(e.data.u8[0]));
        }
        if (ACameraMetadata_getConstEntry(chars, ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL, &e) ==
            ACAMERA_OK) {
            LOGI("  hardware.level=%s", hwLevelName(e.data.u8[0]));
        }
        if (ACameraMetadata_getConstEntry(chars, ACAMERA_SENSOR_INFO_ACTIVE_ARRAY_SIZE, &e) ==
            ACAMERA_OK) {
            LOGI("  sensor.activeArray=(%d,%d %dx%d)", e.data.i32[0], e.data.i32[1],
                 e.data.i32[2], e.data.i32[3]);
        }
        if (ACameraMetadata_getConstEntry(chars, ACAMERA_SENSOR_INFO_PIXEL_ARRAY_SIZE, &e) ==
            ACAMERA_OK) {
            LOGI("  sensor.pixelArray=%dx%d", e.data.i32[0], e.data.i32[1]);
        }
        if (ACameraMetadata_getConstEntry(chars, ACAMERA_SENSOR_INFO_PHYSICAL_SIZE, &e) ==
            ACAMERA_OK) {
            LOGI("  sensor.physical=%.2fx%.2fmm", e.data.f[0], e.data.f[1]);
        }
        if (ACameraMetadata_getConstEntry(chars, ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS,
                                          &e) == ACAMERA_OK) {
            LOGI("  stream.configs=%d", e.count / 4);
            for (uint32_t j = 0; j + 3 < e.count; j += 4) {
                int32_t fmt = e.data.i32[j];
                int32_t w = e.data.i32[j + 1];
                int32_t h = e.data.i32[j + 2];
                int32_t dir = e.data.i32[j + 3];
                if (fmt == 0) continue;  // pair terminator on some HALs
                LOGI("    fmt=%-12s(%d) %dx%d %s", formatName(fmt), fmt, w, h,
                     dir == 0 ? "OUTPUT" : "INPUT");
            }
        }
        ACameraMetadata_free(chars);
    }
    ACameraManager_deleteCameraIdList(ids);
}

bool saveFile(const char* path, const uint8_t* data, size_t size) {
    FILE* f = fopen(path, "wb");
    if (!f) {
        LOGE("open %s failed", path);
        return false;
    }
    size_t wrote = fwrite(data, 1, size, f);
    fclose(f);
    LOGI("saved %s bytes=%zu", path, wrote);
    return wrote == size;
}

// Opens the camera, configures one ImageReader with `format` and captures one frame.
int capture(ACameraManager* mgr, const char* id, int w, int h, int32_t format, const char* path) {
    ACameraDevice* dev = nullptr;
    ACameraDevice_StateCallbacks dev_cb{nullptr, onDisconnected, onError};
    if (ACameraManager_openCamera(mgr, id, &dev_cb, &dev) != ACAMERA_OK || !dev) {
        LOGE("openCamera(%s) failed", id);
        return 1;
    }
    LOGI("openCamera(%s) ok", id);

    AImageReader* reader = nullptr;
    if (AImageReader_new(w, h, format, 4, &reader) != AMEDIA_OK || !reader) {
        LOGE("AImageReader_new(%dx%d fmt=%d) failed", w, h, format);
        ACameraDevice_close(dev);
        return 2;
    }
    ANativeWindow* window = nullptr;
    AImageReader_getWindow(reader, &window);

    ACaptureSessionOutputContainer* outputs = nullptr;
    ACaptureSessionOutputContainer_create(&outputs);
    ACaptureSessionOutput* out = nullptr;
    ACaptureSessionOutput_create(window, &out);
    ACaptureSessionOutputContainer_add(outputs, out);

    ACameraCaptureSession* session = nullptr;
    ACameraCaptureSession_stateCallbacks sess_cb{nullptr, onSessionClosed, onSessionReady,
                                                onSessionActive};
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_session_configured = false;
    }
    if (ACameraDevice_createCaptureSession(dev, outputs, &sess_cb, &session) != ACAMERA_OK ||
        !session) {
        LOGE("createCaptureSession failed");
        return 3;
    }
    if (!waitConfigured(5000)) {
        LOGE("session not configured in 5s");
        return 4;
    }
    LOGI("session configured");

    ACaptureRequest* req = nullptr;
    if (ACameraDevice_createCaptureRequest(dev, TEMPLATE_STILL_CAPTURE, &req) != ACAMERA_OK) {
        LOGE("createCaptureRequest failed");
        return 5;
    }
    ACameraOutputTarget* target = nullptr;
    ACameraOutputTarget_create(window, &target);
    ACaptureRequest_addTarget(req, target);

    if (ACameraCaptureSession_capture(session, nullptr, 1, &req, nullptr) != ACAMERA_OK) {
        LOGE("capture failed");
        return 6;
    }

    AImage* image = nullptr;
    for (int i = 0; i < 50 && !image; i++) {
        if (AImageReader_acquireNextImage(reader, &image) != AMEDIA_OK) {
            image = nullptr;
            usleep(100000);
        }
    }
    if (!image) {
        LOGE("no frame in 5s");
        return 7;
    }

    int32_t width = 0, height = 0, plane_count = 0;
    AImage_getWidth(image, &width);
    AImage_getHeight(image, &height);
    AImage_getNumberOfPlanes(image, &plane_count);
    uint8_t* data = nullptr;
    int32_t len = 0;
    AImage_getPlaneData(image, 0, &data, &len);
    int32_t row_stride = 0;
    AImage_getPlaneRowStride(image, 0, &row_stride);
    LOGI("frame %dx%d planes=%d plane0_len=%d row_stride=%d fmt=%d", width, height, plane_count,
         len, row_stride, format);
    bool ok = data && len > 0 && saveFile(path, data, static_cast<size_t>(len));
    AImage_delete(image);

    ACaptureRequest_removeTarget(req, target);
    ACameraOutputTarget_free(target);
    ACameraCaptureSession_close(session);
    ACaptureSessionOutputContainer_free(outputs);
    ACaptureSessionOutput_free(out);
    AImageReader_delete(reader);
    ACameraDevice_close(dev);
    return ok ? 0 : 8;
}

}  // namespace

int main(int argc, char** argv) {
    ACameraManager* mgr = ACameraManager_create();
    if (!mgr) {
        LOGE("ACameraManager_create failed");
        return 1;
    }
    int rc = 0;
    if (argc >= 2 && strcmp(argv[1], "--list") == 0) {
        listCameras(mgr);
    } else if (argc >= 6 && (strcmp(argv[1], "--capture") == 0 || strcmp(argv[1], "--yuyv") == 0)) {
        bool yuyv = strcmp(argv[1], "--yuyv") == 0;
        const char* id = argv[2];
        int w = atoi(argv[3]);
        int h = atoi(argv[4]);
        const char* path = argv[5];
        rc = capture(mgr, id, w, h, yuyv ? 20 : AIMAGE_FORMAT_JPEG, path);
    } else {
        LOGI("usage: %s --list | --capture <id> <w> <h> <out.jpg> | --yuyv <id> <w> <h> <out.raw>",
             argv[0]);
        rc = 2;
    }
    ACameraManager_delete(mgr);
    LOGI("done rc=%d", rc);
    return rc;
}
