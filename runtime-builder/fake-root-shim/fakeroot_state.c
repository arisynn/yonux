#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define MAX_ENTRIES 4096
#define STATE_MAGIC 0x594f4e58u /* "YONX" */

struct fakeroot_entry {
    uint64_t dev;
    uint64_t ino;
    uint32_t uid;
    uint32_t gid;
    uint32_t mode;
    uint32_t flags; /* bit 0: has uid/gid, bit 1: has mode */
};

struct fakeroot_table {
    uint32_t magic;
    uint32_t count;
    struct fakeroot_entry entries[MAX_ENTRIES];
};

static struct fakeroot_table *g_table = NULL;
static int g_state_fd = -1;

static int (*real_stat_fn)(const char *, struct stat *) = NULL;
static int (*real_lstat_fn)(const char *, struct stat *) = NULL;
static int (*real_fstat_fn)(int, struct stat *) = NULL;
static int (*real_fstatat_fn)(int, const char *, struct stat *, int) = NULL;
static int (*real_xstat_fn)(int, const char *, struct stat *) = NULL;
static int (*real_lxstat_fn)(int, const char *, struct stat *) = NULL;
static int (*real_fxstat_fn)(int, int, struct stat *) = NULL;
static int (*real_fxstatat_fn)(int, int, const char *, struct stat *, int) = NULL;

static void ensure_init(void) {
    if (!real_stat_fn) real_stat_fn = dlsym(RTLD_NEXT, "stat");
    if (!real_lstat_fn) real_lstat_fn = dlsym(RTLD_NEXT, "lstat");
    if (!real_fstat_fn) real_fstat_fn = dlsym(RTLD_NEXT, "fstat");
    if (!real_fstatat_fn) real_fstatat_fn = dlsym(RTLD_NEXT, "fstatat");
    if (!real_xstat_fn) real_xstat_fn = dlsym(RTLD_NEXT, "__xstat");
    if (!real_lxstat_fn) real_lxstat_fn = dlsym(RTLD_NEXT, "__lxstat");
    if (!real_fxstat_fn) real_fxstat_fn = dlsym(RTLD_NEXT, "__fxstat");
    if (!real_fxstatat_fn) real_fxstatat_fn = dlsym(RTLD_NEXT, "__fxstatat");

    if (g_table) return;
    const char *state_path = getenv("FAKEROOT_STATE_FILE");
    if (!state_path || state_path[0] == '\0') {
        state_path = "/data/data/io.yonuxos/files/usr/tmp/fakeroot.state";
    }
    int fd = open(state_path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (fd < 0) return;

    size_t sz = sizeof(struct fakeroot_table);
    struct stat st;
    if (fstat(fd, &st) == 0 && (size_t)st.st_size < sz) {
        if (ftruncate(fd, (off_t)sz) != 0) { close(fd); return; }
    }
    void *ptr = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (ptr == MAP_FAILED) { close(fd); return; }
    g_state_fd = fd;
    g_table = (struct fakeroot_table *)ptr;
    flock(g_state_fd, LOCK_EX);
    if (g_table->magic != STATE_MAGIC) {
        memset(g_table, 0, sz);
        g_table->magic = STATE_MAGIC;
    }
    flock(g_state_fd, LOCK_UN);
}

static void record_entry(uint64_t dev, uint64_t ino, int set_owner, uid_t uid, gid_t gid, int set_mode, mode_t mode) {
    ensure_init();
    if (!g_table || g_state_fd < 0) return;
    flock(g_state_fd, LOCK_EX);
    struct fakeroot_entry *slot = NULL;
    for (uint32_t i = 0; i < g_table->count && i < MAX_ENTRIES; ++i) {
        if (g_table->entries[i].dev == dev && g_table->entries[i].ino == ino) {
            slot = &g_table->entries[i];
            break;
        }
    }
    if (!slot && g_table->count < MAX_ENTRIES) {
        slot = &g_table->entries[g_table->count++];
        slot->dev = dev;
        slot->ino = ino;
        slot->flags = 0;
    }
    if (slot) {
        if (set_owner) {
            if (uid != (uid_t)-1) slot->uid = (uint32_t)uid;
            if (gid != (gid_t)-1) slot->gid = (uint32_t)gid;
            slot->flags |= 1u;
        }
        if (set_mode) {
            slot->mode = (uint32_t)mode;
            slot->flags |= 2u;
        }
    }
    msync(g_table, sizeof(*g_table), MS_SYNC);
    flock(g_state_fd, LOCK_UN);
}

static void apply_entry(struct stat *st) {
    ensure_init();
    if (!g_table || !st || g_state_fd < 0) return;
    flock(g_state_fd, LOCK_SH);
    for (uint32_t i = 0; i < g_table->count && i < MAX_ENTRIES; ++i) {
        struct fakeroot_entry *e = &g_table->entries[i];
        if (e->dev == (uint64_t)st->st_dev && e->ino == (uint64_t)st->st_ino) {
            if (e->flags & 1u) {
                st->st_uid = (uid_t)e->uid;
                st->st_gid = (gid_t)e->gid;
            }
            if (e->flags & 2u) {
                st->st_mode = (st->st_mode & S_IFMT) | ((mode_t)e->mode & ~S_IFMT);
            }
            break;
        }
    }
    flock(g_state_fd, LOCK_UN);
}

/* Virtual UID 0 strictly inside this process env; kernel still enforces Android sandbox */
uid_t getuid(void)  { return 0; }
uid_t geteuid(void) { return 0; }
gid_t getgid(void)  { return 0; }
gid_t getegid(void) { return 0; }

int chown(const char *path, uid_t owner, gid_t group) {
    ensure_init();
    struct stat st;
    if ((real_stat_fn ? real_stat_fn(path, &st) : -1) != 0) return -1;
    record_entry((uint64_t)st.st_dev, (uint64_t)st.st_ino, 1, owner, group, 0, 0);
    return 0;
}

int lchown(const char *path, uid_t owner, gid_t group) {
    ensure_init();
    struct stat st;
    if ((real_lstat_fn ? real_lstat_fn(path, &st) : -1) != 0) return -1;
    record_entry((uint64_t)st.st_dev, (uint64_t)st.st_ino, 1, owner, group, 0, 0);
    return 0;
}

int fchown(int fd, uid_t owner, gid_t group) {
    ensure_init();
    struct stat st;
    if ((real_fstat_fn ? real_fstat_fn(fd, &st) : -1) != 0) return -1;
    record_entry((uint64_t)st.st_dev, (uint64_t)st.st_ino, 1, owner, group, 0, 0);
    return 0;
}

int fchownat(int dirfd, const char *path, uid_t owner, gid_t group, int flags) {
    ensure_init();
    struct stat st;
    if ((real_fstatat_fn ? real_fstatat_fn(dirfd, path, &st, flags) : -1) != 0) return -1;
    record_entry((uint64_t)st.st_dev, (uint64_t)st.st_ino, 1, owner, group, 0, 0);
    return 0;
}

int chmod(const char *path, mode_t mode) {
    ensure_init();
    struct stat st;
    if ((real_stat_fn ? real_stat_fn(path, &st) : -1) != 0) return -1;
    record_entry((uint64_t)st.st_dev, (uint64_t)st.st_ino, 0, 0, 0, 1, mode);
    return 0;
}

int fchmod(int fd, mode_t mode) {
    ensure_init();
    struct stat st;
    if ((real_fstat_fn ? real_fstat_fn(fd, &st) : -1) != 0) return -1;
    record_entry((uint64_t)st.st_dev, (uint64_t)st.st_ino, 0, 0, 0, 1, mode);
    return 0;
}

int stat(const char *path, struct stat *buf) {
    ensure_init();
    int rc = real_stat_fn ? real_stat_fn(path, buf) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int lstat(const char *path, struct stat *buf) {
    ensure_init();
    int rc = real_lstat_fn ? real_lstat_fn(path, buf) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int fstat(int fd, struct stat *buf) {
    ensure_init();
    int rc = real_fstat_fn ? real_fstat_fn(fd, buf) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int fstatat(int dirfd, const char *path, struct stat *buf, int flags) {
    ensure_init();
    int rc = real_fstatat_fn ? real_fstatat_fn(dirfd, path, buf, flags) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int __xstat(int ver, const char *path, struct stat *buf) {
    ensure_init();
    int rc = real_xstat_fn ? real_xstat_fn(ver, path, buf) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int __lxstat(int ver, const char *path, struct stat *buf) {
    ensure_init();
    int rc = real_lxstat_fn ? real_lxstat_fn(ver, path, buf) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int __fxstat(int ver, int fd, struct stat *buf) {
    ensure_init();
    int rc = real_fxstat_fn ? real_fxstat_fn(ver, fd, buf) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}

int __fxstatat(int ver, int dirfd, const char *path, struct stat *buf, int flags) {
    ensure_init();
    int rc = real_fxstatat_fn ? real_fxstatat_fn(ver, dirfd, path, buf, flags) : -1;
    if (rc == 0) apply_entry(buf);
    return rc;
}
