#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles Box64 ARM64 for Yonux Glibc prefix with ARM DynaRec + PAGE16K support.
YONUX_GLIBC_PREFIX="/data/data/io.yonuxos/files/usr/glibc"
SRC_DIR="${1:-./box64-src}"
BUILD_DIR="${2:-./build-box64}"

cmake -S "${SRC_DIR}" -B "${BUILD_DIR}" -G Ninja \
  -DCMAKE_BUILD_TYPE=RelWithDebInfo \
  -DCMAKE_INSTALL_PREFIX="${YONUX_GLIBC_PREFIX}" \
  -DCMAKE_C_FLAGS="-O3" \
  -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
  -DARM_DYNAREC=ON \
  -DPAGE16K=ON \
  -DSD8G2=OFF \
  -DSAVE_MEM=0 \
  -DBOX32=OFF

# Wrapped ARM64 native SONAMEs expected at runtime:
# libvulkan.so.1, libGL.so.1, libEGL.so.1, libX11.so.6, libxcb.so.1,
# libxrandr.so.2, libxkbcommon.so.0, libSDL2-2.0.so.0, libgtk-3.so.0, libpulse.so.0
cmake --build "${BUILD_DIR}" -j"$(nproc)"
echo "Box64 ARM_DYNAREC + PAGE16K built in ${BUILD_DIR}"
