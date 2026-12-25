#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <ucontext.h>
#include <unistd.h>

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

#define DEFAULT_PREFIX "/data/data/io.yonuxos/files/usr"
#define MAX_ARGS 512
#define MAX_ENVS 512

typedef int (*execve_fn_t)(const char *pathname, char *const argv[], char *const envp[]);

static execve_fn_t real_execve = NULL;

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
    real_execve = (execve_fn_t)dlsym(RTLD_NEXT, "execve");

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sigsys_handler;
    sa.sa_flags = SA_SIGINFO | SA_NODEFER;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSYS, &sa, NULL);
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

static int file_is_executable(const char *path) {
    return access(path, X_OK) == 0;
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
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    unsigned char hdr[20];
    ssize_t n = read(fd, hdr, sizeof(hdr));
    close(fd);
    if (n < 20) return 0;
    if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return 0;
    uint16_t e_machine = (uint16_t)hdr[18] | ((uint16_t)hdr[19] << 8);
    return e_machine == 62; /* EM_X86_64 */
}

static int parse_shebang(const char *path, char *interp_out, size_t interp_sz, char *arg_out, size_t arg_sz) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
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

static int build_sanitized_env(char *const envp[], const char *prefix, char **out_env, char *extra_buf, size_t extra_sz) {
    int idx = 0;
    int has_tmpdir = 0, has_xdg = 0, has_ssl = 0;
    size_t eoff = 0;

    if (envp) {
        for (int i = 0; envp[i] != NULL && idx < MAX_ENVS - 4; ++i) {
            /* Strip Android/Bionic LD_PRELOAD to prevent ABI crashes in Glibc or child Android calls. */
            if (strncmp(envp[i], "LD_PRELOAD=", 11) == 0) continue;
            if (strncmp(envp[i], "TMPDIR=", 7) == 0) has_tmpdir = 1;
            if (strncmp(envp[i], "XDG_RUNTIME_DIR=", 16) == 0) has_xdg = 1;
            if (strncmp(envp[i], "SSL_CERT_FILE=", 14) == 0) has_ssl = 1;
            out_env[idx++] = envp[i];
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
    if (!real_execve) {
        real_execve = (execve_fn_t)dlsym(RTLD_NEXT, "execve");
    }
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

    char *new_env[MAX_ENVS];
    char env_extra[1024];
    build_sanitized_env(envp, prefix, new_env, env_extra, sizeof(env_extra));

    /* Auto-dispatch EM_X86_64 binaries to Box64 without kernel binfmt_misc */
    int intercept_x64 = 0;
#if defined(__aarch64__)
    intercept_x64 = 1;
#else
    const char *force = get_env_val(envp, "TERM_FORCE_BOX64_INTERCEPT");
    if (force && strcmp(force, "1") == 0) intercept_x64 = 1;
#endif

    if (intercept_x64 && is_x86_64_elf(target)) {
        const char *box64 = get_env_val(envp, "BOX64_BIN");
        char box64_buf[600];
        if (!box64 || box64[0] == '\0') {
            snprintf(box64_buf, sizeof(box64_buf), "%s/bin/box64", glibc_prefix);
            box64 = box64_buf;
        }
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

    return real_execve(target, argv, new_env);
}
