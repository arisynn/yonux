#!/usr/bin/env bash
set -euo pipefail

# Builds minimal PulseAudio daemon with module-aaudio-sink for Yonux :x11 on-demand mode.
YONUX_PREFIX="/data/data/io.yonuxos/files/usr"
PA_SRC="${1:-./pulseaudio-src}"
BUILD_DIR="${2:-./build-pa}"

meson setup "${BUILD_DIR}" "${PA_SRC}" \
  --prefix="${YONUX_PREFIX}" \
  --buildtype=release \
  -Dc_link_args="-Wl,-z,max-page-size=16384" \
  -Ddatabase=simple \
  -Dtests=false \
  -Dman=false \
  -Dalsa=disabled \
  -Dbluez5=disabled \
  -Ddbus=disabled \
  -Dgtk=disabled \
  -Dx11=disabled \
  -Dopenssl=disabled \
  -Dsystemd=disabled

ninja -C "${BUILD_DIR}" -j"$(nproc)"
echo "PulseAudio minimal built in ${BUILD_DIR} (run with: pulseaudio --exit-idle-time=60 -n -F default.pa)"
