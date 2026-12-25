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
    if (envp) {
        size_t klen = strlen(key);
        for (int i = 0; envp[i] != NULL; ++i) {
            if (strncmp(envp[i], key, klen) == 0 && envp[i][klen] == '=') {
                return envp[i] + klen + 1;
            }
        }
        return NULL;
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
    unsigned char buf[2048];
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

static int is_glibc_preload_token(const char *tok, const char *glibc_prefix) {
    if (!tok || tok[0] == '\0') return 0;
    size_t glen = strlen(glibc_prefix);
    if (strncmp(tok, glibc_prefix, glen) == 0 && tok[glen] == '/') return 1;
    if (strstr(tok, "libfakeroot_state.so") != NULL) return 1;
    if (strstr(tok, "libglibc_compat.so") != NULL) return 1;
    return 0;
}

/*
 * Filters LD_PRELOAD ABI-safely:
 * - for_glibc == 1: keep ONLY Glibc preload entries (e.g. libfakeroot_state.so),
 *   strip Bionic entries (libtermux_exec.so) and Bionic LD_LIBRARY_PATH, and ensure
 *   libfakeroot_state.so is present whenever YONUX_FAKE_ROOT=1.
 * - for_glibc == 0: keep ONLY Bionic preload entries, strip Glibc preload entries
 *   so Bionic binaries never crash with `library "libc.so.6" not found`.
 */
static void filter_env_for_abi(
    char *const envp[],
    const char *glibc_prefix,
    int for_glibc,
    char **out_env,
    char *preload_buf,
    size_t preload_buf_sz
) {
    int idx = 0;
    const char *orig_preload = NULL;
    const char *fake_root_env = get_env_val(envp, "YONUX_FAKE_ROOT");
    int want_fake_root = (for_glibc && fake_root_env && strcmp(fake_root_env, "1") == 0);

    if (envp) {
        for (int i = 0; envp[i] != NULL && idx < MAX_ENVS - 2; ++i) {
            if (strncmp(envp[i], "LD_PRELOAD=", 11) == 0) {
                orig_preload = envp[i] + 11;
                continue;
            }
            if (for_glibc && strncmp(envp[i], "LD_LIBRARY_PATH=", 16) == 0) {
                continue;
            }
            out_env[idx++] = envp[i];
        }
    }

    char filtered[1024];
    filtered[0] = '\0';
    size_t flen = 0;
    int has_fakeroot = 0;

    if (orig_preload && orig_preload[0] != '\0') {
        char copy[1024];
        snprintf(copy, sizeof(copy), "%s", orig_preload);
        char *saveptr = NULL;
        for (char *tok = strtok_r(copy, ": ", &saveptr); tok != NULL; tok = strtok_r(NULL, ": ", &saveptr)) {
            int tok_is_glibc = is_glibc_preload_token(tok, glibc_prefix);
            if ((for_glibc && tok_is_glibc) || (!for_glibc && !tok_is_glibc)) {
                size_t tlen = strlen(tok);
                if (flen + tlen + 2 < sizeof(filtered)) {
                    if (flen > 0) filtered[flen++] = ':';
                    memcpy(filtered + flen, tok, tlen);
                    flen += tlen;
                    filtered[flen] = '\0';
                    if (strstr(tok, "libfakeroot_state.so") != NULL) has_fakeroot = 1;
                }
            }
        }
    }

    if (want_fake_root && !has_fakeroot) {
        char fr_path[512];
        snprintf(fr_path, sizeof(fr_path), "%s/lib/libfakeroot_state.so", glibc_prefix);
        if (access(fr_path, R_OK) == 0) {
            size_t tlen = strlen(fr_path);
            if (flen + tlen + 2 < sizeof(filtered)) {
                if (flen > 0) filtered[flen++] = ':';
                memcpy(filtered + flen, fr_path, tlen);
                flen += tlen;
                filtered[flen] = '\0';
            }
        }
    }

    if (flen > 0 && idx < MAX_ENVS - 1) {
        snprintf(preload_buf, preload_buf_sz, "LD_PRELOAD=%s", filtered);
        out_env[idx++] = preload_buf;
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
    const char *gp_env = get_env_val(envp, "GLIBC_PREFIX");
    if (gp_env && gp_env[0] != '\0') {
        snprintf(glibc_prefix, sizeof(glibc_prefix), "%s", gp_env);
    } else {
        snprintf(glibc_prefix, sizeof(glibc_prefix), "%s/glibc", prefix);
    }

    char rewritten[512];
    const char *target = pathname;
    if (rewrite_bionic_path(pathname, prefix, rewritten, sizeof(rewritten))) {
        target = rewritten;
    }

    char *clean_env[MAX_ENVS];
    char preload_buf[1100];

    /* Auto-dispatch EM_X86_64 binaries to Box64 (Glibc ABI) on ARM64 */
    int intercept_x64 = 0;
#if defined(__aarch64__)
    intercept_x64 = 1;
#else
    const char *force = get_env_val(envp, "TERM_FORCE_BOX64_INTERCEPT");
    if (force && strcmp(force, "1") == 0) intercept_x64 = 1;
#endif

    if (intercept_x64 && is_x86_64_elf(target)) {
        char box64[600];
        snprintf(box64, sizeof(box64), "%s/bin/box64", glibc_prefix);
        if (access(box64, X_OK) == 0) {
            filter_env_for_abi(envp, glibc_prefix, 1, clean_env, preload_buf, sizeof(preload_buf));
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

    int is_glibc = target_is_glibc(target, glibc_prefix);
    filter_env_for_abi(envp, glibc_prefix, is_glibc, clean_env, preload_buf, sizeof(preload_buf));
    return real_execve(target, argv, clean_env);
}
