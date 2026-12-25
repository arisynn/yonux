#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
TEST_DIR="$(mktemp -d /tmp/yonux_shim_tests.XXXXXX)"
trap 'rm -rf "${TEST_DIR}"' EXIT

echo "=== Compiling pure C shims for host verification ==="
gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -o "${TEST_DIR}/libglibc_compat.so" \
  "${ROOT_DIR}/runtime-builder/glibc-compat-preload/glibc_compat.c" -ldl
gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -o "${TEST_DIR}/libtermux_exec.so" \
  "${ROOT_DIR}/runtime-builder/bionic-bootstrap/termux_exec.c" -ldl
gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -o "${TEST_DIR}/libandroid-shmem.so" \
  "${ROOT_DIR}/runtime-builder/android-shmem/android_shmem.c" -lpthread
gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -o "${TEST_DIR}/libfakeroot_state.so" \
  "${ROOT_DIR}/runtime-builder/fake-root-shim/fakeroot_state.c" -ldl

echo "=== Test 1: seccomp-bpf SECCOMP_RET_TRAP -> -ENOSYS (no SIGSYS death) ==="
cat > "${TEST_DIR}/test_seccomp.c" <<'EOF'
#define _GNU_SOURCE
#include <errno.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef __NR_close_range
#define __NR_close_range 436
#endif

int main(void) {
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_close_range, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {
        .len = (unsigned short)(sizeof(filter) / sizeof(filter[0])),
        .filter = filter,
    };
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        perror("PR_SET_NO_NEW_PRIVS");
        return 2;
    }
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
        perror("PR_SET_SECCOMP");
        return 2;
    }
    errno = 0;
    long rc = syscall(__NR_close_range, 100, 101, 0);
    if (rc == -1 && errno == ENOSYS) {
        printf("PASS: seccomp trap returned -1 with errno=ENOSYS\n");
        return 0;
    }
    fprintf(stderr, "FAIL: rc=%ld errno=%d\n", rc, errno);
    return 1;
}
EOF
gcc -O2 -o "${TEST_DIR}/test_seccomp" "${TEST_DIR}/test_seccomp.c"
LD_PRELOAD="${TEST_DIR}/libglibc_compat.so" "${TEST_DIR}/test_seccomp"

echo "=== Test 2: execve() interceptor (LD_PRELOAD strip, shebang rewrite, EM_X86_64 -> Box64) ==="
mkdir -p "${TEST_DIR}/prefix/bin" "${TEST_DIR}/prefix/glibc/bin" "${TEST_DIR}/prefix/tmp"
cat > "${TEST_DIR}/prefix/bin/mock_box64" <<'EOF'
#!/bin/sh
echo "MOCK_BOX64_CALLED target=$1 arg2=$2 LD_PRELOAD=[${LD_PRELOAD:-EMPTY}]"
EOF
chmod +x "${TEST_DIR}/prefix/bin/mock_box64"
cp "${TEST_DIR}/prefix/bin/mock_box64" "${TEST_DIR}/prefix/glibc/bin/box64"

# Create a minimal dummy ELF64 with e_machine = EM_X86_64 (62)
python3 - <<PYEOF
data = bytearray(64)
data[0:4] = b"\x7fELF"
data[4] = 2 # ELF64
data[5] = 1 # LE
data[16:18] = (2).to_bytes(2, "little") # ET_EXEC
data[18:20] = (62).to_bytes(2, "little") # EM_X86_64
open("${TEST_DIR}/dummy_x64", "wb").write(data)
PYEOF
chmod +x "${TEST_DIR}/dummy_x64"

cat > "${TEST_DIR}/test_exec.c" <<'EOF'
#include <stdio.h>
#include <unistd.h>
extern char **environ;
int main(int argc, char **argv) {
    if (argc < 2) return 2;
    char *args[] = { argv[1], "hello-x64", NULL };
    execve(argv[1], args, environ);
    perror("execve");
    return 1;
}
EOF
gcc -O2 -o "${TEST_DIR}/test_exec" "${TEST_DIR}/test_exec.c"
OUT=$(PREFIX="${TEST_DIR}/prefix" GLIBC_PREFIX="${TEST_DIR}/prefix/glibc" \
  TERM_FORCE_BOX64_INTERCEPT=1 BOX64_BIN="${TEST_DIR}/prefix/glibc/bin/box64" \
  LD_PRELOAD="${TEST_DIR}/libglibc_compat.so" \
  "${TEST_DIR}/test_exec" "${TEST_DIR}/dummy_x64")
echo "${OUT}"
[[ "${OUT}" == *"MOCK_BOX64_CALLED"* && "${OUT}" == *"arg2=hello-x64"* && "${OUT}" == *"LD_PRELOAD=[EMPTY]"* ]]
echo "PASS: EM_X86_64 intercepted to Box64 and LD_PRELOAD stripped"

echo "=== Test 3: libandroid-shmem.so cross-process shmget/shmat/IPC_RMID ==="
cat > "${TEST_DIR}/test_shmem.c" <<'EOF'
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/shm.h>
#include <sys/wait.h>
#include <unistd.h>

int main(void) {
    key_t key = 0x594f4e;
    int id = shmget(key, 4096, IPC_CREAT | 0600);
    if (id < 0) { perror("shmget parent"); return 1; }
    char *p = shmat(id, NULL, 0);
    if (p == (void *)-1) { perror("shmat parent"); return 1; }
    strcpy(p, "YONUX_SHM_OK");

    pid_t pid = fork();
    if (pid == 0) {
        int cid = shmget(key, 4096, 0600);
        if (cid < 0) { perror("shmget child"); _exit(2); }
        char *cp = shmat(cid, NULL, SHM_RDONLY);
        if (cp == (void *)-1) { perror("shmat child"); _exit(3); }
        int ok = strcmp(cp, "YONUX_SHM_OK") == 0;
        shmdt(cp);
        _exit(ok ? 0 : 4);
    }
    int status = 0;
    waitpid(pid, &status, 0);
    shmdt(p);
    shmctl(id, IPC_RMID, NULL);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        fprintf(stderr, "FAIL: child status=%d\n", status);
        return 1;
    }
    printf("PASS: libandroid-shmem cross-process IPC ok and cleaned up\n");
    return 0;
}
EOF
gcc -O2 -o "${TEST_DIR}/test_shmem" "${TEST_DIR}/test_shmem.c"
TMPDIR="${TEST_DIR}/prefix/tmp" LD_PRELOAD="${TEST_DIR}/libandroid-shmem.so" "${TEST_DIR}/test_shmem"

echo "=== Test 4: libfakeroot_state.so stateful virtual UID 0 persistence ==="
touch "${TEST_DIR}/fakefile.txt"
cat > "${TEST_DIR}/test_fakeroot.c" <<'EOF'
#include <stdio.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    if (getuid() != 0 || geteuid() != 0) {
        fprintf(stderr, "FAIL: getuid=%d\n", getuid());
        return 1;
    }
    if (chown(argv[1], 0, 0) != 0) { perror("chown"); return 1; }
    if (chmod(argv[1], 0751) != 0) { perror("chmod"); return 1; }

    pid_t pid = fork();
    if (pid == 0) {
        struct stat st;
        if (stat(argv[1], &st) != 0) { perror("stat child"); _exit(2); }
        if (st.st_uid == 0 && st.st_gid == 0 && (st.st_mode & 0777) == 0751) {
            _exit(0);
        }
        fprintf(stderr, "FAIL child: uid=%u gid=%u mode=%o\n", st.st_uid, st.st_gid, st.st_mode & 0777);
        _exit(3);
    }
    int status = 0;
    waitpid(pid, &status, 0);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) return 1;
    printf("PASS: stateful fakeroot persisted uid=0 gid=0 mode=0751 across fork\n");
    return 0;
}
EOF
gcc -O2 -o "${TEST_DIR}/test_fakeroot" "${TEST_DIR}/test_fakeroot.c"
# Conditional pass-through check: when YONUX_FAKE_ROOT is unset, real UID must pass through unchanged
REAL_UID=$(id -u)
cat > "${TEST_DIR}/test_fr_off.c" <<'EOF'
#include <stdio.h>
#include <unistd.h>
int main(void) { printf("%u\n", getuid()); return 0; }
EOF
gcc -O2 -o "${TEST_DIR}/test_fr_off" "${TEST_DIR}/test_fr_off.c"
OFF_UID=$(LD_PRELOAD="${TEST_DIR}/libfakeroot_state.so" "${TEST_DIR}/test_fr_off")
[[ "${OFF_UID}" == "${REAL_UID}" ]]
echo "PASS: libfakeroot_state.so pass-through returns real uid=${OFF_UID} when YONUX_FAKE_ROOT is unset"

YONUX_FAKE_ROOT=1 FAKEROOT_STATE_FILE="${TEST_DIR}/fakeroot.state" \
  LD_PRELOAD="${TEST_DIR}/libfakeroot_state.so" \
  "${TEST_DIR}/test_fakeroot" "${TEST_DIR}/fakefile.txt"

echo "=== Test 5: Level-1 YONUXOS_MODE=1 (/etc/*, /tmp/*, /bin/sh, /usr/bin/env, /proc/self/status, attr/current, uname) ==="
mkdir -p "${TEST_DIR}/prefix/glibc/etc" "${TEST_DIR}/prefix/glibc/bin" "${TEST_DIR}/prefix/tmp"
cat > "${TEST_DIR}/prefix/glibc/etc/os-release" <<'EOF'
NAME="YonuxOS"
ID=yonuxos
PRETTY_NAME="YonuxOS GNU/Linux (aarch64)"
VERSION_ID="0.2.2"
EOF
cat > "${TEST_DIR}/prefix/glibc/etc/hosts" <<'EOF'
127.0.0.1 localhost yonuxos
EOF
ln -sf bash "${TEST_DIR}/prefix/glibc/bin/sh"
cp /bin/sh "${TEST_DIR}/prefix/glibc/bin/bash"
cp /usr/bin/env "${TEST_DIR}/prefix/glibc/bin/env"
echo "YONUX_TMP_PROBE" > "${TEST_DIR}/prefix/tmp/yonux_probe.txt"

cat > "${TEST_DIR}/test_yonuxos.c" <<'EOF'
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <unistd.h>
int main(void) {
    char buf[4096] = {0};
    int fd = open("/etc/os-release", O_RDONLY);
    if (fd < 0) { perror("open /etc/os-release"); return 1; }
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0 || strstr(buf, "NAME=\"YonuxOS\"") == NULL || strstr(buf, "0.2.2") == NULL) {
        fprintf(stderr, "FAIL os-release: %s\n", buf);
        return 1;
    }

    memset(buf, 0, sizeof(buf));
    fd = open("/etc/hosts", O_RDONLY);
    if (fd < 0) { perror("open /etc/hosts"); return 1; }
    n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0 || strstr(buf, "yonuxos") == NULL) {
        fprintf(stderr, "FAIL /etc/hosts: %s\n", buf);
        return 1;
    }

    memset(buf, 0, sizeof(buf));
    fd = open("/tmp/yonux_probe.txt", O_RDONLY);
    if (fd < 0) { perror("open /tmp/yonux_probe.txt"); return 1; }
    n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0 || strstr(buf, "YONUX_TMP_PROBE") == NULL) {
        fprintf(stderr, "FAIL /tmp remap: %s\n", buf);
        return 1;
    }

    char rl[256] = {0};
    ssize_t rn = readlink("/bin/sh", rl, sizeof(rl) - 1);
    if (rn <= 0 || strcmp(rl, "bash") != 0) {
        fprintf(stderr, "FAIL readlink /bin/sh: rn=%zd rl=%s\n", rn, rl);
        return 1;
    }

    struct stat st;
    if (stat("/usr/bin/env", &st) != 0 || st.st_size <= 0) {
        fprintf(stderr, "FAIL stat /usr/bin/env\n");
        return 1;
    }

    errno = 0;
    int afd = open("/proc/self/attr/current", O_RDONLY);
    if (afd >= 0 || errno != ENOENT) {
        fprintf(stderr, "FAIL /proc/self/attr/current: fd=%d errno=%d\n", afd, errno);
        if (afd >= 0) close(afd);
        return 1;
    }

    memset(buf, 0, sizeof(buf));
    int sfd = open("/proc/self/status", O_RDONLY);
    if (sfd < 0) { perror("open /proc/self/status"); return 1; }
    n = read(sfd, buf, sizeof(buf) - 1);
    close(sfd);
    if (n <= 0 || strstr(buf, "Uid:\t0\t0\t0\t0\n") == NULL || strstr(buf, "Gid:\t0\t0\t0\t0\n") == NULL) {
        fprintf(stderr, "FAIL /proc/self/status virtual root: %.200s\n", buf);
        return 1;
    }

    struct utsname u;
    if (uname(&u) != 0 || strstr(u.release, "-yonuxos") == NULL || strcasestr(u.release, "android") != NULL) {
        fprintf(stderr, "FAIL uname release: %s\n", u.release);
        return 1;
    }
    printf("PASS: Level-1 YONUXOS_MODE (/etc/*, /tmp/*, /bin/sh->bash, /proc/self/status Uid:0, attr=ENOENT, uname=%s)\n", u.release);
    return 0;
}
EOF
gcc -D_GNU_SOURCE -O2 -o "${TEST_DIR}/test_yonuxos" "${TEST_DIR}/test_yonuxos.c"
YONUXOS_MODE=1 YONUX_FAKE_ROOT=1 PREFIX="${TEST_DIR}/prefix" GLIBC_PREFIX="${TEST_DIR}/prefix/glibc" \
  LD_PRELOAD="${TEST_DIR}/libglibc_compat.so" \
  "${TEST_DIR}/test_yonuxos"

echo "=== Test 6: Zero global LD_PRELOAD leak on child execve while preserving YONUX_FAKE_ROOT=1 ==="
cat > "${TEST_DIR}/test_child_env.c" <<'EOF'
#include <stdio.h>
#include <stdlib.h>
int main(void) {
    const char *lp = getenv("LD_PRELOAD");
    const char *fr = getenv("YONUX_FAKE_ROOT");
    printf("LD_PRELOAD=[%s] YONUX_FAKE_ROOT=[%s]\n", lp ? lp : "EMPTY", fr ? fr : "UNSET");
    return (lp == NULL && fr && fr[0] == '1') ? 0 : 1;
}
EOF
gcc -O2 -o "${TEST_DIR}/prefix/glibc/bin/child_env" "${TEST_DIR}/test_child_env.c"
cat > "${TEST_DIR}/test_parent_exec.c" <<'EOF'
#include <unistd.h>
extern char **environ;
int main(int argc, char **argv) {
    if (argc < 2) return 2;
    char *args[] = { argv[1], NULL };
    execve(argv[1], args, environ);
    return 1;
}
EOF
gcc -O2 -o "${TEST_DIR}/test_parent_exec" "${TEST_DIR}/test_parent_exec.c"
OUT_GLIBC=$(PREFIX="${TEST_DIR}/prefix" GLIBC_PREFIX="${TEST_DIR}/prefix/glibc" \
  YONUX_FAKE_ROOT=1 \
  LD_PRELOAD="${TEST_DIR}/libglibc_compat.so" \
  "${TEST_DIR}/test_parent_exec" "${TEST_DIR}/prefix/glibc/bin/child_env")
echo "  glibc_compat -> ${OUT_GLIBC}"
[[ "${OUT_GLIBC}" == *"LD_PRELOAD=[EMPTY] YONUX_FAKE_ROOT=[1]"* ]]
OUT_BIONIC=$(PREFIX="${TEST_DIR}/prefix" GLIBC_PREFIX="${TEST_DIR}/prefix/glibc" \
  YONUX_FAKE_ROOT=1 \
  LD_PRELOAD="${TEST_DIR}/libtermux_exec.so" \
  "${TEST_DIR}/test_parent_exec" "${TEST_DIR}/prefix/glibc/bin/child_env")
echo "  termux_exec  -> ${OUT_BIONIC}"
[[ "${OUT_BIONIC}" == *"LD_PRELOAD=[EMPTY] YONUX_FAKE_ROOT=[1]"* ]]
echo "PASS: LD_PRELOAD cleanly stripped (no libc.so.6 collision) while YONUX_FAKE_ROOT=1 preserved"

echo "=== Cross-compiling Bionic ARM64 shims (NDK r28, 16KB aligned) ==="
ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_HOME}/ndk/28.0.13004108}"
NDK_CLANG="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
mkdir -p \
  "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build" \
  "${ROOT_DIR}/runtime-builder/glibc-compat-preload/build" \
  "${ROOT_DIR}/runtime-builder/android-shmem/build" \
  "${ROOT_DIR}/runtime-builder/fake-root-shim/build"

"${NDK_CLANG}" -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -o "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libtermux_exec.so" \
  "${ROOT_DIR}/runtime-builder/bionic-bootstrap/termux_exec.c" -ldl
"${NDK_CLANG}" -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -o "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libandroid-shmem.so" \
  "${ROOT_DIR}/runtime-builder/android-shmem/android_shmem.c"

echo "=== Cross-compiling Glibc ARM64 shims (aarch64-linux-gnu-gcc, 16KB aligned) ==="
aarch64-linux-gnu-gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -o "${ROOT_DIR}/runtime-builder/glibc-compat-preload/build/libglibc_compat.so" \
  "${ROOT_DIR}/runtime-builder/glibc-compat-preload/glibc_compat.c" -ldl
aarch64-linux-gnu-gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -o "${ROOT_DIR}/runtime-builder/android-shmem/build/libandroid-shmem.so" \
  "${ROOT_DIR}/runtime-builder/android-shmem/android_shmem.c" -lpthread
aarch64-linux-gnu-gcc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -o "${ROOT_DIR}/runtime-builder/fake-root-shim/build/libfakeroot_state.so" \
  "${ROOT_DIR}/runtime-builder/fake-root-shim/fakeroot_state.c" -ldl

echo "=== Auditing PT_LOAD alignment >= 0x4000 on all 5 ARM64 shims ==="
for so in \
  "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libtermux_exec.so" \
  "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libandroid-shmem.so" \
  "${ROOT_DIR}/runtime-builder/glibc-compat-preload/build/libglibc_compat.so" \
  "${ROOT_DIR}/runtime-builder/android-shmem/build/libandroid-shmem.so" \
  "${ROOT_DIR}/runtime-builder/fake-root-shim/build/libfakeroot_state.so"; do
  ALIGNS=$(readelf -lW "${so}" | awk '/LOAD/{print $NF}' | sort -u | tr '\n' ' ')
  echo "  $(basename "${so}") ($(echo "${so}" | sed "s|${ROOT_DIR}/||")) -> ${ALIGNS}"
  for a in ${ALIGNS}; do
    VAL=$((a))
    if (( VAL < 16384 )); then
      echo "FAIL: ${so} alignment ${a} < 0x4000" >&2
      exit 1
    fi
  done
done
echo "=== ALL NATIVE SHIM TESTS & 5 ARM64 BUILDS PASSED ==="
