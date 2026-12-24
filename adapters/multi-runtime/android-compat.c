// The Linux builds probe io_uring at startup. Android apps cannot call
// io_uring_setup (SIGSYS rather than ENOSYS). Tell libuv to use epoll.
// Android SELinux also forbids priv_app to hard-link files, which DSH uses to
// publish session logs. Publish those with an atomic no-replace rename.
// Loaded only by the ROM's arm64 musl loader, never by Android's linker.
// Freestanding arm64 Linux/musl ABI. Do not import Android's libc or libdl.
#ifndef __aarch64__
#error "The ACP shim is only for Linux arm64"
#endif
#define IO_URING_SETUP_NR 425
#define RENAMEAT2_NR 276
#define AT_FDCWD (-100L)
#define RENAME_NOREPLACE 1L
#define EPERM 1
#define EACCES 13
#define ENOSYS 38
#define NULL ((void *)0)
#define RTLD_NEXT ((void *)-1L)
extern void *dlsym(void *, const char *);
extern int memcmp(const void *, const void *, unsigned long);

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

// OpenCode resolves its standalone server executable through /proc/self/exe.
// Under musl that is the loader. Route only this pinned invocation back through
// the verifier so the child opens and checks its own descriptor before launch.
extern int strcmp(const char *, const char *);
extern char *getenv(const char *);
typedef int (*exec_fn)(const char *, char *const[], char *const[]);
int execve(const char *path, char *const argv[], char *const envp[]) {
    exec_fn next = (exec_fn)dlsym(RTLD_NEXT, "execve");
    if (!next) {
        *__errno_location() = ENOSYS;
        return -1;
    }
    if (path && (!strcmp(path, "/system_ext/bin/ld-musl") || !strcmp(path, "/system/system_ext/bin/ld-musl")) &&
            argv && argv[0] && argv[1] && !strcmp(argv[1], "serve") &&
            argv[2] && !strcmp(argv[2], "--stdio") && argv[3] && !strcmp(argv[3], "--port") &&
            argv[4] && !strcmp(argv[4], "0") && !argv[5] && getenv("TAKU_OC_PROCESS")) {
        char *args[] = {"/system_ext/bin/taku-acp-run", "--taku-opencode", "serve", "--stdio", "--port", "0", NULL};
        return next(args[0], args, envp);
    }
    return next(path, argv, envp);
}

static const char *base_name(const char *path) {
    const char *name = path;
    for (; *path; ++path) {
        if (*path == '/') name = path + 1;
    }
    return name;
}

static int consume(const char **cursor, const char *literal) {
    const char *p = *cursor;
    while (*literal) {
        if (*p++ != *literal++) return 0;
    }
    *cursor = p;
    return 1;
}

static int consume_hex(const char **cursor, int digits) {
    const char *p = *cursor;
    for (; digits; --digits, ++p) {
        if (!((*p >= '0' && *p <= '9') || (*p >= 'a' && *p <= 'f'))) return 0;
    }
    *cursor = p;
    return 1;
}

// Whether the directory part of path, which ends where name begins, is absolute and
// has no empty, "." or ".." component.
static int has_normalized_directory(const char *path, const char *name) {
    if (*path != '/') return 0;
    for (const char *component = path + 1; component != name;) {
        const char *end = component;
        while (*end != '/') ++end;
        long length = end - component;
        if (length == 0 || (length == 1 && component[0] == '.') ||
            (length == 2 && component[0] == '.' && component[1] == '.')) return 0;
        component = end + 1;
    }
    return 1;
}

// dsh-session-persistence-jsonl links a synced stage to the log beside it, then
// removes the stage and tolerates its absence. Only there is a rename equivalent:
//   new session: session.vN.jsonl[.zstd].<12 hex>.tmp
//   migration:   session.migration.<16 hex>.jsonl[.zstd].tmp
//   both to:     session.vN.jsonl[.zstd]
// The session root is not checked: DSH derives it from HOME, DSH_HOME or its own
// profile configuration, so no fixed prefix here would reliably match it.
static int is_dsh_session_publish(const char *stage, const char *log) {
    if (stage == NULL || log == NULL) return 0;
    const char *stage_name = base_name(stage);
    const char *log_name = base_name(log);
    unsigned long directory = (unsigned long)(log_name - log);
    if (!has_normalized_directory(log, log_name) ||
        (unsigned long)(stage_name - stage) != directory ||
        memcmp(stage, log, directory)) return 0;

    const char *p = log_name;
    if (!consume(&p, "session.v") || *p < '1' || *p > '9') return 0;
    while (*p >= '0' && *p <= '9') ++p;
    const char *encoding = p;
    if (!consume(&p, ".jsonl")) return 0;
    consume(&p, ".zstd");
    if (*p) return 0;

    p = stage_name;
    if (consume(&p, "session.migration.")) {
        if (!consume_hex(&p, 16) || !consume(&p, encoding)) return 0;
    } else if (!consume(&p, log_name) || !consume(&p, ".") || !consume_hex(&p, 12)) {
        return 0;
    }
    return consume(&p, ".tmp") && !*p;
}

typedef int (*link_fn)(const char *, const char *);
int link(const char *, const char *);
int link(const char *oldpath, const char *newpath) {
    link_fn next = (link_fn)dlsym(RTLD_NEXT, "link");
    if (!next) {
        *__errno_location() = ENOSYS;
        return -1;
    }
    int result = next(oldpath, newpath);
    if (!result) return 0;
    // The kernel can deny one path before it rejects a null pointer for the other.
    if (oldpath == NULL || newpath == NULL) return result;
    int error = *__errno_location();
    if ((error != EACCES && error != EPERM) || !is_dsh_session_publish(oldpath, newpath)) return result;
    // Like link(), RENAME_NOREPLACE fails with EEXIST instead of replacing the log.
    return (int)syscall(RENAMEAT2_NR, AT_FDCWD, (long)oldpath, AT_FDCWD, (long)newpath, RENAME_NOREPLACE, 0);
}
