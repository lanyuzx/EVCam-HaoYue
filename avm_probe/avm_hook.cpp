// LD_PRELOAD hook for the vendor vision SDK boundary.
// Phase 0: only log the calls and parameter values. Does not copy buffers yet.
//
// Build:
//   aarch64-linux-android30-clang++ -shared -fPIC -O2 -o libavm_hook.so avm_hook.cpp -llog -ldl
// Run:
//   adb push libavm_hook.so /data/local/tmp/
//   stop evsapp; stop evsrenderengine
//   LD_PRELOAD=/data/local/tmp/libavm_hook.so /system/bin/evsrenderengine &
//   # then start evsapp manually or via init, trigger AVM, observe logcat -s AvmHook

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <unistd.h>

#include <cerrno>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>

#define LOG_TAG "AvmHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

typedef int (*set_buffers_fn)(void*, int, int, int, int);
typedef int (*set_input_generic_fn)(void*, int, int, int, int, int);
typedef int (*set_output_fn)(int, int, int, int);
typedef int (*sdk_buffers_fn)(void*);
typedef void* (*bp_get_fn)(void*, int);
typedef void* (*bp_import_fn)(void*);
typedef void* (*sp_pool_fn)(void*);
typedef int (*set_nativewindow_fn)(void*);
typedef int (*set_camera_cb_fn)(void*);
typedef int (*dump_frame_fn)(void*);

static set_buffers_fn g_front, g_back, g_left, g_right;
static set_input_generic_fn g_input_generic;
static set_output_fn g_output;
static sdk_buffers_fn g_sdk_input, g_sdk_output;
static bp_get_fn g_bp_get;
static bp_import_fn g_bp_import;
static sp_pool_fn g_sp_pool;
static set_nativewindow_fn g_nativewindow;
static set_camera_cb_fn g_camera_cb;
static dump_frame_fn g_dump_frame;

static std::atomic<bool> g_dumping(false);
static int g_out_fd = -1;
static int g_out_w = 0;
static int g_out_h = 0;
static int g_out_stride = 0;

static void* dump_output_thread(void*) {
    size_t size = (size_t)g_out_w * (size_t)g_out_h * 4;
    if (size == 0 || g_out_fd < 0) {
        LOGI("dump_output: invalid size/fd (%d x %d, fd=%d)", g_out_w, g_out_h, g_out_fd);
        return nullptr;
    }
    void* base = mmap(nullptr, size, PROT_READ, MAP_SHARED, g_out_fd, 0);
    if (base == MAP_FAILED) {
        LOGI("dump_output: mmap failed fd=%d size=%zu errno=%d", g_out_fd, size, errno);
        return nullptr;
    }
    LOGI("dump_output: mmap OK fd=%d %dx%d stride=%d size=%zu ptr=%p",
         g_out_fd, g_out_w, g_out_h, g_out_stride, size, base);

    for (int i = 0; i < 5; i++) {
        char path[128];
        snprintf(path, sizeof(path), "/data/local/tmp/avm_out_%d.rgba", i);
        FILE* f = fopen(path, "wb");
        if (f) {
            fwrite(base, 1, size, f);
            fclose(f);
            LOGI("dump_output: wrote %s (%zu bytes)", path, size);
        } else {
            LOGI("dump_output: fopen %s failed errno=%d", path, errno);
        }
        usleep(300000);
    }
    munmap(base, size);
    g_dumping = false;
    return nullptr;
}


__attribute__((constructor)) static void hook_loaded() {
    LOGI("libavm_hook loaded pid=%d", getpid());
}

extern "C" int vc_avm_set_input_buffers_camid_front(void* p, int a, int b, int c, int d) {
    if (!g_front) g_front = (set_buffers_fn)dlsym(RTLD_NEXT, "vc_avm_set_input_buffers_camid_front");
    LOGI("input front  p=%p a=%d b=%d c=%d d=%d", p, a, b, c, d);
    return g_front ? g_front(p, a, b, c, d) : -1;
}

extern "C" int vc_avm_set_input_buffers_camid_back(void* p, int a, int b, int c, int d) {
    if (!g_back) g_back = (set_buffers_fn)dlsym(RTLD_NEXT, "vc_avm_set_input_buffers_camid_back");
    LOGI("input back   p=%p a=%d b=%d c=%d d=%d", p, a, b, c, d);
    return g_back ? g_back(p, a, b, c, d) : -1;
}

extern "C" int vc_avm_set_input_buffers_camid_left(void* p, int a, int b, int c, int d) {
    if (!g_left) g_left = (set_buffers_fn)dlsym(RTLD_NEXT, "vc_avm_set_input_buffers_camid_left");
    LOGI("input left   p=%p a=%d b=%d c=%d d=%d", p, a, b, c, d);
    return g_left ? g_left(p, a, b, c, d) : -1;
}

extern "C" int vc_avm_set_input_buffers_camid_right(void* p, int a, int b, int c, int d) {
    if (!g_right) g_right = (set_buffers_fn)dlsym(RTLD_NEXT, "vc_avm_set_input_buffers_camid_right");
    LOGI("input right  p=%p a=%d b=%d c=%d d=%d", p, a, b, c, d);
    return g_right ? g_right(p, a, b, c, d) : -1;
}

extern "C" void* vc_bp_get_buffer(void* stream, int index) {
    if (!g_bp_get) g_bp_get = (bp_get_fn)dlsym(RTLD_NEXT, "vc_bp_get_buffer");
    void* p = g_bp_get ? g_bp_get(stream, index) : nullptr;
    LOGI("vc_bp_get_buffer stream=%p index=%d -> %p", stream, index, p);
    if (p) {
        char path[128];
        snprintf(path, sizeof(path), "/data/local/tmp/buf_%d.bin", index);
        FILE* f = fopen(path, "wb");
        if (f) {
            fwrite(p, 1, 64, f);
            fclose(f);
            LOGI("vc_bp_get_buffer wrote %s", path);
        }
    }
    return p;
}

extern "C" void* vc_bp_import(void* p) {
    if (!g_bp_import) g_bp_import = (bp_import_fn)dlsym(RTLD_NEXT, "vc_bp_import");
    LOGI("vc_bp_import p=%p", p);
    return g_bp_import ? g_bp_import(p) : nullptr;
}

static std::atomic<bool> g_pool_started(false);
static void* g_pool_ptr = nullptr;

static void* pool_dump_thread(void*) {
    usleep(1000000);
    bp_get_fn get = (bp_get_fn)dlsym(RTLD_NEXT, "vc_bp_get_buffer");
    LOGI("pool_dump: pool=%p get=%p", g_pool_ptr, get);
    if (!get || !g_pool_ptr) return nullptr;
    for (int i = 0; i < 8; i++) {
        void* buf = get(g_pool_ptr, i);
        LOGI("pool_dump: pool=%p index=%d -> %p", g_pool_ptr, i, buf);
        if (buf) {
            char path[128];
            snprintf(path, sizeof(path), "/data/local/tmp/bp_%p_%d.bin", g_pool_ptr, i);
            FILE* f = fopen(path, "wb");
            if (f) {
                fwrite(buf, 1, 64, f);
                fclose(f);
                LOGI("pool_dump: wrote %s", path);
            }
        }
    }
    return nullptr;
}

extern "C" void* vc_sp_get_buffer_pool(void* p) {
    if (!g_sp_pool) g_sp_pool = (sp_pool_fn)dlsym(RTLD_NEXT, "vc_sp_get_buffer_pool");
    LOGI("vc_sp_get_buffer_pool p=%p", p);
    if (p && !g_pool_started.exchange(true)) {
        g_pool_ptr = p;
        pthread_t t;
        pthread_create(&t, nullptr, pool_dump_thread, nullptr);
        pthread_detach(t);
    }
    return g_sp_pool ? g_sp_pool(p) : nullptr;
}

extern "C" int avm_sdk_set_input_buffers(void* p) {
    if (!g_sdk_input) g_sdk_input = (sdk_buffers_fn)dlsym(RTLD_NEXT, "avm_sdk_set_input_buffers");
    LOGI("avm_sdk_set_input_buffers p=%p", p);
    if (p) {
        char path[128];
        snprintf(path, sizeof(path), "/data/local/tmp/avm_input_%d.bin", getpid());
        FILE* f = fopen(path, "wb");
        if (f) {
            fwrite(p, 1, 216, f);
            fclose(f);
            LOGI("avm_sdk_set_input_buffers wrote %s", path);
        }
        unsigned char* b = (unsigned char*)p;
        LOGI("input struct[0..63]=%02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x "
             "%02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x "
             "%02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x "
             "%02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x",
             b[0],b[1],b[2],b[3],b[4],b[5],b[6],b[7],b[8],b[9],b[10],b[11],b[12],b[13],b[14],b[15],
             b[16],b[17],b[18],b[19],b[20],b[21],b[22],b[23],b[24],b[25],b[26],b[27],b[28],b[29],b[30],b[31],
             b[32],b[33],b[34],b[35],b[36],b[37],b[38],b[39],b[40],b[41],b[42],b[43],b[44],b[45],b[46],b[47],
             b[48],b[49],b[50],b[51],b[52],b[53],b[54],b[55],b[56],b[57],b[58],b[59],b[60],b[61],b[62],b[63]);
    }
    return g_sdk_input ? g_sdk_input(p) : -1;
}

extern "C" int avm_sdk_set_output_buffers(void* p) {
    if (!g_sdk_output) g_sdk_output = (sdk_buffers_fn)dlsym(RTLD_NEXT, "avm_sdk_set_output_buffers");
    LOGI("avm_sdk_set_output_buffers p=%p", p);
    return g_sdk_output ? g_sdk_output(p) : -1;
}

extern "C" int vc_avm_set_input_buffers(void* p, int count, int cam_id, int w, int h, int fmt) {
    if (!g_input_generic) g_input_generic = (set_input_generic_fn)dlsym(RTLD_NEXT, "vc_avm_set_input_buffers");
    LOGI("input generic p=%p count=%d cam_id=%d w=%d h=%d fmt=%d", p, count, cam_id, w, h, fmt);
    return g_input_generic ? g_input_generic(p, count, cam_id, w, h, fmt) : -1;
}

extern "C" int vc_avm_set_output_buffers(int fd, int w, int h, int stride) {
    if (!g_output) g_output = (set_output_fn)dlsym(RTLD_NEXT, "vc_avm_set_output_buffers");
    LOGI("output fd=%d w=%d h=%d stride=%d", fd, w, h, stride);
    if (fd >= 0 && w > 0 && h > 0 && !g_dumping.exchange(true)) {
        g_out_fd = dup(fd);
        g_out_w = w;
        g_out_h = h;
        g_out_stride = stride;
        pthread_t t;
        pthread_create(&t, nullptr, dump_output_thread, nullptr);
        pthread_detach(t);
    }
    return g_output ? g_output(fd, w, h, stride) : -1;
}

extern "C" int vision_set_nativewindow(void* p) {
    if (!g_nativewindow) g_nativewindow = (set_nativewindow_fn)dlsym(RTLD_NEXT, "vision_set_nativewindow");
    LOGI("nativewindow p=%p", p);
    return g_nativewindow ? g_nativewindow(p) : -1;
}

extern "C" int vision_set_camera_cb(void* p) {
    if (!g_camera_cb) g_camera_cb = (set_camera_cb_fn)dlsym(RTLD_NEXT, "vision_set_camera_cb");
    LOGI("camera_cb    p=%p", p);
    return g_camera_cb ? g_camera_cb(p) : -1;
}

extern "C" int vision_avm_dump_frame(void* p) {
    if (!g_dump_frame) g_dump_frame = (dump_frame_fn)dlsym(RTLD_NEXT, "vision_avm_dump_frame");
    int count = p ? *(int*)p : -1;
    int extra = p ? *((int*)p + 1) : -1;
    LOGI("dump_frame   p=%p count=%d extra=%d", p, count, extra);
    return g_dump_frame ? g_dump_frame(p) : -1;
}
