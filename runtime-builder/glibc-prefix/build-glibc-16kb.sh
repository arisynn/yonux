#!/usr/bin/env bash
set -euo pipefail

# Cross-builds glibc 2.40+ with Yonux custom prefix, rseq disabled, and 16KB ELF alignment.
YONUX_GLIBC_PREFIX="/data/data/io.yonuxos/files/usr/glibc"
SRC_DIR="${1:-./glibc-src}"
BUILD_DIR="${2:-./build-glibc}"
OUT_DIR="${3:-./out-glibc}"

mkdir -p "${BUILD_DIR}" "${OUT_DIR}"
pushd "${BUILD_DIR}" >/dev/null

CFLAGS="-O2 -g -fno-omit-frame-pointer" \
LDFLAGS="-Wl,-z,max-page-size=16384" \
"${SRC_DIR}/configure" \
  --host=aarch64-linux-gnu \
  --prefix="${YONUX_GLIBC_PREFIX}" \
  --libdir="${YONUX_GLIBC_PREFIX}/lib" \
  --sysconfdir="${YONUX_GLIBC_PREFIX}/etc" \
  --enable-kernel=5.4 \
  --disable-nscd \
  --disable-werror \
  --without-selinux

make -j"$(nproc)"
make install DESTDIR="${OUT_DIR}"

mkdir -p "${OUT_DIR}${YONUX_GLIBC_PREFIX}/etc"
cat > "${OUT_DIR}${YONUX_GLIBC_PREFIX}/etc/ld.so.preload" <<EOF
${YONUX_GLIBC_PREFIX}/lib/libglibc_compat.so
${YONUX_GLIBC_PREFIX}/lib/libandroid-shmem.so
${YONUX_GLIBC_PREFIX}/lib/libfakeroot_state.so
EOF

cat > "${OUT_DIR}${YONUX_GLIBC_PREFIX}/etc/nsswitch.conf" <<'EOF'
passwd: files
group: files
hosts: files dns
EOF

cat > "${OUT_DIR}${YONUX_GLIBC_PREFIX}/etc/glibc-tunables.env" <<'EOF'
GLIBC_TUNABLES=glibc.pthread.rseq=0
EOF

popd >/dev/null
echo "Yonux glibc build prepared at ${OUT_DIR}${YONUX_GLIBC_PREFIX}"
