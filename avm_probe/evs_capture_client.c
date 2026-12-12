// evs_capture_client.c — capture real EVS frames for the PC replay bench.
//
// Connects to the existing @evcam_evs / @evcam_evs_hook socket, reads the
// 4-lane payload (40-byte header + 2,048,000 B YUYV), composes one 5120x800
// banner, and writes frame_XXX.raw. No HIDL/AOSP deps: plain libc + liblog.
//
// Build: avm_probe/build_evs_capture_client.sh arm64|x86_64
// Usage:
//   evs_capture_client --socket evcam_evs --out /data/local/tmp/evs_capture --frames 30
//
// Notes:
// - Do not pass "EVS2": this tool uses the payload protocol, not SHM.
// - The daemon/hook may have a 200ms send timeout; capture at 10fps source.
// - 30 frames ≈ 246 MB; 50 frames ≈ 410 MB.

#include <android/log.h>

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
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

#define LOG_TAG "EvsCaptureClient"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static const uint32_t MAGIC = 0x45564331u;       // payload frame
static const uint32_t FRAME_MAGIC_SHM = 0x45564332u;
static const uint32_t CAM_W = 1280;
static const uint32_t CAM_H = 800;
static const uint32_t BANNER_W = 5120;
static const uint32_t BANNER_H = 800;
static const size_t BANNER_BYTES = (size_t)BANNER_W * BANNER_H * 2; // 8,192,000
static const size_t CAM_BYTES = (size_t)CAM_W * CAM_H * 2;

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

static volatile sig_atomic_t gRunning = 1;

static void on_signal(int sig) {
    (void)sig;
    gRunning = 0;
}

static int read_full(int fd, void* buf, size_t len) {
    uint8_t* p = (uint8_t*)buf;
    size_t left = len;
    while (left > 0 && gRunning) {
        ssize_t n = read(fd, p, left);
        if (n > 0) {
            p += n;
            left -= (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return -1;
        }
    }
    return left == 0 ? 0 : -1;
}

static int write_full(int fd, const void* buf, size_t len) {
    const uint8_t* p = (const uint8_t*)buf;
    size_t left = len;
    while (left > 0) {
        ssize_t n = write(fd, p, left);
        if (n > 0) {
            p += n;
            left -= (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return -1;
        }
    }
    return 0;
}

static void usage(void) {
    fprintf(stderr,
        "usage: evs_capture_client [options]\n"
        "  --socket NAME   abstract socket name (default evcam_evs)\n"
        "  --out DIR       output directory (default /data/local/tmp/evs_capture)\n"
        "  --frames N      capture N banners (default 30)\n");
}

int main(int argc, char** argv) {
    const char* socketName = "evcam_evs";
    const char* outDir = "/data/local/tmp/evs_capture";
    int frames = 30;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) {
            socketName = argv[++i];
        } else if (strcmp(argv[i], "--out") == 0 && i + 1 < argc) {
            outDir = argv[++i];
        } else if (strcmp(argv[i], "--frames") == 0 && i + 1 < argc) {
            frames = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--help") == 0) {
            usage();
            return 0;
        } else {
            usage();
            return 1;
        }
    }
    if (frames <= 0 || frames > 300) {
        LOGE("invalid --frames %d (1..300)", frames);
        return 1;
    }

    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    mkdir(outDir, 0755);

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        LOGE("socket failed errno=%d", errno);
        return 2;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    if (strlen(socketName) + 1 >= sizeof(addr.sun_path)) {
        LOGE("socket name too long: %s", socketName);
        return 2;
    }
    memcpy(addr.sun_path + 1, socketName, strlen(socketName));
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path)
            + 1 + strlen(socketName));
    if (connect(fd, (struct sockaddr*)&addr, len) != 0) {
        LOGE("connect @%s failed errno=%d", socketName, errno);
        return 3;
    }
    LOGI("connected @%s out=%s frames=%d", socketName, outDir, frames);

    uint8_t* banner = malloc(BANNER_BYTES);
    uint8_t* lane = malloc(CAM_BYTES);
    if (banner == NULL || lane == NULL) {
        LOGE("alloc failed");
        return 4;
    }

    int captured = 0;
    unsigned seen = 0;
    struct timespec lastLog = {0, 0};

    while (gRunning && captured < frames) {
        struct WireHeader h;
        if (read_full(fd, &h, sizeof(h)) != 0) {
            LOGE("read header failed errno=%d", errno);
            break;
        }
        if (h.magic == FRAME_MAGIC_SHM) {
            LOGE("SHM frame received; run client without EVS2 handshake");
            break;
        }
        if (h.magic != MAGIC) {
            LOGE("bad magic 0x%x", h.magic);
            break;
        }
        if (h.camera_id > 3 || h.size == 0 || h.size > CAM_BYTES) {
            LOGE("bad camera=%u size=%u", h.camera_id, h.size);
            break;
        }
        if (read_full(fd, lane, h.size) != 0) {
            LOGE("read payload failed camera=%u size=%u errno=%d",
                 h.camera_id, h.size, errno);
            break;
        }
        // compose banner: camera lane at x = cam*1280, row stride 2560 B
        uint32_t cam = h.camera_id;
        for (uint32_t y = 0; y < CAM_H; y++) {
            memcpy(banner + ((size_t)y * BANNER_W + cam * CAM_W) * 2,
                   lane + (size_t)y * CAM_W * 2, CAM_W * 2);
        }
        seen |= (1u << cam);
        if (seen == 0xFu) {
            char path[512];
            snprintf(path, sizeof(path), "%s/frame_%03d.raw", outDir, captured);
            int out = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0644);
            if (out < 0) {
                LOGE("open out failed path=%s errno=%d", path, errno);
                break;
            }
            int wr = write_full(out, banner, BANNER_BYTES);
            close(out);
            if (wr != 0) {
                LOGE("write out failed path=%s errno=%d", path, errno);
                break;
            }
            captured++;
            seen = 0;
            struct timespec now;
            clock_gettime(CLOCK_MONOTONIC, &now);
            if (captured == 1 || captured % 5 == 0
                    || now.tv_sec != lastLog.tv_sec) {
                lastLog = now;
                LOGI("captured %d/%d frame=%s ts=%llu",
                     captured, frames, path,
                     (unsigned long long)h.timestamp_ns);
            }
        }
    }

    close(fd);
    free(lane);
    free(banner);

    char meta[512];
    snprintf(meta, sizeof(meta), "%s/meta.txt", outDir);
    int mf = open(meta, O_CREAT | O_TRUNC | O_WRONLY, 0644);
    if (mf >= 0) {
        char text[512];
        int n = snprintf(text, sizeof(text),
            "frames=%d\nwidth=%u\nheight=%u\nformat=YUYV\nfps=10\nlayout=banner\n",
            captured, BANNER_W, BANNER_H);
        write_full(mf, text, (size_t)n);
        close(mf);
    }
    LOGI("CAPTURED %d frames -> %s", captured, outDir);
    printf("CAPTURED %d frames -> %s\n", captured, outDir);
    return captured > 0 ? 0 : 5;
}
