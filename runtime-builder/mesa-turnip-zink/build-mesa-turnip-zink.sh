#!/usr/bin/env bash
set -euo pipefail

# Builds Mesa Turnip (Adreno KGSL direct + X11 DRI3 WSI) + Zink + Virpipe + Lavapipe (fallback)
# targeting the Yonux Glibc prefix with 16KB ELF alignment.
YONUX_GLIBC_PREFIX="/data/data/io.yonuxos/files/usr/glibc"
MESA_SRC="${1:-./mesa-src}"
BUILD_DIR="${2:-./build-mesa}"

meson setup "${BUILD_DIR}" "${MESA_SRC}" \
  --prefix="${YONUX_GLIBC_PREFIX}" \
  --buildtype=release \
  -Dc_link_args="-Wl,-z,max-page-size=16384" \
  -Dcpp_link_args="-Wl,-z,max-page-size=16384" \
  -Dplatforms=x11 \
  -Dgallium-drivers=zink,virgl,swrast \
  -Dvulkan-drivers=freedreno,swrast \
  -Dfreedreno-kmds=kgsl \
  -Dglx=dri \
  -Degl=enabled \
  -Dgles2=enabled \
  -Ddri3=enabled \
  -Dshader-cache=enabled \
  -Dvideo-codecs= \
  -Dbuild-tests=false

ninja -C "${BUILD_DIR}" -j"$(nproc)"
echo "Mesa Turnip/KGSL + Zink + Virpipe built in ${BUILD_DIR}"
