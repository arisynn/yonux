#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
SECRETS_DIR="${ROOT_DIR}/secrets"
KEYSTORE="${SECRETS_DIR}/yonux-release.jks"

mkdir -p "${SECRETS_DIR}"
if [[ ! -f "${KEYSTORE}" ]]; then
  echo "=== Creating deterministic local Yonux release keystore ==="
  keytool -genkeypair -v \
    -keystore "${KEYSTORE}" \
    -storetype JKS \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -alias yonux \
    -storepass yonuxdevpass \
    -keypass yonuxdevpass \
    -dname "CN=Yonux, OU=Terminal, O=Yonux Project, L=Jakarta, S=JK, C=ID"
fi
echo "Keystore ready: ${KEYSTORE}"
