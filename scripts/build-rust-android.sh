#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
RUST_DIR="${ROOT_DIR}/rust-core"

ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_HOME}/ndk/28.0.13004108}"
TOOLCHAIN_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin"

if [[ ! -d "${TOOLCHAIN_BIN}" ]]; then
  echo "ERROR: Android NDK toolchain not found at ${TOOLCHAIN_BIN}" >&2
  exit 1
fi

export CC_aarch64_linux_android="${TOOLCHAIN_BIN}/aarch64-linux-android26-clang"
export CXX_aarch64_linux_android="${TOOLCHAIN_BIN}/aarch64-linux-android26-clang++"
export AR_aarch64_linux_android="${TOOLCHAIN_BIN}/llvm-ar"
export RANLIB_aarch64_linux_android="${TOOLCHAIN_BIN}/llvm-ranlib"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${TOOLCHAIN_BIN}/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

echo "=== Building Yonux rust-core (host release termctl for pack signing) ==="
cargo build --manifest-path "${RUST_DIR}/Cargo.toml" --package termctl --release

echo "=== Cross-compiling Yonux rust-core (aarch64-linux-android release, 16KB aligned) ==="
cargo build --manifest-path "${RUST_DIR}/Cargo.toml" \
  --target aarch64-linux-android \
  --package packmgr-jni \
  --package termctl \
  --release

JNILIBS_DIR="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a"
mkdir -p "${JNILIBS_DIR}"
cp -f "${RUST_DIR}/target/aarch64-linux-android/release/libpackmgr_jni.so" "${JNILIBS_DIR}/libpackmgr_jni.so"

TERMCTL_ARM64="${RUST_DIR}/target/aarch64-linux-android/release/termctl"
JNI_SIZE=$(stat -c%s "${JNILIBS_DIR}/libpackmgr_jni.so")
CTL_SIZE=$(stat -c%s "${TERMCTL_ARM64}")
TOTAL_SIZE=$((JNI_SIZE + CTL_SIZE))

echo "libpackmgr_jni.so : ${JNI_SIZE} bytes"
echo "termctl (arm64)   : ${CTL_SIZE} bytes"
echo "Combined total    : ${TOTAL_SIZE} bytes"

if (( TOTAL_SIZE > 2621440 )); then
  echo "WARNING: Combined Rust footprint exceeds 2.5 MiB (${TOTAL_SIZE} bytes)" >&2
fi

echo "=== Verifying 16KB PT_LOAD alignment of Rust Android outputs ==="
for elf in "${JNILIBS_DIR}/libpackmgr_jni.so" "${TERMCTL_ARM64}"; do
  echo "--- ${elf} ---"
  readelf -l "${elf}" | awk '/LOAD/{print}'
done
