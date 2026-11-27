// Minimal client for the 23-model AVM hook stream (@evcam_avm).
// Reads the same 40-byte wire protocol as EVCam's EvsRawClient and saves the
// first frame of each camera to /data/local/tmp/stream_cam<id>.raw.
//
// Build:
//   aarch64-linux-android28-clang++ -O2 -fPIE -pie -o avm_stream_test avm_stream_test.cpp
// Run:
//   adb shell 'su -c "/data/local/tmp/avm_stream_test"'

#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

namespace {

constexpr uint32_t kMagic = 0x45564331;
constexpr const char* kSocketName = "evcam_avm";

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

int64_t now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

bool read_all(int fd, void* data, size_t len) {
    auto* p = static_cast<uint8_t*>(data);
    size_t left = len;
    while (left > 0) {
        ssize_t n = recv(fd, p, left, 0);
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

}  // namespace

int main() {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        perror("socket");
        return 1;
    }
    struct timeval tv;
    tv.tv_sec = 3;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, kSocketName, strlen(kSocketName));
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(kSocketName);
    if (connect(fd, reinterpret_cast<struct sockaddr*>(&addr), len) != 0) {
        fprintf(stderr, "connect @%s failed: %s\n", kSocketName, strerror(errno));
        close(fd);
        return 2;
    }
    fprintf(stderr, "connected @%s\n", kSocketName);

    int saved[4] = {0, 0, 0, 0};
    int counts[4] = {0, 0, 0, 0};
    int total = 0;
    int64_t end = now_ms() + 6000;
    while (now_ms() < end) {
        WireHeader h;
        if (!read_all(fd, &h, sizeof(h))) {
            fprintf(stderr, "read header failed: %s\n", strerror(errno));
            break;
        }
        if (h.magic != kMagic || h.size == 0 || h.size > 16 * 1024 * 1024) {
            fprintf(stderr, "bad header magic=0x%x cam=%u %ux%u size=%u\n", h.magic,
                    h.camera_id, h.width, h.height, h.size);
            break;
        }
        uint8_t* data = static_cast<uint8_t*>(malloc(h.size));
        if (!data) break;
        if (!read_all(fd, data, h.size)) {
            free(data);
            break;
        }
        if (h.camera_id < 4) {
            counts[h.camera_id]++;
            if (!saved[h.camera_id]) {
                saved[h.camera_id] = 1;
                char path[96];
                snprintf(path, sizeof(path), "/data/local/tmp/stream_cam%u.raw", h.camera_id);
                FILE* f = fopen(path, "wb");
                if (f) {
                    size_t wrote = fwrite(data, 1, h.size, f);
                    fclose(f);
                    fprintf(stderr, "saved cam%u %ux%u stride=%u size=%u wrote=%zu -> %s\n",
                            h.camera_id, h.width, h.height, h.stride, h.size, wrote, path);
                }
            }
        }
        free(data);
        total++;
    }
    fprintf(stderr, "frames=%d counts=%d/%d/%d/%d\n", total, counts[0], counts[1], counts[2],
            counts[3]);
    close(fd);
    return 0;
}
