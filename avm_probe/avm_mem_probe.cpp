// Root probe: snapshot the ecarx_avm camera buffers via /proc/<pid>/mem.
//
// On this Android 9 vendor kernel, dma-buf fds cannot be reopened through
// /proc/<pid>/fd/N (open returns ENXIO), and lseek is unsupported. The AVM does
// mmap its 5120x800 YUYV buffers (anon_inode:dmabuf, 8,192,000 B each), so with
// root + permissive SELinux we can pread those mapped ranges straight from
// /proc/<pid>/mem without injecting or restarting the process.
//
// Build (Windows, NDK 28):
//   aarch64-linux-android28-clang++ -O2 -fPIE -pie -o avm_mem_probe avm_mem_probe.cpp
// Run:
//   adb shell 'su -c "/data/local/tmp/avm_mem_probe 301 /data/local/tmp"'

#include <fcntl.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace {

constexpr unsigned long kMinRegion = 2UL * 1024 * 1024;  // ignore metadata buffers
constexpr int kMaxRegions = 16;

bool readFully(int mem_fd, unsigned long addr, unsigned char* buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = pread(mem_fd, buf + done, len - done, static_cast<off_t>(addr + done));
        if (n <= 0) {
            fprintf(stderr, "pread @0x%lx +%zu failed n=%zd errno=%d (%s)\n", addr + done, done, n,
                    errno, strerror(errno));
            return false;
        }
        done += static_cast<size_t>(n);
    }
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    int pid = argc > 1 ? atoi(argv[1]) : 301;
    const char* outdir = argc > 2 ? argv[2] : "/data/local/tmp";

    char maps_path[64];
    snprintf(maps_path, sizeof(maps_path), "/proc/%d/maps", pid);
    FILE* maps = fopen(maps_path, "re");
    if (!maps) {
        fprintf(stderr, "open %s failed: %s\n", maps_path, strerror(errno));
        return 1;
    }

    char mem_path[64];
    snprintf(mem_path, sizeof(mem_path), "/proc/%d/mem", pid);
    int mem_fd = open(mem_path, O_RDONLY | O_CLOEXEC);
    if (mem_fd < 0) {
        fprintf(stderr, "open %s failed: %s\n", mem_path, strerror(errno));
        fclose(maps);
        return 2;
    }

    char line[512];
    int count = 0;
    while (fgets(line, sizeof(line), maps) && count < kMaxRegions) {
        if (!strstr(line, "anon_inode:dmabuf")) continue;
        unsigned long start = 0;
        unsigned long end = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &start, &end, perms) != 3) continue;
        if (end <= start || end - start < kMinRegion) continue;

        size_t size = static_cast<size_t>(end - start);
        unsigned char* buf = static_cast<unsigned char*>(malloc(size));
        if (!buf) {
            fprintf(stderr, "malloc %zu failed\n", size);
            continue;
        }
        if (!readFully(mem_fd, start, buf, size)) {
            free(buf);
            continue;
        }

        size_t step = size / 4096;
        if (step == 0) step = 1;
        unsigned long long sum = 0;
        unsigned long long nonzero = 0;
        unsigned long long n = 0;
        for (size_t i = 0; i < size; i += step) {
            sum += buf[i];
            if (buf[i] != 0) nonzero++;
            n++;
        }

        char out[160];
        snprintf(out, sizeof(out), "%s/avm_mem_0x%lx_%zu.raw", outdir, start, size);
        FILE* f = fopen(out, "wb");
        if (f) {
            size_t wrote = fwrite(buf, 1, size, f);
            fclose(f);
            fprintf(stderr, "region=0x%lx size=%zu avg=%llu nz=%llu/%llu wrote=%zu %s\n", start, size,
                    n ? sum / n : 0, nonzero, n, wrote, out);
        } else {
            fprintf(stderr, "region=0x%lx size=%zu open %s failed\n", start, size, out);
        }
        free(buf);
        count++;
    }

    close(mem_fd);
    fclose(maps);
    fprintf(stderr, "dumped %d regions\n", count);
    return 0;
}
