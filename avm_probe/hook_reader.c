// Minimal client for the evsrenderengine frame-tap socket.
// Usage: hook_reader [seconds] [socket-name]
// Prints per-second frame counts per camera; exits after the given seconds.
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <stdint.h>
#include <time.h>

#pragma pack(push, 1)
struct WireHeader {
    uint32_t magic, camera_id, width, height, format, stride, size, flags;
    uint64_t timestamp_ns;
};
#pragma pack(pop)

static double now_s(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

int main(int argc, char **argv) {
    int seconds = argc > 1 ? atoi(argv[1]) : 20;
    const char *name = argc > 2 ? argv[2] : "evcam_evs_hook";
    if (seconds <= 0) seconds = 20;

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) { perror("socket"); return 1; }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(name) + 1 >= sizeof(addr.sun_path)) {
        fprintf(stderr, "socket name too long\n");
        return 1;
    }
    addr.sun_path[0] = 0;
    memcpy(addr.sun_path + 1, name, strlen(name));
    if (connect(fd, (struct sockaddr *)&addr,
                offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name)) != 0) {
        printf("connect @%s failed errno=%d (%s)\n", name, errno, strerror(errno));
        return 2;
    }
    printf("connected @%s\n", name);

    unsigned long counts[8] = {0};
    unsigned long last[8] = {0};
    double start = now_s(), last_print = start;
    unsigned char *buf = malloc(8 * 1024 * 1024);
    if (buf == NULL) return 1;
    while (now_s() - start < seconds) {
        struct WireHeader h;
        size_t got = 0;
        while (got < sizeof(h)) {
            ssize_t n = read(fd, (char *)&h + got, sizeof(h) - got);
            if (n <= 0) {
                printf("read header failed n=%zd errno=%d\n", n, errno);
                return 3;
            }
            got += n;
        }
        if (h.magic != 0x45564331u) {
            printf("bad magic 0x%x\n", h.magic);
            return 4;
        }
        size_t left = h.size;
        while (left > 0) {
            size_t chunk = left > 1024 * 1024 ? 1024 * 1024 : left;
            ssize_t n = read(fd, buf, chunk);
            if (n <= 0) {
                printf("read payload failed n=%zd errno=%d\n", n, errno);
                return 5;
            }
            left -= (size_t)n;
        }
        if (h.camera_id < 8) counts[h.camera_id]++;

        double t = now_s();
        if (t - last_print >= 1.0) {
            printf("t=%.0fs", t - start);
            for (int i = 0; i < 4; i++) {
                printf(" cam%d=%lu(+%lu)", i, counts[i], counts[i] - last[i]);
                last[i] = counts[i];
            }
            printf(" last=%ux%u stride=%u size=%u\n", h.width, h.height,
                   h.stride, h.size);
            fflush(stdout);
            last_print = t;
        }
    }
    printf("done");
    for (int i = 0; i < 4; i++) printf(" cam%d=%lu", i, counts[i]);
    printf("\n");
    return 0;
}
