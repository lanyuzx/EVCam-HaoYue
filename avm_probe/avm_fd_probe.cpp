// Root probe: dump dmabuf fds of the running ecarx_avm process without
// injecting into it. The vendor AVM maps its four 1280x800 YUYV camera
// buffers (and 5120x800 banner) as anon_inode:dmabuf; /proc/<pid>/fd/N can be
// reopened+mmap'ed by root on this permissive user-build kernel, which lets us
// snapshot live frames read-only.
//
// Build (Windows, NDK 28):
//   aarch64-linux-android28-clang++ -O2 -fPIE -pie -o avm_fd_probe avm_fd_probe.cpp
// Run:
//   adb shell 'su -c "/data/local/tmp/avm_fd_probe 301 45 /data/local/tmp"'

#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace {

const off_t kCandidateSizes[] = {
    8192000,   // 5120x800 YUYV (4-lane banner, 2 B/px)
    8196096,   // 5120x800 + 4 KiB, seen on the EVS unit
    7372800,   // 5120x720 YUYV (Camera2 stream)
    4096000,   // 2560x800 or stride-aligned single lane
    2764800,   // 1920x720 YUYV
    2048000,   // 1280x800 YUYV
    0,
};

void dumpOne(int pid, int fd_num, const char* outdir) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/fd/%d", pid, fd_num);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        if (fd_num >= 10) {
            fprintf(stderr, "fd=%d open failed errno=%d (%s)\n", fd_num, errno, strerror(errno));
        }
        return;
    }

    struct stat st {};
    off_t fstat_size = (fstat(fd, &st) == 0) ? st.st_size : -1;
    errno = 0;
    off_t lseek_size = lseek(fd, 0, SEEK_END);

    off_t size = 0;
    if (fstat_size > 0) {
        size = fstat_size;
    } else if (lseek_size > 0) {
        size = lseek_size;
    }

    void* base = nullptr;
    off_t mapped = 0;
    if (size >= 1024 * 1024) {
        base = mmap(nullptr, static_cast<size_t>(size), PROT_READ, MAP_SHARED, fd, 0);
        if (base != MAP_FAILED) {
            mapped = size;
        } else {
            base = nullptr;
        }
    }
    if (!base) {
        // dma-buf has no size; try known buffer sizes from /proc/<pid>/maps.
        for (int i = 0; kCandidateSizes[i] > 0; i++) {
            errno = 0;
            void* p = mmap(nullptr, static_cast<size_t>(kCandidateSizes[i]), PROT_READ, MAP_SHARED,
                           fd, 0);
            if (p != MAP_FAILED) {
                base = p;
                mapped = kCandidateSizes[i];
                break;
            }
        }
    }

    fprintf(stderr, "fd=%d fstat=%lld lseek=%lld mapped=%lld\n", fd_num,
            static_cast<long long>(fstat_size), static_cast<long long>(lseek_size),
            static_cast<long long>(mapped));

    if (base && mapped > 0) {
        size_t samples = 4096;
        size_t step = static_cast<size_t>(mapped) / samples;
        if (step == 0) step = 1;
        unsigned long long sum = 0;
        unsigned long long nonzero = 0;
        unsigned long long count = 0;
        const auto* bytes = static_cast<const unsigned char*>(base);
        for (size_t i = 0; i < static_cast<size_t>(mapped); i += step) {
            sum += bytes[i];
            if (bytes[i] != 0) nonzero++;
            count++;
        }
        char out[160];
        snprintf(out, sizeof(out), "%s/avm_fd_%d_%lld.raw", outdir, fd_num,
                 static_cast<long long>(mapped));
        FILE* f = fopen(out, "wb");
        if (f) {
            size_t wrote = fwrite(base, 1, static_cast<size_t>(mapped), f);
            fclose(f);
            fprintf(stderr, "fd=%d avg=%llu nz=%llu/%llu wrote=%zu -> %s\n", fd_num,
                    count ? sum / count : 0, nonzero, count, wrote, out);
        }
        munmap(base, static_cast<size_t>(mapped));
    }
    close(fd);
}

}  // namespace

int main(int argc, char** argv) {
    int pid = argc > 1 ? atoi(argv[1]) : 301;
    int max_fd = argc > 2 ? atoi(argv[2]) : 80;
    const char* outdir = argc > 3 ? argv[3] : "/data/local/tmp";

    for (int n = 0; n <= max_fd; n++) {
        dumpOne(pid, n, outdir);
    }
    return 0;
}
