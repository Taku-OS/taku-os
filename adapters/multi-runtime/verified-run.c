// Verify the private, read-only inode before handing that same fd to the ROM loader.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <openssl/sha.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define LIB "/system_ext/etc/taku-acp"
#define CACHE "/data/user/0/org.taku.acphost/no_backup/acp/"

static int verified_fd(const char *component) {
    FILE *pins = fopen(LIB "/downloads.txt", "re");
    if (!pins) return -1;
    char line[2048], name[32], digest[65];
    size_t size;
    int found = 0;
    while (fgets(line, sizeof(line), pins)) {
        if (sscanf(line, "%31s %64[0-9a-f] %zu", name, digest, &size) == 3 &&
            !strcmp(name, component) && strlen(digest) == 64 && size && size <= 1024UL*1024*1024) {
            found = 1;
            break;
        }
    }
    fclose(pins);
    if (!found) return -1;
    char path[sizeof(CACHE) + 64];
    snprintf(path, sizeof(path), CACHE "%s", digest);
    int src = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (src < 0 || fstat(src, &st) || !S_ISREG(st.st_mode) || st.st_size != (off_t)size) return -1;
    if (st.st_uid != getuid() || (st.st_mode & 0222) || getuid() < 10000) return -1;
    int fd = src;
    if (fcntl(fd, F_SETFD, 0)) return -1;
    unsigned char *data = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (data == MAP_FAILED) return -1;
    unsigned char hash[SHA256_DIGEST_LENGTH];
    if (!SHA256(data, size, hash)) return -1;
    munmap(data, size);
    char hex[65];
    for (size_t i = 0; i < sizeof(hash); ++i) snprintf(hex + 2*i, 3, "%02x", hash[i]);
    return strcmp(hex, digest) ? -1 : fd;
}

int main(int argc, char **argv) {
    int claude = argc > 1 && !strcmp(argv[1], "--taku-claude");
    int opencode = argc > 1 && !strcmp(argv[1], "--taku-opencode");
    int fd = verified_fd(opencode ? "opencode" : claude ? "claude" : "node");
    if (fd < 0) {
        fputs("RUNTIME_INTEGRITY_FAILED\n", stderr);
        return 126;
    }
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    char **args = calloc((size_t)argc + 9, sizeof(*args));
    if (!args) return 126;
    int n = 0;
    args[n++] = "/system_ext/bin/ld-musl";
    args[n++] = "--library-path";
    args[n++] = LIB "/lib";
    args[n++] = "--preload";
    args[n++] = "/system_ext/lib64/libtaku_acp_compat.so";
    args[n++] = path;
    if (!claude && !opencode) {
        args[n++] = "--require";
        args[n++] = LIB "/exec-path.cjs";
    }
    for (int i = (claude || opencode) ? 2 : 1; i < argc; ++i) args[n++] = argv[i];
    execv(args[0], args);
    perror("ACP loader");
    return 126;
}
