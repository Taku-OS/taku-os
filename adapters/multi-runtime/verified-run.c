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
    char digest[65], path[512];
    size_t size = 0;
    const char *slot = getenv("TAKU_RUNTIME_SLOT");
    if (slot) {
        // Same unprivileged UID as the process invoking the launcher. A child can neither
        // select a path outside its runtime nor ask the broker to execute on its behalf.
        const char *id = getenv("TAKU_RUNTIME_ID");
        if (!id) return -1;
        const char *key;
        if (!strcmp(component, "node") && (!strcmp(id, "dsh") || !strcmp(id, "claude"))) key = "TAKU_NODE_SHA256";
        else if (!strcmp(component, "claude") && !strcmp(id, "claude")) key = "TAKU_CLAUDE_SHA256";
        else if (!strcmp(component, "opencode") && !strcmp(id, "opencode") && getuid() >= 10000) key = "TAKU_OPENCODE_SHA256";
        else if (!strcmp(component, "agy") && !strcmp(id, "agy") && getuid() >= 10000) key = "TAKU_AGY_SHA256";
        else return -1;
        const char *hash = getenv(key);
        const char *hex = "0123456789abcdef";
        if (!hash ||
            strlen(slot) != 64 || strspn(slot, hex) != 64 || strlen(hash) != 64 || strspn(hash, hex) != 64) return -1;
        memcpy(digest, hash, sizeof(digest));
        const char *base = getuid() >= 10000 ? "/data/user/0/org.taku.acphost/no_backup" : "/data/local/agentos";
        snprintf(path, sizeof(path), "%s/runtime-updates/%s/%s/%s", base, id, slot, component);
    } else if (!strcmp(component, "agy")) {
        if (getuid() < 10000) return -1;
        // Independent pin for the extracted Android executable, not the .tar.gz hash.
        FILE *pins = fopen(LIB "/agy.txt", "re");
        if (!pins) return -1;
        int ok = fscanf(pins, "agy.tar.gz %*64[0-9a-f] %*s %*s %64[0-9a-f] %zu ", digest, &size) == 2 &&
            fgetc(pins) == EOF && !ferror(pins) && strlen(digest) == 64 && size && size <= 1024UL*1024*1024;
        fclose(pins);
        if (!ok) return -1;
        snprintf(path, sizeof(path), CACHE "agy-%s", digest);
    } else {
        if (getuid() < 10000) return -1;
        FILE *pins = fopen(LIB "/downloads.txt", "re");
        if (!pins && errno == ENOENT && !strcmp(component, "opencode"))
            pins = fopen(LIB "/opencode.txt", "re");
        if (!pins) return -1;
        char line[2048], name[32];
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
        snprintf(path, sizeof(path), CACHE "%s", digest);
    }
    int src = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (src < 0 || fstat(src, &st) || !S_ISREG(st.st_mode) || (size && st.st_size != (off_t)size)) return -1;
    if (st.st_uid != getuid() || (st.st_mode & 0222) || st.st_nlink != 1 ||
        st.st_size <= 0 || st.st_size > 1024L*1024*1024) return -1;
    size = (size_t)st.st_size;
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
    int agy = argc > 1 && !strcmp(argv[1], "--taku-agy");
    if (agy && argc != 3) return 126;
    int fd = verified_fd(agy ? "agy" : opencode ? "opencode" : claude ? "claude" : "node");
    if (fd < 0) {
        fputs("RUNTIME_INTEGRITY_FAILED\n", stderr);
        return 126;
    }
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    if (agy) {
        // Pass the same verified read-only descriptor to the Android loader.
        const char *loader = "/system/bin/linker64";
        if (!strcmp(argv[2], "start")) execl(loader, loader, path, "acp", (char *)NULL);
        else if (!strcmp(argv[2], "login")) execl(loader, loader, path, "login", "--no-browser", (char *)NULL);
        else if (!strcmp(argv[2], "status")) execl(loader, loader, path, "login", "--status", (char *)NULL);
        else if (!strcmp(argv[2], "logout")) execl(loader, loader, path, "logout", (char *)NULL);
        else if (!strcmp(argv[2], "--version")) execl(loader, loader, path, "--version", (char *)NULL);
        return 126;
    }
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
