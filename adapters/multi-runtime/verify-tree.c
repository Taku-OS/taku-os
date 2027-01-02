// Compare the extracted tree (including unexpected entries and symlink targets)
// with the build-time digest. Native add-ons are links to verified ROM files.
#include <errno.h>
#include <fcntl.h>
#include <fts.h>
#include <limits.h>
#include <openssl/sha.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int by_name(const FTSENT **a, const FTSENT **b) {
    return strcmp((*a)->fts_name, (*b)->fts_name);
}

static int hash_entry(FTSENT *entry, const char *path, SHA256_CTX *tree) {
    unsigned char hash[SHA256_DIGEST_LENGTH];
    char type;
    if (entry->fts_info == FTS_SL) {
        char link[PATH_MAX];
        ssize_t n = readlink(entry->fts_accpath, link, sizeof(link));
        if (n <= 0 || n == (ssize_t)sizeof(link)) return 0;
        SHA256((const unsigned char *)link, n, hash);
        type = 'L';
    } else if (entry->fts_info == FTS_F) {
        int fd = open(entry->fts_accpath, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
        if (fd < 0) return 0;
        struct stat st;
        if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1) {
            close(fd);
            return 0;
        }
        SHA256_CTX file;
        SHA256_Init(&file);
        unsigned char buf[65536];
        ssize_t n;
        while ((n = read(fd, buf, sizeof(buf))) > 0) SHA256_Update(&file, buf, n);
        close(fd);
        if (n < 0) return 0;
        SHA256_Final(hash, &file);
        type = 'F';
    } else if (entry->fts_info == FTS_D) {
        type = 'D';
    } else return 0;
    SHA256_Update(tree, &type, 1);
    SHA256_Update(tree, path, strlen(path) + 1);
    if (type != 'D') SHA256_Update(tree, hash, sizeof(hash));
    return 1;
}

int main(int argc, char **argv) {
    char expected[65];
    int ok;
    if (argc == 3) {
        // The private slot's digest comes from the authenticated release catalog.
        if (strlen(argv[2]) != 64 || strspn(argv[2], "0123456789abcdef") != 64) return 126;
        memcpy(expected, argv[2], sizeof(expected));
    } else {
        if (argc != 2) return 126;
        FILE *pin = fopen("/system_ext/etc/taku-acp/modules.tree", "re");
        if (!pin) return 126;
        ok = fscanf(pin, "%64[0-9a-f]", expected) == 1 && strlen(expected) == 64;
        fclose(pin);
        if (!ok) return 126;
    }

    char *paths[] = {argv[1], NULL};
    FTS *files = fts_open(paths, FTS_PHYSICAL | FTS_NOCHDIR, by_name);
    if (!files) return 126;
    size_t prefix = strlen(argv[1]) + 1;
    SHA256_CTX tree;
    SHA256_Init(&tree);
    for (;;) {
        errno = 0;
        FTSENT *e = fts_read(files);
        if (!e) { ok = errno == 0; break; }
        if (e->fts_info == FTS_DP) continue;
        if (e->fts_level == 0 && e->fts_info == FTS_D) continue;
        if (e->fts_level < 1 || !hash_entry(e, e->fts_path + prefix, &tree)) {
            ok = 0;
            break;
        }
    }
    if (fts_close(files) || !ok) return 126;
    unsigned char digest[SHA256_DIGEST_LENGTH];
    SHA256_Final(digest, &tree);
    char hex[65];
    for (size_t i = 0; i < sizeof(digest); i++) snprintf(hex + 2*i, 3, "%02x", digest[i]);
    return strcmp(hex, expected) ? 126 : 0;
}
