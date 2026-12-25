#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <path-to-apk>" >&2
  exit 2
fi

APK_PATH="$1"
if [[ ! -f "${APK_PATH}" ]]; then
  echo "ERROR: APK not found: ${APK_PATH}" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
ZIPALIGN="${ANDROID_HOME:-/opt/android-sdk}/build-tools/35.0.0/zipalign"
HOST_TERMCTL="${ROOT_DIR}/rust-core/target/release/termctl"
TMP_DIR="$(mktemp -d /tmp/yonux_apk_audit.XXXXXX)"
trap 'rm -rf "${TMP_DIR}"' EXIT

echo "=== 1. Auditing zipalign -P 16 on ${APK_PATH} ==="
"${ZIPALIGN}" -c -v -P 16 4 "${APK_PATH}" | tail -n 15

echo "=== 2. Auditing PT_LOAD alignment of all .so inside APK ==="
python3 - "${APK_PATH}" "${TMP_DIR}" <<'PYEOF'
import os, sys, zipfile
apk_path, out_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, "r") as zf:
    for info in zf.infolist():
        if info.filename.startswith("lib/") and info.filename.endswith(".so"):
            dest = os.path.join(out_dir, os.path.basename(info.filename))
            with zf.open(info) as src, open(dest, "wb") as dst:
                dst.write(src.read())
        elif info.filename.startswith("assets/bootstrap/"):
            dest_dir = os.path.join(out_dir, "bootstrap")
            os.makedirs(dest_dir, exist_ok=True)
            dest = os.path.join(dest_dir, os.path.basename(info.filename))
            with zf.open(info) as src, open(dest, "wb") as dst:
                dst.write(src.read())
PYEOF

FAIL=0
for so in "${TMP_DIR}"/*.so; do
  [[ -e "${so}" ]] || continue
  ALIGN_HEX=$(readelf -lW "${so}" | awk '/LOAD/{print $NF}' | sort -u | tr '\n' ' ')
  echo "  $(basename "${so}") ($(stat -c%s "${so}") bytes) -> PT_LOAD p_align: ${ALIGN_HEX}"
  for a in ${ALIGN_HEX}; do
    VAL=$((a))
    if (( VAL < 16384 )); then
      echo "  FAIL: $(basename "${so}") has PT_LOAD alignment ${a} < 0x4000" >&2
      FAIL=1
    fi
  done
done

if [[ -f "${TMP_DIR}/bootstrap/bootstrap-tui-bionic.tar.zst" && -x "${HOST_TERMCTL}" ]]; then
  echo "=== 3. Auditing signed bootstrap archive & 16KB ELF contents ==="
  "${HOST_TERMCTL}" pack-ctl verify \
    "${TMP_DIR}/bootstrap/bootstrap-tui-bionic.tar.zst" \
    "${TMP_DIR}/bootstrap/bootstrap-tui-bionic.sig" \
    "${TMP_DIR}/bootstrap/pubkey.hex" \
    --check-16kb
fi

echo "=== 4. Auditing Rust footprint & APK size ==="
JNI_SO="${TMP_DIR}/libpackmgr_jni.so"
TERMCTL_ARM64="${ROOT_DIR}/rust-core/target/aarch64-linux-android/release/termctl"
if [[ -f "${JNI_SO}" && -f "${TERMCTL_ARM64}" ]]; then
  JSZ=$(stat -c%s "${JNI_SO}")
  TSZ=$(stat -c%s "${TERMCTL_ARM64}")
  SUM=$((JSZ + TSZ))
  echo "  libpackmgr_jni.so : ${JSZ} bytes"
  echo "  termctl (arm64)   : ${TSZ} bytes"
  echo "  Combined Rust     : ${SUM} bytes ($((SUM / 1024)) KiB)"
  if (( SUM > 2621440 )); then
    echo "  FAIL: Combined Rust footprint exceeds 2.5 MiB!" >&2
    FAIL=1
  fi
fi

APK_SIZE=$(stat -c%s "${APK_PATH}")
echo "  APK size          : ${APK_SIZE} bytes ($(awk "BEGIN{printf \"%.2f\", ${APK_SIZE}/1048576}") MiB)"

echo "=== 5. Auditing Play Protect Enhanced Fraud Protection manifest hygiene ==="
AAPT2="${ANDROID_HOME:-/opt/android-sdk}/build-tools/35.0.0/aapt2"
if [[ -x "${AAPT2}" ]]; then
  FORBIDDEN_HITS=$("${AAPT2}" dump xmltree --file AndroidManifest.xml "${APK_PATH}" \
    | grep -i -E 'BIND_ACCESSIBILITY_SERVICE|AccessibilityService|BIND_NOTIFICATION_LISTENER_SERVICE|READ_SMS|RECEIVE_SMS|REQUEST_INSTALL_PACKAGES' || true)
  if [[ -n "${FORBIDDEN_HITS}" ]]; then
    echo "  FAIL: Forbidden sideload-blocking permission/service found in merged AndroidManifest.xml:" >&2
    echo "${FORBIDDEN_HITS}" >&2
    FAIL=1
  else
    echo "  PASS: 0 forbidden permissions/services (no BIND_ACCESSIBILITY_SERVICE / REQUEST_INSTALL_PACKAGES / SMS / NotificationListener)"
  fi
fi

if (( FAIL != 0 )); then
  echo "AUDIT FAILED" >&2
  exit 1
fi
echo "=== YONUX 16KB & SECURITY AUDIT PASSED ==="
