#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <ucontext.h>
#include <unistd.h>

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

#define DEFAULT_PREFIX "/data/data/io.yonuxos/files/usr"
#define MAX_ARGS 512
#define MAX_ENVS 512

typedef int (*execve_fn_t)(const char *pathname, char *const argv[], char *const envp[]);
typedef int (*open_fn_t)(const char *pathname, int flags, ...);
typedef int (*openat_fn_t)(int dirfd, const char *pathname, int flags, ...);
typedef FILE *(*fopen_fn_t)(const char *pathname, const char *mode);
typedef int (*stat_fn_t)(const char *pathname, struct stat *buf);
typedef int (*fstatat_fn_t)(int dirfd, const char *pathname, struct stat *buf, int flags);
typedef int (*xstat_fn_t)(int ver, const char *pathname, struct stat *buf);
typedef int (*fxstatat_fn_t)(int ver, int dirfd, const char *pathname, struct stat *buf, int flags);
typedef int (*access_fn_t)(const char *pathname, int mode);
typedef int (*faccessat_fn_t)(int dirfd, const char *pathname, int mode, int flags);
typedef int (*uname_fn_t)(struct utsname *buf);

static execve_fn_t real_execve = NULL;
static open_fn_t real_open = NULL;
static open_fn_t real_open64 = NULL;
static openat_fn_t real_openat = NULL;
static openat_fn_t real_openat64 = NULL;
static fopen_fn_t real_fopen = NULL;
static fopen_fn_t real_fopen64 = NULL;
static stat_fn_t real_stat = NULL;
static stat_fn_t real_lstat = NULL;
static fstatat_fn_t real_fstatat = NULL;
static xstat_fn_t real_xstat = NULL;
static xstat_fn_t real_lxstat = NULL;
static fxstatat_fn_t real_fxstatat = NULL;
static access_fn_t real_access = NULL;
static faccessat_fn_t real_faccessat = NULL;
static uname_fn_t real_uname = NULL;

static void ensure_syms(void) {
    if (!real_execve) real_execve = (execve_fn_t)dlsym(RTLD_NEXT, "execve");
    if (!real_open) real_open = (open_fn_t)dlsym(RTLD_NEXT, "open");
    if (!real_open64) real_open64 = (open_fn_t)dlsym(RTLD_NEXT, "open64");
    if (!real_openat) real_openat = (openat_fn_t)dlsym(RTLD_NEXT, "openat");
    if (!real_openat64) real_openat64 = (openat_fn_t)dlsym(RTLD_NEXT, "openat64");
    if (!real_fopen) real_fopen = (fopen_fn_t)dlsym(RTLD_NEXT, "fopen");
    if (!real_fopen64) real_fopen64 = (fopen_fn_t)dlsym(RTLD_NEXT, "fopen64");
    if (!real_stat) real_stat = (stat_fn_t)dlsym(RTLD_NEXT, "stat");
    if (!real_lstat) real_lstat = (stat_fn_t)dlsym(RTLD_NEXT, "lstat");
    if (!real_fstatat) real_fstatat = (fstatat_fn_t)dlsym(RTLD_NEXT, "fstatat");
    if (!real_xstat) real_xstat = (xstat_fn_t)dlsym(RTLD_NEXT, "__xstat");
    if (!real_lxstat) real_lxstat = (xstat_fn_t)dlsym(RTLD_NEXT, "__lxstat");
    if (!real_fxstatat) real_fxstatat = (fxstatat_fn_t)dlsym(RTLD_NEXT, "__fxstatat");
    if (!real_access) real_access = (access_fn_t)dlsym(RTLD_NEXT, "access");
    if (!real_faccessat) real_faccessat = (faccessat_fn_t)dlsym(RTLD_NEXT, "faccessat");
    if (!real_uname) real_uname = (uname_fn_t)dlsym(RTLD_NEXT, "uname");
}

static int raw_open_ro(const char *path) {
    return (int)syscall(__NR_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
}

static void sigsys_handler(int sig, siginfo_t *info, void *ucontext) {
    (void)sig;
    if (!info || info->si_code != SYS_SECCOMP || !ucontext) {
        return;
    }
    ucontext_t *uc = (ucontext_t *)ucontext;
#if defined(__aarch64__)
    /* AArch64 ABI: x0 carries syscall return value (-ENOSYS -> libc sets errno=ENOSYS, returns -1). */
    uc->uc_mcontext.regs[0] = (uint64_t)(-ENOSYS);
#elif defined(__x86_64__)
    uc->uc_mcontext.gregs[REG_RAX] = (greg_t)(-ENOSYS);
#endif
}

__attribute__((constructor))
static void yonux_glibc_compat_init(void) {
    ensure_syms();

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sigsys_handler;
    sa.sa_flags = SA_SIGINFO | SA_NODEFER;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSYS, &sa, NULL);
}

static int is_yonuxos_mode(void) {
    const char *v = getenv("YONUXOS_MODE");
    return (v && strcmp(v, "1") == 0);
}

static void get_glibc_prefix_buf(char *out, size_t out_sz) {
    const char *gp = getenv("GLIBC_PREFIX");
    if (gp && gp[0] != '\0') {
        snprintf(out, out_sz, "%s", gp);
        return;
    }
    const char *prefix = getenv("PREFIX");
    if (!prefix || prefix[0] == '\0') prefix = DEFAULT_PREFIX;
    snprintf(out, out_sz, "%s/glibc", prefix);
}

static int is_selinux_attr_path(const char *path) {
    if (!path) return 0;
    if (strcmp(path, "/proc/self/attr/current") == 0) return 1;
    if (strcmp(path, "/proc/thread-self/attr/current") == 0) return 1;
    if (strncmp(path, "/proc/", 6) == 0 && strstr(path, "/attr/current") != NULL) {
        size_t len = strlen(path);
        const char *suf = "/attr/current";
        size_t slen = strlen(suf);
        if (len >= slen && strcmp(path + len - slen, suf) == 0) return 1;
    }
    return 0;
}

/*
 * Returns:
 *   -1 -> block with ENOENT (e.g. /proc/self/attr/current in YONUXOS_MODE=1)
 *    1 -> redirected path written into `buf` (e.g. /etc/os-release -> $GLIBC_PREFIX/etc/os-release)
 *    0 -> pass through unchanged
 */
static int maybe_remap_yonuxos_path(const char *pathname, char *buf, size_t buf_sz) {
    if (!pathname || !is_yonuxos_mode()) return 0;
    if (is_selinux_attr_path(pathname)) {
        return -1;
    }
    if (strcmp(pathname, "/etc/os-release") == 0 || strcmp(pathname, "/usr/lib/os-release") == 0) {
        char gp[512];
        get_glibc_prefix_buf(gp, sizeof(gp));
        snprintf(buf, buf_sz, "%s/etc/os-release", gp);
        return 1;
    }
    return 0;
}

int open(const char *pathname, int flags, ...) {
    ensure_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    if (real_open) return real_open(p, flags, mode);
    return (int)syscall(__NR_openat, AT_FDCWD, p, flags, mode);
}

int open64(const char *pathname, int flags, ...) {
    ensure_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    if (real_open64) return real_open64(p, flags, mode);
    if (real_open) return real_open(p, flags, mode);
    return (int)syscall(__NR_openat, AT_FDCWD, p, flags, mode);
}

int openat(int dirfd, const char *pathname, int flags, ...) {
    ensure_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    if (real_openat) return real_openat(dirfd, p, flags, mode);
    return (int)syscall(__NR_openat, dirfd, p, flags, mode);
}

int openat64(int dirfd, const char *pathname, int flags, ...) {
    ensure_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    if (real_openat64) return real_openat64(dirfd, p, flags, mode);
    if (real_openat) return real_openat(dirfd, p, flags, mode);
    return (int)syscall(__NR_openat, dirfd, p, flags, mode);
}

int __open_2(const char *pathname, int flags) {
    return open(pathname, flags);
}

int __openat_2(int dirfd, const char *pathname, int flags) {
    return openat(dirfd, pathname, flags);
}

FILE *fopen(const char *pathname, const char *mode) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return NULL; }
    const char *p = (act > 0) ? remap : pathname;
    return real_fopen ? real_fopen(p, mode) : NULL;
}

FILE *fopen64(const char *pathname, const char *mode) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return NULL; }
    const char *p = (act > 0) ? remap : pathname;
    if (real_fopen64) return real_fopen64(p, mode);
    return real_fopen ? real_fopen(p, mode) : NULL;
}

int stat(const char *pathname, struct stat *buf) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_stat ? real_stat(p, buf) : -1;
}

int lstat(const char *pathname, struct stat *buf) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_lstat ? real_lstat(p, buf) : -1;
}

int fstatat(int dirfd, const char *pathname, struct stat *buf, int flags) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_fstatat ? real_fstatat(dirfd, p, buf, flags) : -1;
}

int __xstat(int ver, const char *pathname, struct stat *buf) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_xstat ? real_xstat(ver, p, buf) : -1;
}

int __lxstat(int ver, const char *pathname, struct stat *buf) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_lxstat ? real_lxstat(ver, p, buf) : -1;
}

int __fxstatat(int ver, int dirfd, const char *pathname, struct stat *buf, int flags) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_fxstatat ? real_fxstatat(ver, dirfd, p, buf, flags) : -1;
}

int access(const char *pathname, int mode) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_access ? real_access(p, mode) : -1;
}

int faccessat(int dirfd, const char *pathname, int mode, int flags) {
    ensure_syms();
    char remap[600];
    int act = maybe_remap_yonuxos_path(pathname, remap, sizeof(remap));
    if (act < 0) { errno = ENOENT; return -1; }
    const char *p = (act > 0) ? remap : pathname;
    return real_faccessat ? real_faccessat(dirfd, p, mode, flags) : -1;
}

int uname(struct utsname *buf) {
    ensure_syms();
    int rc = real_uname ? real_uname(buf) : (int)syscall(__NR_uname, buf);
    if (rc == 0 && buf && is_yonuxos_mode()) {
        /* Rewrite kernel release `<major.minor.patch>-android...` -> `<major.minor.patch>-yonuxos` */
        char base[48];
        size_t i = 0;
        while (i < sizeof(base) - 1 && buf->release[i] != '\0' &&
               ((buf->release[i] >= '0' && buf->release[i] <= '9') || buf->release[i] == '.')) {
            base[i] = buf->release[i];
            i++;
        }
        while (i > 0 && base[i - 1] == '.') i--;
        base[i] = '\0';
        if (i > 0) {
            snprintf(buf->release, sizeof(buf->release), "%s-yonuxos", base);
        } else {
            snprintf(buf->release, sizeof(buf->release), "6.1.0-yonuxos");
        }
        if (strcasestr(buf->version, "android") != NULL) {
            snprintf(buf->version, sizeof(buf->version), "#1 SMP PREEMPT YonuxOS");
        }
        if (strcasestr(buf->nodename, "android") != NULL) {
            snprintf(buf->nodename, sizeof(buf->nodename), "yonuxos");
        }
    }
    return rc;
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

static int file_is_executable(const char *path) {
    ensure_syms();
    return (real_access ? real_access(path, X_OK) : access(path, X_OK)) == 0;
}

static int rewrite_system_path(const char *in, const char *prefix, const char *glibc_prefix, char *out, size_t out_sz) {
    const char *base = NULL;
    if (strncmp(in, "/bin/", 5) == 0) {
        base = in + 5;
    } else if (strncmp(in, "/usr/bin/", 9) == 0) {
        base = in + 9;
    } else {
        return 0;
    }
    if (!base || base[0] == '\0') return 0;

    if (glibc_prefix && glibc_prefix[0] != '\0') {
        snprintf(out, out_sz, "%s/bin/%s", glibc_prefix, base);
        if (file_is_executable(out)) return 1;
    }
    if (prefix && prefix[0] != '\0') {
        snprintf(out, out_sz, "%s/bin/%s", prefix, base);
        if (file_is_executable(out)) return 1;
    }
    return 0;
}

static int is_x86_64_elf(const char *path) {
    int fd = raw_open_ro(path);
    if (fd < 0) return 0;
    unsigned char hdr[20];
    ssize_t n = read(fd, hdr, sizeof(hdr));
    close(fd);
    if (n < 20) return 0;
    if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return 0;
    uint16_t e_machine = (uint16_t)hdr[18] | ((uint16_t)hdr[19] << 8);
    return e_machine == 62; /* EM_X86_64 */
}

static int target_is_bionic_elf(const char *path) {
    int fd = raw_open_ro(path);
    if (fd < 0) return 0;
    unsigned char buf[2048];
    ssize_t n = read(fd, buf, sizeof(buf));
    close(fd);
    if (n < 64 || buf[0] != 0x7f || buf[1] != 'E' || buf[2] != 'L' || buf[3] != 'F') return 0;
    const char *needle = "/system/bin/linker";
    size_t nlen = strlen(needle);
    for (ssize_t i = 0; i + (ssize_t)nlen <= n; ++i) {
        if (memcmp(buf + i, needle, nlen) == 0) return 1;
    }
    return 0;
}

static int parse_shebang(const char *path, char *interp_out, size_t interp_sz, char *arg_out, size_t arg_sz) {
    int fd = raw_open_ro(path);
    if (fd < 0) return 0;
    char line[256];
    ssize_t n = read(fd, line, sizeof(line) - 1);
    close(fd);
    if (n < 3 || line[0] != '#' || line[1] != '!') return 0;
    line[n] = '\0';
    char *nl = strchr(line, '\n');
    if (nl) *nl = '\0';
    char *p = line + 2;
    while (*p == ' ' || *p == '\t') p++;
    if (*p == '\0') return 0;

    char *sp = p;
    while (*sp && *sp != ' ' && *sp != '\t') sp++;
    size_t ilen = (size_t)(sp - p);
    if (ilen >= interp_sz) ilen = interp_sz - 1;
    memcpy(interp_out, p, ilen);
    interp_out[ilen] = '\0';

    arg_out[0] = '\0';
    while (*sp == ' ' || *sp == '\t') sp++;
    if (*sp) {
        size_t alen = strlen(sp);
        if (alen >= arg_sz) alen = arg_sz - 1;
        memcpy(arg_out, sp, alen);
        arg_out[alen] = '\0';
    }
    return 1;
}

static int is_glibc_preload_entry(const char *tok, const char *glibc_prefix) {
    if (!tok || tok[0] == '\0') return 0;
    if (glibc_prefix && glibc_prefix[0] != '\0') {
        size_t glen = strlen(glibc_prefix);
        if (strncmp(tok, glibc_prefix, glen) == 0 && tok[glen] == '/') return 1;
    }
    if (strstr(tok, "libfakeroot_state.so") != NULL) return 1;
    return 0;
}

static int build_sanitized_env(
    char *const envp[],
    const char *prefix,
    const char *glibc_prefix,
    int keep_glibc_preload,
    char **out_env,
    char *extra_buf,
    size_t extra_sz
) {
    int idx = 0;
    int has_tmpdir = 0, has_xdg = 0, has_ssl = 0;
    size_t eoff = 0;
    const char *orig_preload = NULL;
    const char *fake_root_env = get_env_val(envp, "YONUX_FAKE_ROOT");
    int want_fake_root = (keep_glibc_preload && fake_root_env && strcmp(fake_root_env, "1") == 0);

    if (envp) {
        for (int i = 0; envp[i] != NULL && idx < MAX_ENVS - 6; ++i) {
            if (strncmp(envp[i], "LD_PRELOAD=", 11) == 0) {
                orig_preload = envp[i] + 11;
                continue;
            }
            if (strncmp(envp[i], "TMPDIR=", 7) == 0) has_tmpdir = 1;
            if (strncmp(envp[i], "XDG_RUNTIME_DIR=", 16) == 0) has_xdg = 1;
            if (strncmp(envp[i], "SSL_CERT_FILE=", 14) == 0) has_ssl = 1;
            out_env[idx++] = envp[i];
        }
    }

    if (keep_glibc_preload) {
        char filtered[1024];
        filtered[0] = '\0';
        size_t flen = 0;
        int has_fr = 0;

        if (orig_preload && orig_preload[0] != '\0') {
            char copy[1024];
            snprintf(copy, sizeof(copy), "%s", orig_preload);
            char *saveptr = NULL;
            for (char *tok = strtok_r(copy, ": ", &saveptr); tok != NULL; tok = strtok_r(NULL, ": ", &saveptr)) {
                if (is_glibc_preload_entry(tok, glibc_prefix)) {
                    size_t tlen = strlen(tok);
                    if (flen + tlen + 2 < sizeof(filtered)) {
                        if (flen > 0) filtered[flen++] = ':';
                        memcpy(filtered + flen, tok, tlen);
                        flen += tlen;
                        filtered[flen] = '\0';
                        if (strstr(tok, "libfakeroot_state.so") != NULL) has_fr = 1;
                    }
                }
            }
        }
        if (want_fake_root && !has_fr && glibc_prefix && glibc_prefix[0] != '\0') {
            char fr_path[512];
            snprintf(fr_path, sizeof(fr_path), "%s/lib/libfakeroot_state.so", glibc_prefix);
            if ((real_access ? real_access(fr_path, R_OK) : access(fr_path, R_OK)) == 0) {
                size_t tlen = strlen(fr_path);
                if (flen + tlen + 2 < sizeof(filtered)) {
                    if (flen > 0) filtered[flen++] = ':';
                    memcpy(filtered + flen, fr_path, tlen);
                    flen += tlen;
                    filtered[flen] = '\0';
                }
            }
        }
        if (flen > 0 && eoff + flen + 16 < extra_sz) {
            int w = snprintf(extra_buf + eoff, extra_sz - eoff, "LD_PRELOAD=%s", filtered);
            if (w > 0) { out_env[idx++] = extra_buf + eoff; eoff += (size_t)w + 1; }
        }
    }

    if (!has_tmpdir && eoff + 160 < extra_sz) {
        int w = snprintf(extra_buf + eoff, extra_sz - eoff, "TMPDIR=%s/tmp", prefix);
        if (w > 0) { out_env[idx++] = extra_buf + eoff; eoff += (size_t)w + 1; }
    }
    if (!has_xdg && eoff + 192 < extra_sz) {
        int w = snprintf(extra_buf + eoff, extra_sz - eoff, "XDG_RUNTIME_DIR=%s/tmp/runtime", prefix);
        if (w > 0) { out_env[idx++] = extra_buf + eoff; eoff += (size_t)w + 1; }
    }
    if (!has_ssl && eoff + 192 < extra_sz) {
        int w = snprintf(extra_buf + eoff, extra_sz - eoff, "SSL_CERT_FILE=%s/etc/tls/cert.pem", prefix);
        if (w > 0) { out_env[idx++] = extra_buf + eoff; eoff += (size_t)w + 1; }
    }
    out_env[idx] = NULL;
    return idx;
}

int execve(const char *pathname, char *const argv[], char *const envp[]) {
    ensure_syms();
    if (!pathname) {
        errno = EINVAL;
        return -1;
    }

    const char *prefix = get_env_val(envp, "PREFIX");
    if (!prefix || prefix[0] == '\0') prefix = DEFAULT_PREFIX;
    char default_glibc[512];
    const char *glibc_prefix = get_env_val(envp, "GLIBC_PREFIX");
    if (!glibc_prefix || glibc_prefix[0] == '\0') {
        snprintf(default_glibc, sizeof(default_glibc), "%s/glibc", prefix);
        glibc_prefix = default_glibc;
    }

    char rewritten_path[512];
    const char *target = pathname;
    if (rewrite_system_path(pathname, prefix, glibc_prefix, rewritten_path, sizeof(rewritten_path))) {
        target = rewritten_path;
    }

    /* Auto-dispatch EM_X86_64 binaries to Box64 without kernel binfmt_misc */
    int intercept_x64 = 0;
#if defined(__aarch64__)
    intercept_x64 = 1;
#else
    const char *force = get_env_val(envp, "TERM_FORCE_BOX64_INTERCEPT");
    if (force && strcmp(force, "1") == 0) intercept_x64 = 1;
#endif

    char *new_env[MAX_ENVS];
    char env_extra[2048];

    if (intercept_x64 && is_x86_64_elf(target)) {
        const char *box64 = get_env_val(envp, "BOX64_BIN");
        char box64_buf[600];
        if (!box64 || box64[0] == '\0') {
            snprintf(box64_buf, sizeof(box64_buf), "%s/bin/box64", glibc_prefix);
            box64 = box64_buf;
        }
        /* Preserve Glibc fake-root preload if active, strip Bionic preload */
        build_sanitized_env(envp, prefix, glibc_prefix, !target_is_bionic_elf(box64), new_env, env_extra, sizeof(env_extra));
        char *new_argv[MAX_ARGS];
        int k = 0;
        new_argv[k++] = (char *)box64;
        new_argv[k++] = (char *)target;
        if (argv) {
            for (int i = 1; argv[i] != NULL && k < MAX_ARGS - 1; ++i) {
                new_argv[k++] = argv[i];
            }
        }
        new_argv[k] = NULL;
        return real_execve(box64, new_argv, new_env);
    }

    /* Rewrite shebangs pointing to /bin/* or /usr/bin/* */
    char interp[256], interp_arg[256], new_interp[512];
    if (parse_shebang(target, interp, sizeof(interp), interp_arg, sizeof(interp_arg))) {
        if (rewrite_system_path(interp, prefix, glibc_prefix, new_interp, sizeof(new_interp))) {
            int keep_glibc = !target_is_bionic_elf(new_interp);
            build_sanitized_env(envp, prefix, glibc_prefix, keep_glibc, new_env, env_extra, sizeof(env_extra));
            char *new_argv[MAX_ARGS];
            int k = 0;
            new_argv[k++] = new_interp;
            if (interp_arg[0] != '\0') new_argv[k++] = interp_arg;
            new_argv[k++] = (char *)target;
            if (argv) {
                for (int i = 1; argv[i] != NULL && k < MAX_ARGS - 1; ++i) {
                    new_argv[k++] = argv[i];
                }
            }
            new_argv[k] = NULL;
            return real_execve(new_interp, new_argv, new_env);
        }
    }

    int keep_glibc = !target_is_bionic_elf(target);
    build_sanitized_env(envp, prefix, glibc_prefix, keep_glibc, new_env, env_extra, sizeof(env_extra));
    return real_execve(target, argv, new_env);
}
