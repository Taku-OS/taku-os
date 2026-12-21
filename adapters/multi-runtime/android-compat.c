// The Linux builds probe io_uring at startup. Android apps cannot call
// io_uring_setup (SIGSYS rather than ENOSYS). Tell libuv to use epoll.
// Loaded only by the ROM's arm64 musl loader, never by Android's linker.
// Freestanding arm64 Linux/musl ABI. Do not import Android's libc or libdl.
#ifndef __aarch64__
#error "The ACP shim is only for Linux arm64"
#endif
#define IO_URING_SETUP_NR 425
#define ENOSYS 38
#define RTLD_NEXT ((void *)-1L)
extern void *dlsym(void *, const char *);

extern int *__errno_location(void);
typedef long (*syscall_fn)(long, long, long, long, long, long, long);
long syscall(long, long, long, long, long, long, long);
long syscall(long nr, long a, long b, long c, long d, long e, long f) {
    if (nr == IO_URING_SETUP_NR) {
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
