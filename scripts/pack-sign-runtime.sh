#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
SECRETS_DIR="${ROOT_DIR}/secrets"
OUT_DIR="${ROOT_DIR}/app/src/main/assets/bootstrap"
STAGE_DIR="$(mktemp -d /tmp/yonux_bootstrap_stage.XXXXXX)"
trap 'rm -rf "${STAGE_DIR}"' EXIT

HOST_TERMCTL="${ROOT_DIR}/rust-core/target/release/termctl"
ARM64_TERMCTL="${ROOT_DIR}/rust-core/target/aarch64-linux-android/release/termctl"
ARM64_LIBEXEC="${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libtermux_exec.so"

for f in "${HOST_TERMCTL}" "${ARM64_TERMCTL}" "${ARM64_LIBEXEC}"; do
  if [[ ! -f "${f}" ]]; then
    echo "ERROR: Required build artifact missing: ${f}" >&2
    exit 1
  fi
done

mkdir -p "${SECRETS_DIR}" "${OUT_DIR}"
PUBKEY_FILE="${SECRETS_DIR}/yonux_pack_pubkey.hex"
SECRET_FILE="${SECRETS_DIR}/yonux_pack_secret.key"

if [[ ! -f "${PUBKEY_FILE}" || ! -f "${SECRET_FILE}" ]]; then
  echo "=== Generating Ed25519 signing keypair for Yonux packs ==="
  "${HOST_TERMCTL}" pack-ctl keygen "${PUBKEY_FILE}" "${SECRET_FILE}"
fi

echo "=== Staging Yonux TUI Bionic bootstrap tree ==="
mkdir -p \
  "${STAGE_DIR}/bin" \
  "${STAGE_DIR}/lib" \
  "${STAGE_DIR}/etc/pacman.d" \
  "${STAGE_DIR}/etc/tls" \
  "${STAGE_DIR}/glibc/etc" \
  "${STAGE_DIR}/tmp/.X11-unix" \
  "${STAGE_DIR}/tmp/runtime" \
  "${STAGE_DIR}/var/lib/pacman" \
  "${STAGE_DIR}/var/cache/pacman/pkg" \
  "${STAGE_DIR}/var/log"

cp -f "${ARM64_TERMCTL}" "${STAGE_DIR}/bin/termctl"
chmod 0755 "${STAGE_DIR}/bin/termctl"
for alias_name in yonuxctl x11-start x11-stop pack-ctl gpu-driver perf-run grun run-x64 as-shell fix-phantom-killer; do
  ln -sf termctl "${STAGE_DIR}/bin/${alias_name}"
done

cp -f "${ARM64_LIBEXEC}" "${STAGE_DIR}/lib/libtermux_exec.so"
chmod 0755 "${STAGE_DIR}/lib/libtermux_exec.so"

cp -f "${ROOT_DIR}/runtime-builder/bionic-bootstrap/pacman.conf" "${STAGE_DIR}/etc/pacman.conf"
cp -f "${PUBKEY_FILE}" "${STAGE_DIR}/etc/pack_pubkey.hex"

cat > "${STAGE_DIR}/etc/pacman.d/mirrorlist" <<'EOF'
# Yonux Bionic mirrorlist (termux-pacman)
# Server = https://service.termux-pacman.dev/main/aarch64
EOF

cat > "${STAGE_DIR}/etc/pacman.d/mirrorlist-glibc" <<'EOF'
# Yonux Glibc mirrorlist (glibc-packages)
# Server = https://service.termux-pacman.dev/glibc/aarch64
EOF

cat > "${STAGE_DIR}/etc/resolv.conf" <<'EOF'
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF

cat > "${STAGE_DIR}/etc/profile" <<'EOF'
# Yonux default shell profile
export PREFIX="/data/data/io.yonuxos/files/usr"
export GLIBC_PREFIX="${PREFIX}/glibc"
export HOME="/data/data/io.yonuxos/files/home"
export TMPDIR="${PREFIX}/tmp"
export XDG_RUNTIME_DIR="${TMPDIR}/runtime"
export PATH="${PREFIX}/bin:${GLIBC_PREFIX}/bin:/system/bin"
export TERM="xterm-256color"
export COLORTERM="truecolor"
export LANG="en_US.UTF-8"

if [ -t 1 ] && [ "${YONUX_FAILSAFE:-0}" != "1" ]; then
  printf '\033[38;2;0;229;163m'
  printf ' __   __                      \n'
  printf ' \\ \\ / /__  _ __  _   ___  __ \n'
  printf '  \\ V / _ \\| '\''_ \\| | | \\ \\/ / \n'
  printf '   | | (_) | | | | |_| |>  <  \n'
  printf '   |_|\\___/|_| |_|\\__,_/_/\\_\\ \n'
  printf '\033[0m'
  printf ' Yonux — Native TUI-First Linux + X11 On-Demand (No PRoot / No Root)\n'
  printf ' Commands: yonuxctl | x11-start | x11-stop | gpu-driver | perf-run | pack-ctl\n\n'
fi
EOF

cat > "${STAGE_DIR}/glibc/etc/ld.so.preload" <<'EOF'
# Loaded exclusively by glibc ld-linux-aarch64.so.1 (ignored by Android Bionic linker64)
/data/data/io.yonuxos/files/usr/glibc/lib/libglibc_compat.so
/data/data/io.yonuxos/files/usr/glibc/lib/libandroid-shmem.so
EOF

ARCHIVE_PATH="${OUT_DIR}/bootstrap-tui-bionic.tar.zst"
SIG_PATH="${OUT_DIR}/bootstrap-tui-bionic.sig"

echo "=== Compressing bootstrap archive with zstd -19 ==="
tar -C "${STAGE_DIR}" -cf - . | zstd -19 -T0 -f -o "${ARCHIVE_PATH}"

echo "=== Signing and auditing 16KB ELF alignment ==="
"${HOST_TERMCTL}" pack-ctl sign "${ARCHIVE_PATH}" "bootstrap-tui-bionic" "0.1.0" "${SECRET_FILE}" "${SIG_PATH}"
cp -f "${PUBKEY_FILE}" "${OUT_DIR}/pubkey.hex"
"${HOST_TERMCTL}" pack-ctl verify "${ARCHIVE_PATH}" "${SIG_PATH}" "${PUBKEY_FILE}" --check-16kb

ls -lh "${OUT_DIR}"
