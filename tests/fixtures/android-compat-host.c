// Runs android-compat.c on the host. The shim is compiled separately with its libc
// entry points renamed to the ones below, which stand in for musl and the kernel.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#ifndef __APPLE__
#include <sys/syscall.h>
#endif

int shim_execve(const char *, char *const[], char *const[]);
int shim_link(const char *, const char *);
long shim_syscall(long, long, long, long, long, long, long);

static int musl_errno;
static int denied_errno;
static int links;
static int renames;

int *host_errno_location(void) { return &musl_errno; }

static int host_link(const char *oldpath, const char *newpath) {
    ++links;
    if (denied_errno) {
        musl_errno = denied_errno;
        return -1;
    }
    int result = link(oldpath, newpath);
    if (result) musl_errno = errno;
    return result;
}

static int rename_noreplace(const char *oldpath, const char *newpath) {
#ifdef __APPLE__
    return renamex_np(oldpath, newpath, RENAME_EXCL);
#else
    return (int)syscall(SYS_renameat2, -100, oldpath, -100, newpath, 1);
#endif
}

// Accepts only the exact Linux arm64 renameat2(AT_FDCWD, ..., RENAME_NOREPLACE) call.
static long host_syscall(long nr, long a, long b, long c, long d, long e, long f) {
    if (nr != 276 || a != -100 || c != -100 || e != 1 || f != 0) {
        fprintf(stderr, "unexpected syscall %ld\n", nr);
        exit(70);
    }
    ++renames;
    int result = rename_noreplace((const char *)b, (const char *)d);
    if (result) musl_errno = errno;
    return result;
}

static int host_exec(const char *path, char *const args[], char *const envp[]) {
    if (strcmp(path, "/system_ext/bin/taku-acp-run")) return 0;
    if (strcmp(args[0], path) || strcmp(args[1], "--taku-opencode") || strcmp(args[2], "serve") ||
            strcmp(args[3], "--stdio") || strcmp(args[4], "--port") || strcmp(args[5], "0") ||
            args[6] || !envp || strcmp(envp[0], "fixture")) return -1;
    return 1;
}

void *host_dlsym(void *handle, const char *name) {
    if (handle != (void *)-1L) return NULL;
    if (!strcmp(name, "execve")) return (void *)host_exec;
    if (!strcmp(name, "link")) return (void *)host_link;
    if (!strcmp(name, "syscall")) return (void *)host_syscall;
    return NULL;
}

// argv cannot carry a null pointer, so the tests spell it "NULL".
static const char *path_argument(const char *argument) {
    return strcmp(argument, "NULL") ? argument : NULL;
}

int main(int argc, char **argv) {
    long result;
    if (argc == 2 && !strcmp(argv[1], "io-uring")) {
        result = shim_syscall(425, 0, 0, 0, 0, 0, 0);
    } else if (argc == 5 && !strcmp(argv[1], "exec")) {
        if (!strcmp(argv[3], "yes")) setenv("TAKU_OC_PROCESS", "fixture", 1);
        else unsetenv("TAKU_OC_PROCESS");
        char *args[] = {argv[2], "serve", "--stdio", "--port", argv[4], NULL};
        char *env[] = {"fixture", NULL};
        result = shim_execve(argv[2], args, env);
    } else if (argc == 4) {
        denied_errno = atoi(argv[1]);
        result = shim_link(path_argument(argv[2]), path_argument(argv[3]));
    } else {
        return 64;
    }
    printf("%ld %d %d %d\n", result, result ? musl_errno : 0, links, renames);
    return 0;
}
