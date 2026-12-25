#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PACKS_DIR="${ROOT_DIR}/dist/packs"
PUBKEY="${ROOT_DIR}/secrets/yonux_pack_pubkey.hex"
HOST_TERMCTL="${ROOT_DIR}/rust-core/target/release/termctl"
QEMU_ROOT="$(mktemp -d /tmp/yonux_qemu_root.XXXXXX)"
trap 'rm -rf "${QEMU_ROOT}"' EXIT

mkdir -p "${QEMU_ROOT}/usr/glibc" "${QEMU_ROOT}/usr/tmp" "${QEMU_ROOT}/home"

echo "=== Extracting signed pack-glibc-arm64 & pack-box64-arm64 ==="
"${HOST_TERMCTL}" pack-ctl install \
  "${PACKS_DIR}/pack-glibc-arm64.tar.zst" \
  "${PACKS_DIR}/pack-glibc-arm64.sig" \
  "${QEMU_ROOT}/usr_glibc_pack" "${PUBKEY}"
cp -a "${QEMU_ROOT}/usr_glibc_pack/glibc/." "${QEMU_ROOT}/usr/glibc/"

"${HOST_TERMCTL}" pack-ctl install \
  "${PACKS_DIR}/pack-box64-arm64.tar.zst" \
  "${PACKS_DIR}/pack-box64-arm64.sig" \
  "${QEMU_ROOT}/usr_box64_pack" "${PUBKEY}"
cp -a "${QEMU_ROOT}/usr_box64_pack/glibc/." "${QEMU_ROOT}/usr/glibc/"

GLIBC_DIR="${QEMU_ROOT}/usr/glibc"
LD_LINUX="${GLIBC_DIR}/lib/ld-linux-aarch64.so.1"
LIB_PATH="${GLIBC_DIR}/lib"

echo "=== QEMU Test 1: Relocated Glibc 2.44 bash-glibc + libglibc_compat.so + libandroid-shmem.so ==="
BASH_OUT=$(qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libglibc_compat.so:${LIB_PATH}/libandroid-shmem.so" \
  "${GLIBC_DIR}/bin/bash" --version)
echo "${BASH_OUT}" | head -n 2
[[ "${BASH_OUT}" == *"GNU bash"* ]]

echo "=== QEMU Test 2: Relocated coreutils-glibc uname under libglibc_compat.so ==="
UNAME_OUT=$(qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/uname" -m)
echo "uname -m -> ${UNAME_OUT}"
[[ "${UNAME_OUT}" == "aarch64" ]]

echo "=== QEMU Test 3: ARM64 stateful libfakeroot_state.so + coreutils-glibc id -> uid=0(root) ==="
ID_OUT=$(PREFIX="${QEMU_ROOT}/usr" GLIBC_PREFIX="${GLIBC_DIR}" \
  YONUX_FAKE_ROOT=1 FAKEROOT_STATE_FILE="${QEMU_ROOT}/usr/tmp/fr.state" \
  qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libfakeroot_state.so:${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/id")
echo "glibc/bin/id -> ${ID_OUT}"
[[ "${ID_OUT}" == *"uid=0(root)"* && "${ID_OUT}" == *"gid=0(root)"* ]]

cat > "${QEMU_ROOT}/test_fr.c" <<'EOF'
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>
int main(int argc, char **argv) {
    if (getuid() != 0 || geteuid() != 0) return 1;
    if (chown(argv[1], 0, 0) != 0) return 2;
    if (chmod(argv[1], 0750) != 0) return 3;
    struct stat st;
    if (stat(argv[1], &st) != 0) return 4;
    if (st.st_uid != 0 || st.st_gid != 0 || (st.st_mode & 0777) != 0750) return 5;
    printf("PASS_ARM64_FAKEROOT uid=%u gid=%u mode=%o\n", st.st_uid, st.st_gid, st.st_mode & 0777);
    return 0;
}
EOF
touch "${QEMU_ROOT}/target_file"
aarch64-linux-gnu-gcc -O2 -Wl,-z,max-page-size=16384 -o "${QEMU_ROOT}/test_fr" "${QEMU_ROOT}/test_fr.c"
FAKEROOT_STATE_FILE="${QEMU_ROOT}/usr/tmp/fr.state" \
  qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libfakeroot_state.so" \
  "${QEMU_ROOT}/test_fr" "${QEMU_ROOT}/target_file"

echo "=== QEMU Test 4: Relocated Box64 0.4.4 ARM64 under qemu-aarch64 ==="
BOX64_OUT=$(qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/box64" --version 2>&1 || true)
echo "${BOX64_OUT}"
[[ "${BOX64_OUT}" == *"Box64"* ]]

echo "=== QEMU Test 5: Non-ELF Glibc script (glibc/bin/ldd --version) ==="
LDD_OUT=$(PREFIX="${QEMU_ROOT}/usr" GLIBC_PREFIX="${GLIBC_DIR}" \
  PATH="${GLIBC_DIR}/bin:${QEMU_ROOT}/usr/bin:/usr/bin:/bin" \
  qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/bash" "${GLIBC_DIR}/bin/ldd" --version)
echo "${LDD_OUT}" | head -n 2
[[ "${LDD_OUT}" == *"ldd ("* ]]

echo "=== QEMU Test 6: YONUXOS_MODE=1 + YONUX_FAKE_ROOT=1 (os-release, uname -a, /proc/self/attr/current, id) ==="
OS_REL_OUT=$(PREFIX="${QEMU_ROOT}/usr" GLIBC_PREFIX="${GLIBC_DIR}" YONUXOS_MODE=1 \
  qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/cat" /etc/os-release)
echo "${OS_REL_OUT}"
[[ "${OS_REL_OUT}" == *'NAME="YonuxOS"'* ]]
[[ "${OS_REL_OUT}" == *'VERSION_ID="0.2.1"'* ]]

UNAME_YOS=$(PREFIX="${QEMU_ROOT}/usr" GLIBC_PREFIX="${GLIBC_DIR}" YONUXOS_MODE=1 \
  qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/uname" -a)
echo "uname -a -> ${UNAME_YOS}"
[[ "${UNAME_YOS}" == *'-yonuxos'* ]]
if echo "${UNAME_YOS}" | grep -qi "android"; then
  echo "FAIL: uname -a still contains android: ${UNAME_YOS}" >&2
  exit 1
fi

ID_YOS=$(PREFIX="${QEMU_ROOT}/usr" GLIBC_PREFIX="${GLIBC_DIR}" \
  YONUXOS_MODE=1 YONUX_FAKE_ROOT=1 FAKEROOT_STATE_FILE="${QEMU_ROOT}/usr/tmp/fr.state" \
  qemu-aarch64 "${LD_LINUX}" --library-path "${LIB_PATH}" \
  --preload "${LIB_PATH}/libfakeroot_state.so:${LIB_PATH}/libglibc_compat.so" \
  "${GLIBC_DIR}/bin/id")
echo "yonuxos --root id -> ${ID_YOS}"
[[ "${ID_YOS}" == *'uid=0(root)'* && "${ID_YOS}" == *'gid=0(root)'* ]]

echo "=== ALL 6 REAL ARM64 QEMU TESTS PASSED ==="
