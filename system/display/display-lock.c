#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef DISPLAY_ROOT
#define DISPLAY_ROOT "/data/local/agentos/virtual-display"
#endif

#define DIRECTORY_FLAGS (O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
#define LOCK_FLAGS (O_RDWR | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC)

static bool valid_key(const char *key) {
    size_t length = strlen(key);
    return length && length <= 32 && key[0] >= 'a' && key[0] <= 'z'
            && strspn(key, "abcdefghijklmnopqrstuvwxyz0123456789-") == length;
}

#ifndef DISPLAY_MIGRATION
static int open_lock(int directory, const char *name, int flags) {
    int fd = openat(directory, name, LOCK_FLAGS | flags, 0660);
    if (fd < 0) return -1;
    struct stat st;
    int result = fstat(fd, &st);
    if (result == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1) return fd;
    int error = result < 0 ? errno : EINVAL;
    close(fd);
    errno = error;
    return -1;
}

#endif

#ifdef DISPLAY_MIGRATION
#ifndef DISPLAY_UID
#define DISPLAY_UID 1000
#define DISPLAY_GID 2000
#endif

static bool migrate_fd(int fd, mode_t mode, const char *name) {
    // O_PATH pins even root-owned mode-000 files without DAC override.
    // This procfs link refers to the open inode, independent of entry renames.
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    if (chown(path, DISPLAY_UID, DISPLAY_GID) == 0 && chmod(path, mode) == 0) return true;
    perror(name);
    return false;
}

static bool migrate_slot(int directory) {
    bool ok = migrate_fd(directory, 03770, "screen directory");
    const char *locks[] = {"lifecycle.lock", "host.lock"};
    for (size_t i = 0; i < sizeof(locks) / sizeof(locks[0]); ++i) {
        int fd = openat(directory, locks[i], O_PATH | O_NOFOLLOW | O_CLOEXEC);
        if (fd < 0) {
            if (errno != ENOENT) {
                perror(locks[i]);
                ok = false;
            }
            continue;
        }
        struct stat st;
        if (fstat(fd, &st) < 0 || !S_ISREG(st.st_mode) || st.st_nlink != 1) {
            fprintf(stderr, "%s: expected a regular, single-link lock file\n", locks[i]);
            ok = false;
        } else if (!migrate_fd(fd, 0660, locks[i])) {
            ok = false;
        }
        close(fd);
    }
    return ok;
}

int main(void) {
    int root = open(DISPLAY_ROOT, O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (root < 0) {
        perror(DISPLAY_ROOT);
        return 1;
    }
    bool ok = migrate_slot(root);
    if (mkdirat(root, "screens", 0770) < 0 && errno != EEXIST) {
        perror("mkdir screens");
        return 1;
    }
    int screens = openat(root, "screens", O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (screens < 0 || !migrate_fd(screens, 03770, "screens")) {
        perror("prepare screens");
        return 1;
    }
    int listing = openat(screens, ".", DIRECTORY_FLAGS);
    DIR *entries = listing < 0 ? NULL : fdopendir(listing);
    if (!entries) {
        perror("open screens");
        return 1;
    }
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(entries);
        if (!entry) {
            if (errno) {
                perror("read screens");
                ok = false;
            }
            break;
        }
        if (!valid_key(entry->d_name) || !strcmp(entry->d_name, "default")) continue;
        int slot = openat(screens, entry->d_name, O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (slot < 0) {
            perror(entry->d_name);
            ok = false;
            continue;
        }
        if (!migrate_slot(slot)) ok = false;
        close(slot);
    }
    closedir(entries);
    close(screens);
    close(root);
    return ok ? 0 : 1;
}
#else
int main(int argc, char **argv) {
    if (argc < 3 || !valid_key(argv[1])) return 2;
    int root = open(DISPLAY_ROOT, DIRECTORY_FLAGS);
    if (root < 0) {
        perror(DISPLAY_ROOT);
        return 1;
    }
    umask(0007);
    int slot = root;
    if (strcmp(argv[1], "default")) {
        int screens = openat(root, "screens", DIRECTORY_FLAGS);
        if (screens < 0 || (mkdirat(screens, argv[1], 03770) < 0 && errno != EEXIST)) {
            perror("prepare named screen");
            return 1;
        }
        slot = openat(screens, argv[1], DIRECTORY_FLAGS);
        close(screens);
        if (slot < 0) {
            perror("open named screen");
            return 1;
        }
    }
    int fd = open_lock(slot, "lifecycle.lock", 0);
    if (fd < 0 && errno == ENOENT) {
        fd = open_lock(slot, "lifecycle.lock", O_CREAT | O_EXCL);
        if (fd < 0 && errno == EEXIST) fd = open_lock(slot, "lifecycle.lock", 0);
    }
    if (fd < 0) {
        perror("lifecycle.lock");
        return 1;
    }
    for (int attempts = 0; flock(fd, LOCK_EX | LOCK_NB) < 0; ++attempts) {
        if (errno != EWOULDBLOCK) {
            perror("flock lifecycle.lock");
            return 1;
        }
        if (attempts == 199) {
            fprintf(stderr, "Screen %s lifecycle is busy\n", argv[1]);
            return 1;
        }
        usleep(100000);
    }
    // Keep the lock in the lifecycle process across exec. Its host closes fd 9.
    if (dup2(fd, 9) < 0 || fcntl(9, F_SETFD, 0) < 0) {
        perror("inherit lifecycle lock");
        return 1;
    }
    if (fd != 9) close(fd);
    execv(argv[2], argv + 2);
    perror(argv[2]);
    return 1;
}
#endif
