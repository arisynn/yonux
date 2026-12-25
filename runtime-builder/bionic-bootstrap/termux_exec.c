#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define DEFAULT_PREFIX "/data/data/io.yonuxos/files/usr"
#define MAX_ARGS 512
#define MAX_ENVS 512

typedef int (*execve_fn_t)(const char *pathname, char *const argv[], char *const envp[]);
static execve_fn_t real_execve = NULL;

__attribute__((constructor))
static void yonux_exec_init(void) {
    real_execve = (execve_fn_t)dlsym(RTLD_NEXT, "execve");
}

static const char *get_env_val(char *const envp[], const char *key) {
    if (!envp) return getenv(key);
    size_t klen = strlen(key);
    for (int i = 0; envp[i] != NULL; ++i) {
        if (strncmp(envp[i], key, klen) == 0 && envp[i][klen] == '=') {
            return envp[i] + klen + 1;
        }
    }
    return getenv(key);
}

static int rewrite_bionic_path(const char *in, const char *prefix, char *out, size_t out_sz) {
    const char *base = NULL;
    if (strncmp(in, "/bin/", 5) == 0) base = in + 5;
    else if (strncmp(in, "/usr/bin/", 9) == 0) base = in + 9;
    else return 0;
    if (!base || base[0] == '\0') return 0;
    snprintf(out, out_sz, "%s/bin/%s", prefix, base);
    return access(out, X_OK) == 0;
}

static int is_x86_64_elf(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    unsigned char hdr[20];
    ssize_t n = read(fd, hdr, sizeof(hdr));
    close(fd);
    if (n < 20) return 0;
    if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return 0;
    return (((uint16_t)hdr[18] | ((uint16_t)hdr[19] << 8)) == 62);
}

static int target_is_glibc(const char *path, const char *glibc_prefix) {
    size_t glen = strlen(glibc_prefix);
    if (strncmp(path, glibc_prefix, glen) == 0 && (path[glen] == '/' || path[glen] == '\0')) {
        return 1;
    }
    /* Detect ELF PT_INTERP referencing ld-linux-aarch64.so */
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    unsigned char buf[1024];
    ssize_t n = read(fd, buf, sizeof(buf));
    close(fd);
    if (n < 64 || buf[0] != 0x7f || buf[1] != 'E' || buf[2] != 'L' || buf[3] != 'F') return 0;
    const char *needle = "ld-linux-aarch64.so";
    size_t nlen = strlen(needle);
    for (ssize_t i = 0; i + (ssize_t)nlen <= n; ++i) {
        if (memcmp(buf + i, needle, nlen) == 0) return 1;
    }
    return 0;
}

static void strip_bionic_preload(char *const envp[], char **out_env) {
    int idx = 0;
    if (envp) {
        for (int i = 0; envp[i] != NULL && idx < MAX_ENVS - 1; ++i) {
            if (strncmp(envp[i], "LD_PRELOAD=", 11) == 0) continue;
            if (strncmp(envp[i], "LD_LIBRARY_PATH=", 16) == 0) continue;
            out_env[idx++] = envp[i];
        }
    }
    out_env[idx] = NULL;
}

int execve(const char *pathname, char *const argv[], char *const envp[]) {
    if (!real_execve) {
        real_execve = (execve_fn_t)dlsym(RTLD_NEXT, "execve");
    }
    if (!pathname) {
        errno = EINVAL;
        return -1;
    }

    const char *prefix = get_env_val(envp, "PREFIX");
    if (!prefix || prefix[0] == '\0') prefix = DEFAULT_PREFIX;
    char glibc_prefix[512];
    snprintf(glibc_prefix, sizeof(glibc_prefix), "%s/glibc", prefix);

    char rewritten[512];
    const char *target = pathname;
    if (rewrite_bionic_path(pathname, prefix, rewritten, sizeof(rewritten))) {
        target = rewritten;
    }

    /* Strip Bionic LD_PRELOAD when transitioning to a Glibc binary or x86_64 Box64 */
    if (is_x86_64_elf(target)) {
        char box64[600];
        snprintf(box64, sizeof(box64), "%s/bin/box64", glibc_prefix);
        if (access(box64, X_OK) == 0) {
            char *clean_env[MAX_ENVS];
            strip_bionic_preload(envp, clean_env);
            char *new_argv[MAX_ARGS];
            int k = 0;
            new_argv[k++] = box64;
            new_argv[k++] = (char *)target;
            if (argv) {
                for (int i = 1; argv[i] != NULL && k < MAX_ARGS - 1; ++i) {
                    new_argv[k++] = argv[i];
                }
            }
            new_argv[k] = NULL;
            return real_execve(box64, new_argv, clean_env);
        }
    }

    if (target_is_glibc(target, glibc_prefix)) {
        char *clean_env[MAX_ENVS];
        strip_bionic_preload(envp, clean_env);
        return real_execve(target, argv, clean_env);
    }

    return real_execve(target, argv, envp);
}
