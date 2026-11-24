/* E4I shell-only scratch capability probe, no Plump package/data access.
 * Build with Android NDK and run only in a fresh /data/local/tmp/plump-e4i-*.
 * No hole punching, reclamation, rename, or deletion of existing files.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <linux/fs.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

enum { IMAGE_BYTES = 8 * 1024 * 1024, PAGE_BYTES = 4096 };

static void must(int ok, const char *what) {
    if (!ok) { perror(what); exit(1); }
}

static int create(const char *name) {
    int fd = open(name, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    must(fd >= 0, name);
    return fd;
}

static void report(int fd, const char *name) {
    struct stat s;
    must(fsync(fd) == 0 && fstat(fd, &s) == 0, "sync/stat");
    printf("FILE %s logical=%jd allocated=%jd\n", name,
           (intmax_t)s.st_size, (intmax_t)s.st_blocks * 512);
}

static uint64_t ms(void) {
    struct timespec t;
    must(clock_gettime(CLOCK_MONOTONIC, &t) == 0, "clock");
    return (uint64_t)t.tv_sec * 1000 + (uint64_t)t.tv_nsec / 1000000;
}

int main(void) {
    char cwd[4096];
    must(getcwd(cwd, sizeof cwd) != NULL, "getcwd");
    const char prefix[] = "/data/local/tmp/plump-e4i-";
    if (strncmp(cwd, prefix, sizeof prefix - 1) != 0 ||
        !cwd[sizeof prefix - 1] || strchr(cwd + sizeof prefix - 1, '/') != NULL) {
        fputs("Refusing non-scratch cwd\n", stderr); return 2;
    }
    unsigned char page[PAGE_BYTES];
    for (size_t i = 0; i < sizeof page; ++i) page[i] = (unsigned char)(i % 251 + 1);
    int src = create("sparse.img");
    must(ftruncate(src, IMAGE_BYTES) == 0, "ftruncate");
    report(src, "sparse-empty");
    must(pwrite(src, page, sizeof page, IMAGE_BYTES / 2) == sizeof page, "pwrite");
    report(src, "sparse-written");
    errno = 0;
    off_t first_data = lseek(src, 0, SEEK_DATA);
    int data_error = errno;
    errno = 0;
    off_t first_hole = lseek(src, IMAGE_BYTES / 2, SEEK_HOLE);
    printf("SEEK_DATA first=%jd errno=%d SEEK_HOLE after_data=%jd errno=%d\n",
           (intmax_t)first_data, data_error, (intmax_t)first_hole, errno);

    int dense = create("dense.img");
    uint64_t start = ms();
    for (off_t off = 0; off < IMAGE_BYTES; off += PAGE_BYTES) {
        must(pread(src, page, sizeof page, off) == sizeof page, "read");
        must(pwrite(dense, page, sizeof page, off) == sizeof page, "write");
    }
    report(dense, "dense");
    printf("DENSE_COPY_MS=%" PRIu64 "\n", ms() - start);
    int allocated = create("preallocated.img");
    start = ms();
    int allocation_error = posix_fallocate(allocated, 0, IMAGE_BYTES);
    printf("POSIX_FALLOCATE errno=%d elapsed_ms=%" PRIu64 "\n",
           allocation_error, ms() - start);
    report(allocated, "preallocated");

    int clone = create("clone.img");
    start = ms();
    errno = 0;
    int result = ioctl(clone, FICLONE, src);
    int clone_error = errno;
    printf("FICLONE rc=%d errno=%d elapsed_ms=%" PRIu64 "\n",
           result, clone_error, ms() - start);
    report(clone, "clone");
    if (result == 0) {
        memset(page, 0xa5, sizeof page);
        must(pwrite(clone, page, sizeof page, 0) == sizeof page, "clone write");
        report(clone, "clone-mutated");
        must(pread(src, page, sizeof page, 0) == sizeof page, "source read");
        for (size_t i = 0; i < sizeof page; ++i) must(page[i] == 0, "source isolation");
        puts("CLONE_SOURCE_ISOLATED");
    }
    must(close(clone) == 0 && close(allocated) == 0 &&
         close(dense) == 0 && close(src) == 0, "close");
    puts("E4I_SHELL_FILESYSTEM_PROBE_COMPLETE");
    return 0;
}
