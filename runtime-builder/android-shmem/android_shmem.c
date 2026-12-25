#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef __ANDROID__
#include <sys/types.h>
typedef int key_t;
#ifndef IPC_PRIVATE
#define IPC_PRIVATE ((key_t)0)
#endif
#ifndef IPC_CREAT
#define IPC_CREAT 01000
#endif
#ifndef IPC_EXCL
#define IPC_EXCL 02000
#endif
#ifndef IPC_RMID
#define IPC_RMID 0
#endif
#ifndef IPC_STAT
#define IPC_STAT 2
#endif
#ifndef SHM_RDONLY
#define SHM_RDONLY 010000
#endif
struct ipc_perm {
    unsigned short mode;
};
struct shmid_ds {
    struct ipc_perm shm_perm;
    size_t shm_segsz;
};
#else
#include <sys/ipc.h>
#include <sys/shm.h>
#endif
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define MAX_SEGS 128
#define BASE_SHMID 0x40000
#define DEFAULT_TMP "/data/data/io.yonuxos/files/usr/tmp"

struct shm_slot {
    int in_use;
    int shmid;
    key_t key;
    int fd;
    size_t size;
    void *addr;
    int marked_rmid;
    char path[512];
};

static struct shm_slot g_slots[MAX_SEGS];
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_next_id = BASE_SHMID;

static void ensure_shm_dir(char *dir_out, size_t sz) {
    const char *tmp = getenv("TMPDIR");
    if (!tmp || tmp[0] == '\0') tmp = DEFAULT_TMP;
    snprintf(dir_out, sz, "%s/.yonux_shmem", tmp);
    mkdir(dir_out, 0700);
}

static int open_backing_file(key_t key, size_t size, int shmflg, char *path_out, size_t path_sz) {
    char dir[384];
    ensure_shm_dir(dir, sizeof(dir));
    if (key == IPC_PRIVATE) {
        snprintf(path_out, path_sz, "%s/priv_%d_%d.shm", dir, (int)getpid(), g_next_id);
    } else {
        snprintf(path_out, path_sz, "%s/key_%08x.shm", dir, (unsigned int)key);
    }

    int flags = O_RDWR | O_CLOEXEC;
    if (shmflg & IPC_CREAT) flags |= O_CREAT;
    if ((shmflg & (IPC_CREAT | IPC_EXCL)) == (IPC_CREAT | IPC_EXCL)) flags |= O_EXCL;

    int fd = open(path_out, flags, 0600);
    if (fd < 0) return -1;

    struct stat st;
    if (fstat(fd, &st) == 0 && (size_t)st.st_size < size) {
        if (ftruncate(fd, (off_t)size) != 0) {
            close(fd);
            return -1;
        }
    }
    return fd;
}

static struct shm_slot *find_by_id(int shmid) {
    for (int i = 0; i < MAX_SEGS; ++i) {
        if (g_slots[i].in_use && g_slots[i].shmid == shmid) return &g_slots[i];
    }
    return NULL;
}

static struct shm_slot *find_by_addr(const void *addr) {
    for (int i = 0; i < MAX_SEGS; ++i) {
        if (g_slots[i].in_use && g_slots[i].addr == addr) return &g_slots[i];
    }
    return NULL;
}

key_t ftok(const char *pathname, int proj_id) {
    struct stat st;
    if (stat(pathname, &st) != 0) return -1;
    return (key_t)(((proj_id & 0xff) << 24) | ((st.st_dev & 0xff) << 16) | (st.st_ino & 0xffff));
}

int shmget(key_t key, size_t size, int shmflg) {
    pthread_mutex_lock(&g_lock);
    if (key != IPC_PRIVATE) {
        for (int i = 0; i < MAX_SEGS; ++i) {
            if (g_slots[i].in_use && g_slots[i].key == key) {
                if ((shmflg & (IPC_CREAT | IPC_EXCL)) == (IPC_CREAT | IPC_EXCL)) {
                    pthread_mutex_unlock(&g_lock);
                    errno = EEXIST;
                    return -1;
                }
                int id = g_slots[i].shmid;
                pthread_mutex_unlock(&g_lock);
                return id;
            }
        }
    }

    int free_idx = -1;
    for (int i = 0; i < MAX_SEGS; ++i) {
        if (!g_slots[i].in_use) { free_idx = i; break; }
    }
    if (free_idx < 0) {
        pthread_mutex_unlock(&g_lock);
        errno = ENOSPC;
        return -1;
    }

    char path[512];
    int fd = open_backing_file(key, size, shmflg, path, sizeof(path));
    if (fd < 0) {
        pthread_mutex_unlock(&g_lock);
        return -1;
    }

    struct stat st;
    size_t final_sz = size;
    if (fstat(fd, &st) == 0 && st.st_size > 0) {
        final_sz = (size_t)st.st_size;
    }

    struct shm_slot *s = &g_slots[free_idx];
    s->in_use = 1;
    s->shmid = g_next_id++;
    s->key = key;
    s->fd = fd;
    s->size = final_sz;
    s->addr = NULL;
    s->marked_rmid = 0;
    strncpy(s->path, path, sizeof(s->path) - 1);
    s->path[sizeof(s->path) - 1] = '\0';

    int id = s->shmid;
    pthread_mutex_unlock(&g_lock);
    return id;
}

void *shmat(int shmid, const void *shmaddr, int shmflg) {
    (void)shmaddr;
    pthread_mutex_lock(&g_lock);
    struct shm_slot *s = find_by_id(shmid);
    if (!s) {
        pthread_mutex_unlock(&g_lock);
        errno = EINVAL;
        return (void *)-1;
    }
    int prot = PROT_READ | ((shmflg & SHM_RDONLY) ? 0 : PROT_WRITE);
    void *ptr = mmap(NULL, s->size, prot, MAP_SHARED, s->fd, 0);
    if (ptr == MAP_FAILED) {
        pthread_mutex_unlock(&g_lock);
        return (void *)-1;
    }
    s->addr = ptr;
    pthread_mutex_unlock(&g_lock);
    return ptr;
}

int shmdt(const void *shmaddr) {
    pthread_mutex_lock(&g_lock);
    struct shm_slot *s = find_by_addr(shmaddr);
    if (!s) {
        pthread_mutex_unlock(&g_lock);
        errno = EINVAL;
        return -1;
    }
    munmap(s->addr, s->size);
    s->addr = NULL;
    if (s->marked_rmid) {
        close(s->fd);
        unlink(s->path);
        memset(s, 0, sizeof(*s));
    }
    pthread_mutex_unlock(&g_lock);
    return 0;
}

int shmctl(int shmid, int cmd, struct shmid_ds *buf) {
    pthread_mutex_lock(&g_lock);
    struct shm_slot *s = find_by_id(shmid);
    if (!s) {
        pthread_mutex_unlock(&g_lock);
        errno = EINVAL;
        return -1;
    }
    if (cmd == IPC_RMID) {
        s->marked_rmid = 1;
        unlink(s->path);
        if (!s->addr) {
            close(s->fd);
            memset(s, 0, sizeof(*s));
        }
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    if (cmd == IPC_STAT && buf) {
        memset(buf, 0, sizeof(*buf));
        buf->shm_segsz = s->size;
        buf->shm_perm.mode = 0600;
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    pthread_mutex_unlock(&g_lock);
    return 0;
}
