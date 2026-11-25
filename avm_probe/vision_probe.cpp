// Root probe: load the car's vendor vision/AVM libraries and resolve the
// symbols we need for raw four-camera capture. Does not call any camera API.
//
// Build:
//   aarch64-linux-android30-clang++ -O2 -fPIE -pie -o vision_probe vision_probe.cpp -llog -ldl
// Push:
//   adb push vision_probe /data/local/tmp/ && adb shell chmod 755 /data/local/tmp/vision_probe
// Run:
//   adb shell /data/local/tmp/vision_probe

#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#define LOG_TAG "VisionProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct LibSpec {
    const char* name;
    std::vector<const char*> symbols;
};

int main() {
    LOGI("vision_probe start, pid=%d", getpid());

    std::vector<LibSpec> libs = {
        {"libvision_sdk.so", {
            "vision_init", "vision_start", "vision_stop", "vision_deinit",
            "vision_lib_load", "vision_set_camera_cb", "vision_set_nativewindow",
            "vision_avm_dump_frame", "vision_get_egl_context_info",
            "vision_set_config", "vision_set_config_data",
            "vision_app_start", "vision_app_stop",
            "vc_avm_set_input_buffers", "vc_avm_set_input_buffers_camid_front",
            "vc_avm_set_input_buffers_camid_back", "vc_avm_set_input_buffers_camid_left",
            "vc_avm_set_input_buffers_camid_right", "vc_avm_enqueue_input_buffer",
            "vc_avm_set_input_buffer_dequeue_cb", "vc_avm_set_output_buffer_dequeue_cb",
            "vc_avm_set_output_buffers",
        }},
        {"libavm_sdk.so", {
            "avm_set_layout", "get_camera_intrinsic", "parse_camera_param",
        }},
        {"libvc_avm.so", {
            "svm_mms_init", "svm_display_init", "svm_event_process",
            "svm_get_camera_state", "svm_set_camera_state", "svm_set_layout",
            "set_dump_merged_flag", "get_dump_merged_flag",
            "set_dump_svm_flag", "get_dump_svm_flag", "dumpfile",
            "renderAvmVideoFBOBuffer_Texture_BigBuff",
        }},
        {"libvideocat.so", {}},
    };

    for (const auto& spec : libs) {
        LOGI("========== %s ==========", spec.name);
        dlerror();
        void* handle = dlopen(spec.name, RTLD_NOW | RTLD_GLOBAL);
        if (!handle) {
            LOGE("dlopen(%s) failed: %s", spec.name, dlerror());
            continue;
        }
        LOGI("dlopen(%s) OK handle=%p", spec.name, handle);
        for (const char* sym : spec.symbols) {
            dlerror();
            void* addr = dlsym(handle, sym);
            const char* err = dlerror();
            if (addr) {
                LOGI("  %-48s = %p", sym, addr);
            } else {
                LOGI("  %-48s NOT FOUND (%s)", sym, err ? err : "?");
            }
        }
    }

    // Also try libavm_sdk C++ exported mangled names.
    void* avm = dlopen("libavm_sdk.so", RTLD_NOW | RTLD_GLOBAL);
    if (avm) {
        void* p = dlsym(avm, "_ZN11sdk_manager8init_sdkE");
        LOGI("sdk_manager::init_sdk (short mangled) = %p", p);
    }

    LOGI("vision_probe done");
    return 0;
}
