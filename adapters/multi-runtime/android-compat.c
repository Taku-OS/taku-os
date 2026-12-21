// The Linux builds probe io_uring at startup. Android apps cannot call
// io_uring_setup (SIGSYS rather than ENOSYS). Tell libuv to use epoll.
// Loaded only by the ROM's arm64 musl loader, never by Android's linker.
#include <asm/unistd.h>
#include <errno.h>
#include <dlfcn.h>

extern int *__errno_location(void);
typedef long (*syscall_fn)(long, long, long, long, long, long, long);
long syscall(long nr, long a, long b, long c, long d, long e, long f) {
    if (nr == __NR_io_uring_setup) {
        *__errno_location() = ENOSYS;
        return -1;
    }
    syscall_fn next = (syscall_fn)dlsym(RTLD_NEXT, "syscall");
    if (!next) {
        *__errno_location() = ENOSYS;
        return -1;
    }
    return next(nr, a, b, c, d, e, f);
}
