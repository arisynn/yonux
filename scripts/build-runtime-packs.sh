#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
HOST_TERMCTL="${ROOT_DIR}/rust-core/target/release/termctl"
ARM64_TERMCTL="${ROOT_DIR}/rust-core/target/aarch64-linux-android/release/termctl"
SECRETS_DIR="${ROOT_DIR}/secrets"
PUBKEY_FILE="${SECRETS_DIR}/yonux_pack_pubkey.hex"
SECRET_FILE="${SECRETS_DIR}/yonux_pack_secret.key"
BOOTSTRAP_OUT="${ROOT_DIR}/app/src/main/assets/bootstrap"
PACKS_OUT="${ROOT_DIR}/dist/packs"
CACHE_DIR="/tmp/yonux_pack_cache"
WORK_DIR="$(mktemp -d /tmp/yonux_pack_work.XXXXXX)"
trap 'rm -rf "${WORK_DIR}"' EXIT

mkdir -p "${CACHE_DIR}" "${SECRETS_DIR}" "${BOOTSTRAP_OUT}" "${PACKS_OUT}"

if [[ ! -x "${HOST_TERMCTL}" || ! -x "${ARM64_TERMCTL}" ]]; then
  echo "ERROR: Build rust-core first (./scripts/build-rust-android.sh)" >&2
  exit 1
fi

if [[ ! -f "${PUBKEY_FILE}" || ! -f "${SECRET_FILE}" ]]; then
  "${HOST_TERMCTL}" pack-ctl keygen "${PUBKEY_FILE}" "${SECRET_FILE}"
fi

echo "=== Step 1: Downloading termux-pacman bootstrap & repo indexes ==="
BOOT_ZIP="${CACHE_DIR}/bootstrap-aarch64.zip"
if [[ ! -f "${BOOT_ZIP}" ]]; then
  curl -fsSL --retry 3 -o "${BOOT_ZIP}" \
    "https://github.com/termux-pacman/termux-packages/releases/download/bootstrap-2026.12.20-r1%2Bpacman.android-7/bootstrap-aarch64.zip"
fi

for repo in main x11 gpkg; do
  IDX="${CACHE_DIR}/${repo}.json"
  if [[ ! -f "${IDX}" ]]; then
    ok=0
    for mirror in https://ftp.agdsn.de/termux-pacman https://mirror.clarkson.edu/termux-pacman https://sync.termux-pacman.dev; do
      if curl -fsSL --connect-timeout 5 --max-time 8 -o "${IDX}.part" "${mirror}/${repo}/aarch64/${repo}.json"; then
        mv "${IDX}.part" "${IDX}"
        ok=1
        break
      fi
      rm -f "${IDX}.part"
    done
    if (( ok == 0 )); then
      echo "ERROR: failed downloading ${repo}.json from all mirrors" >&2
      exit 1
    fi
  fi
done

echo "=== Step 2: Building REAL relocated bootstrap-tui-bionic.tar.zst ==="
BOOT_STAGE="${WORK_DIR}/bootstrap_usr"
mkdir -p "${BOOT_STAGE}"

python3 - "${BOOT_ZIP}" "${BOOT_STAGE}" <<'PYEOF'
import os, stat, sys, zipfile
zip_path, dest = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(zip_path, "r") as zf:
    for info in zf.infolist():
        name = info.filename
        if name == "SYMLINKS.txt":
            continue
        target = os.path.join(dest, name)
        if info.is_dir():
            os.makedirs(target, exist_ok=True)
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with zf.open(info, "r") as src, open(target, "wb") as dst:
            dst.write(src.read())
        mode = (info.external_attr >> 16) & 0o7777
        if mode == 0:
            mode = 0o755 if name.startswith(("bin/", "libexec/")) else 0o644
        os.chmod(target, mode)

    # Materialize SYMLINKS.txt ("target←linkpath") with io.yonuxos relocation
    if "SYMLINKS.txt" in zf.namelist():
        raw = zf.read("SYMLINKS.txt").decode("utf-8")
        count = 0
        for line in raw.splitlines():
            if not line or "←" not in line:
                continue
            link_target, link_rel = line.split("←", 1)
            link_target = link_target.replace("/data/data/com.termux", "/data/data/io.yonuxos")
            link_path = os.path.join(dest, link_rel)
            if link_target.startswith("/data/data/io.yonuxos/files/usr/"):
                rel_inside = link_target[len("/data/data/io.yonuxos/files/usr/"):]
                target_on_disk = os.path.join(dest, rel_inside)
                link_target = os.path.relpath(target_on_disk, os.path.dirname(link_path))
            os.makedirs(os.path.dirname(link_path), exist_ok=True)
            if os.path.lexists(link_path):
                os.unlink(link_path)
            os.symlink(link_target, link_path)
            count += 1
        print(f"Materialized {count} symlinks from SYMLINKS.txt")
PYEOF

# Install patchelf (main) and xkeyboard-config (x11, ~384 KB, 0 deps) for Xlorie XKB support
python3 - "${CACHE_DIR}" "${BOOT_STAGE}" "${HOST_TERMCTL}" <<'PYEOF'
import hashlib, json, os, subprocess, sys, urllib.request
cache, dest, termctl = sys.argv[1], sys.argv[2], sys.argv[3]
for repo, pkg_name in (("main", "patchelf"), ("x11", "xkeyboard-config")):
    idx = json.loads(open(os.path.join(cache, f"{repo}.json")).read())
    entry = idx[pkg_name]
    fn = entry["FILENAME"]
    pkg_path = os.path.join(cache, fn)
    if not os.path.exists(pkg_path):
        last_err = None
        for m in ("https://ftp.agdsn.de/termux-pacman", "https://mirror.clarkson.edu/termux-pacman", "https://sync.termux-pacman.dev"):
            try:
                url = f"{m}/{repo}/aarch64/{fn}"
                print(f"Downloading {repo}/{pkg_name} -> {fn} ({m})")
                with urllib.request.urlopen(url, timeout=15) as r, open(pkg_path + ".part", "wb") as w:
                    w.write(r.read())
                os.replace(pkg_path + ".part", pkg_path)
                last_err = None
                break
            except Exception as e:
                last_err = e
        if last_err is not None:
            raise last_err
    actual = hashlib.sha256(open(pkg_path, "rb").read()).hexdigest()
    assert actual.lower() == entry["SHA256SUM"].lower(), f"SHA256 mismatch for {fn}"
    subprocess.check_call([termctl, "extract-pkg", pkg_path, dest])
PYEOF
if [[ -d "${BOOT_STAGE}/share/xkeyboard-config-2" && ! -e "${BOOT_STAGE}/share/X11/xkb" ]]; then
  mkdir -p "${BOOT_STAGE}/share/X11"
  ln -sf ../xkeyboard-config-2 "${BOOT_STAGE}/share/X11/xkb"
fi

echo "=== Relocating bootstrap tree (/data/data/com.termux -> /data/data/io.yonuxos) ==="
"${HOST_TERMCTL}" relocate "${BOOT_STAGE}"

# Inject Yonux binaries, shims, and branded configuration
mkdir -p "${BOOT_STAGE}/bin" "${BOOT_STAGE}/lib" "${BOOT_STAGE}/etc/pacman.d/gnupg" \
         "${BOOT_STAGE}/glibc/bin" "${BOOT_STAGE}/glibc/lib" \
         "${BOOT_STAGE}/glibc/etc/ssl/certs" \
         "${BOOT_STAGE}/tmp/.X11-unix" "${BOOT_STAGE}/tmp/runtime" \
         "${BOOT_STAGE}/var/cache/yonux-pkg" "${BOOT_STAGE}/var/lib/yonux-pkg"
chmod 0700 "${BOOT_STAGE}/etc/pacman.d/gnupg"

# Remove upstream Termux-branded login/second-stage profile scripts
rm -f "${BOOT_STAGE}/etc/profile.d/01-termux-bootstrap-second-stage-fallback.sh" \
      "${BOOT_STAGE}/etc/profile.d/init-termux-properties.sh"

cp -f "${ARM64_TERMCTL}" "${BOOT_STAGE}/bin/termctl"
chmod 0755 "${BOOT_STAGE}/bin/termctl"
for alias_name in yonuxctl yonux-pkg x11-start x11-stop pack-ctl gpu-driver perf-run grun run-x64 fake-root sudo yonuxos as-shell fix-phantom-killer; do
  ln -sf termctl "${BOOT_STAGE}/bin/${alias_name}"
done
ln -sf ../../bin/termctl "${BOOT_STAGE}/glibc/bin/sudo"
ln -sf ../../bin/termctl "${BOOT_STAGE}/glibc/bin/yonuxos"

cp -f "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libtermux_exec.so" "${BOOT_STAGE}/lib/libtermux_exec.so"
cp -f "${ROOT_DIR}/runtime-builder/bionic-bootstrap/build/libandroid-shmem.so" "${BOOT_STAGE}/lib/libandroid-shmem.so"
cp -f "${ROOT_DIR}/runtime-builder/glibc-compat-preload/build/libglibc_compat.so" "${BOOT_STAGE}/glibc/lib/libglibc_compat.so"
cp -f "${ROOT_DIR}/runtime-builder/android-shmem/build/libandroid-shmem.so" "${BOOT_STAGE}/glibc/lib/libandroid-shmem.so"
cp -f "${ROOT_DIR}/runtime-builder/fake-root-shim/build/libfakeroot_state.so" "${BOOT_STAGE}/glibc/lib/libfakeroot_state.so"
chmod 0755 \
  "${BOOT_STAGE}/lib/libtermux_exec.so" \
  "${BOOT_STAGE}/lib/libandroid-shmem.so" \
  "${BOOT_STAGE}/glibc/lib/libglibc_compat.so" \
  "${BOOT_STAGE}/glibc/lib/libandroid-shmem.so" \
  "${BOOT_STAGE}/glibc/lib/libfakeroot_state.so"

cp -f "${ROOT_DIR}/runtime-builder/bionic-bootstrap/pacman.conf" "${BOOT_STAGE}/etc/pacman.conf"
cp -f "${PUBKEY_FILE}" "${BOOT_STAGE}/etc/pack_pubkey.hex"

cat > "${BOOT_STAGE}/etc/pacman.d/mirrorlist" <<'EOF'
Server = https://ftp.agdsn.de/termux-pacman/$repo/$arch
Server = https://mirror.clarkson.edu/termux-pacman/$repo/$arch
Server = https://sync.termux-pacman.dev/$repo/$arch
EOF
cat > "${BOOT_STAGE}/etc/pacman.d/mirrorlist-glibc" <<'EOF'
Server = https://ftp.agdsn.de/termux-pacman/gpkg/$arch
Server = https://mirror.clarkson.edu/termux-pacman/gpkg/$arch
Server = https://sync.termux-pacman.dev/gpkg/$arch
EOF
cat > "${BOOT_STAGE}/etc/pacman.d/mirrorlist-yonux" <<'EOF'
Server = https://github.com/arisynn/yonux-packages/releases/download/repo-$arch
EOF

cat > "${BOOT_STAGE}/bin/pkg" <<'EOF'
#!/data/data/io.yonuxos/files/usr/bin/bash
set -euo pipefail

cmd="${1:-help}"
shift || true

case "${cmd}" in
  update|up|sync)
    yonux-pkg update
    if command -v pacman >/dev/null 2>&1; then
      pacman -Sy || true
    fi
    ;;
  search|s)
    [[ $# -ge 1 ]] || { echo "Usage: pkg search <query>" >&2; exit 2; }
    if command -v pacman >/dev/null 2>&1; then
      pacman -Ss "$*" 2>/dev/null || true
    fi
    yonux-pkg search "$*"
    ;;
  info|show)
    [[ $# -ge 1 ]] || { echo "Usage: pkg info <package>" >&2; exit 2; }
    yonux-pkg info "$1"
    ;;
  install|in|i)
    [[ $# -ge 1 ]] || { echo "Usage: pkg install <pkg...>" >&2; exit 2; }
    yonux_pkgs=()
    upstream_pkgs=()
    for p in "$@"; do
      if [[ "${p}" == yonux-* ]]; then
        yonux_pkgs+=("${p}")
      else
        upstream_pkgs+=("${p}")
      fi
    done
    if (( ${#yonux_pkgs[@]} > 0 )); then
      pacman -S --noconfirm "${yonux_pkgs[@]}"
    fi
    if (( ${#upstream_pkgs[@]} > 0 )); then
      yonux-pkg install "${upstream_pkgs[@]}"
    fi
    ;;
  *)
    echo "Yonux Hybrid Package Manager (pkg)"
    echo "  pkg update               Sync upstream (main/x11/gpkg) + [yonux] GitHub Releases repo"
    echo "  pkg search <query>       Search packages across [yonux] and termux-pacman"
    echo "  pkg info <name>          Show package metadata"
    echo "  pkg install <pkg...>     Install yonux-* via pacman [yonux], others via relocating yonux-pkg"
    ;;
esac
EOF
chmod 0755 "${BOOT_STAGE}/bin/pkg"

rm -f "${BOOT_STAGE}/etc/resolv.conf" "${BOOT_STAGE}/etc/motd" "${BOOT_STAGE}/etc/motd-playstore" "${BOOT_STAGE}/etc/motd.sh" "${BOOT_STAGE}/etc/bash.bashrc" "${BOOT_STAGE}/etc/profile"
cat > "${BOOT_STAGE}/etc/resolv.conf" <<'EOF'
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF

cat > "${BOOT_STAGE}/etc/motd" <<'EOF'
YonuxOS v0.2.2 — Native Linux Terminal + X11 On-Demand (No PRoot / No Root)
Quick: yonuxos --root | yonux-pkg | pack-ctl | x11-start | sudo
EOF
cp -f "${BOOT_STAGE}/etc/motd" "${BOOT_STAGE}/etc/motd-playstore"
cat > "${BOOT_STAGE}/etc/motd.sh" <<'EOF'
#!/data/data/io.yonuxos/files/usr/bin/bash
if [ ! -f "${HOME}/.hushlogin" ] && [ -r "/data/data/io.yonuxos/files/usr/etc/motd" ]; then
  cat "/data/data/io.yonuxos/files/usr/etc/motd"
fi
EOF
chmod 0755 "${BOOT_STAGE}/etc/motd.sh"

cat > "${BOOT_STAGE}/etc/bash.bashrc" <<'EOF'
# YonuxOS interactive bash configuration
shopt -s histappend histverify checkwinsize
export HISTCONTROL=ignoreboth
PROMPT_DIRTRIM=2

if [ "${YONUXOS_MODE:-0}" = "1" ]; then
  if [ "${YONUX_FAKE_ROOT:-0}" = "1" ]; then
    PS1='\[\033[1;32m\]root@yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;32m\]#\[\033[0m\] '
  else
    PS1='\[\033[1;36m\]yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;36m\]$\[\033[0m\] '
  fi
else
  PS1='\[\033[38;2;0;229;163m\]yonux\[\033[0m\] \[\033[38;2;139;148;158m\]\W\[\033[0m\] \[\033[38;2;0;229;163m\]$\[\033[0m\] '
fi

if [ -r "/data/data/io.yonuxos/files/usr/share/bash-completion/bash_completion" ]; then
  . "/data/data/io.yonuxos/files/usr/share/bash-completion/bash_completion"
fi
EOF

cat > "${BOOT_STAGE}/etc/profile" <<'EOF'
# YonuxOS login profile (io.yonuxos — exact 31-byte prefix)
export PREFIX="/data/data/io.yonuxos/files/usr"
export GLIBC_PREFIX="${PREFIX}/glibc"
export HOME="/data/data/io.yonuxos/files/home"
export TMPDIR="${PREFIX}/tmp"
export XDG_RUNTIME_DIR="${TMPDIR}/runtime"
export SSL_CERT_FILE="${PREFIX}/etc/tls/cert.pem"
export CURL_CA_BUNDLE="${PREFIX}/etc/tls/cert.pem"
export TERM="${TERM:-xterm-256color}"
export COLORTERM="truecolor"
export LANG="en_US.UTF-8"

# Normalize legacy /data/user/0/... working dir to /data/data/io.yonuxos so bash shows `~`
case "${PWD:-}" in
  /data/user/0/io.yonuxos/files/home*)
    cd "${HOME}${PWD#/data/user/0/io.yonuxos/files/home}" 2>/dev/null || true
    ;;
esac

if [ "${YONUXOS_MODE:-0}" = "1" ]; then
  export PATH="${GLIBC_PREFIX}/bin:${HOME}/.local/bin:${PREFIX}/bin"
else
  export PATH="${PREFIX}/bin:${GLIBC_PREFIX}/bin:/system/bin"
fi

if [ ! -d "${PREFIX}/etc/pacman.d/gnupg" ]; then
  mkdir -p "${PREFIX}/etc/pacman.d/gnupg" && chmod 700 "${PREFIX}/etc/pacman.d/gnupg" 2>/dev/null || true
fi

if [ -n "${BASH_VERSION:-}" ] && [ -r "${PREFIX}/etc/bash.bashrc" ]; then
  . "${PREFIX}/etc/bash.bashrc"
fi

if [ -t 1 ] && [ "${YONUX_FAILSAFE:-0}" != "1" ] && [ ! -f "${HOME}/.hushlogin" ]; then
  printf '\033[38;2;0;229;163m'
  printf ' __   __                      \n'
  printf ' \\ \\ / /__  _ __  _   ___  __ \n'
  printf '  \\ V / _ \\| '\''_ \\| | | \\ \\/ / \n'
  printf '   | | (_) | | | | |_| |>  <  \n'
  printf '   |_|\\___/|_| |_|\\__,_/_/\\_\\ \n'
  printf '\033[0m'
  if [ -r "${PREFIX}/etc/motd" ]; then
    cat "${PREFIX}/etc/motd"
  fi
  printf '\n'
fi
EOF

cat > "${BOOT_STAGE}/glibc/etc/ld.so.preload" <<'EOF'
/data/data/io.yonuxos/files/usr/glibc/lib/libglibc_compat.so
/data/data/io.yonuxos/files/usr/glibc/lib/libandroid-shmem.so
/data/data/io.yonuxos/files/usr/glibc/lib/libfakeroot_state.so
EOF

cat > "${BOOT_STAGE}/glibc/etc/os-release" <<'EOF'
NAME="YonuxOS"
ID=yonuxos
PRETTY_NAME="YonuxOS GNU/Linux (aarch64)"
VERSION_ID="0.2.2"
EOF

cat > "${BOOT_STAGE}/glibc/etc/passwd" <<'EOF'
root:x:0:0:root:/root:/bin/bash
yonux:x:1000:1000:Yonux User:/data/data/io.yonuxos/files/home:/data/data/io.yonuxos/files/usr/glibc/bin/bash
EOF

cat > "${BOOT_STAGE}/glibc/etc/group" <<'EOF'
root:x:0:
yonux:x:1000:
EOF

cat > "${BOOT_STAGE}/glibc/etc/hosts" <<'EOF'
127.0.0.1 localhost yonuxos
::1       localhost ip6-localhost ip6-loopback
EOF

cp -f "${BOOT_STAGE}/etc/resolv.conf" "${BOOT_STAGE}/glibc/etc/resolv.conf"
ln -sf ../../../../etc/tls/cert.pem "${BOOT_STAGE}/glibc/etc/ssl/certs/ca-certificates.crt"
ln -sf ../../../etc/tls/cert.pem "${BOOT_STAGE}/glibc/etc/ssl/cert.pem"

cat > "${BOOT_STAGE}/glibc/etc/profile" <<'EOF'
# YonuxOS Glibc-first login profile
export PREFIX="/data/data/io.yonuxos/files/usr"
export GLIBC_PREFIX="${PREFIX}/glibc"
export HOME="/data/data/io.yonuxos/files/home"
export TMPDIR="${PREFIX}/tmp"
export XDG_RUNTIME_DIR="${TMPDIR}/runtime"
export SSL_CERT_FILE="${PREFIX}/etc/tls/cert.pem"
export CURL_CA_BUNDLE="${PREFIX}/etc/tls/cert.pem"
export REQUESTS_CA_BUNDLE="${PREFIX}/etc/tls/cert.pem"
export GIT_SSL_CAINFO="${PREFIX}/etc/tls/cert.pem"
export TERM="${TERM:-xterm-256color}"
export COLORTERM="truecolor"
export LANG="en_US.UTF-8"

case "${PWD:-}" in
  /data/user/0/io.yonuxos/files/home*)
    cd "${HOME}${PWD#/data/user/0/io.yonuxos/files/home}" 2>/dev/null || true
    ;;
esac

if [ "${YONUXOS_MODE:-0}" = "1" ]; then
  export PATH="${GLIBC_PREFIX}/bin:${HOME}/.local/bin:${PREFIX}/bin"
  if [ "${YONUX_FAKE_ROOT:-0}" = "1" ]; then
    export PS1='\[\033[1;32m\]root@yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;32m\]#\[\033[0m\] '
  else
    export PS1='\[\033[1;36m\]yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;36m\]$\[\033[0m\] '
  fi
else
  export PATH="${GLIBC_PREFIX}/bin:${PREFIX}/bin:/system/bin"
fi

if [ -n "${BASH_VERSION:-}" ] && [ -r "${GLIBC_PREFIX}/etc/bash.bashrc" ]; then
  . "${GLIBC_PREFIX}/etc/bash.bashrc"
fi
EOF

cat > "${BOOT_STAGE}/glibc/etc/bash.bashrc" <<'EOF'
# YonuxOS interactive Glibc bash configuration
[[ $- != *i* ]] && return
shopt -s histappend histverify checkwinsize
export HISTCONTROL=ignoreboth
PROMPT_DIRTRIM=2

case "${PWD:-}" in
  /data/user/0/io.yonuxos/files/home*)
    cd "/data/data/io.yonuxos/files/home${PWD#/data/user/0/io.yonuxos/files/home}" 2>/dev/null || true
    ;;
esac

if [ "${YONUXOS_MODE:-0}" = "1" ]; then
  if [ "${YONUX_FAKE_ROOT:-0}" = "1" ]; then
    PS1='\[\033[1;32m\]root@yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;32m\]#\[\033[0m\] '
  else
    PS1='\[\033[1;36m\]yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;36m\]$\[\033[0m\] '
  fi
else
  PS1='\[\033[38;2;0;229;163m\]yonux\[\033[0m\] \[\033[38;2;139;148;158m\]\W\[\033[0m\] \[\033[38;2;0;229;163m\]$\[\033[0m\] '
fi

if [ -r "/data/data/io.yonuxos/files/usr/glibc/share/bash-completion/bash_completion" ]; then
  . "/data/data/io.yonuxos/files/usr/glibc/share/bash-completion/bash_completion"
fi
EOF

echo "=== Asserting ZERO stale /data/data/com.termux references in bootstrap ==="
python3 - "${BOOT_STAGE}" <<'PYEOF'
import os, sys
root = sys.argv[1]
needle = b"/data/data/com.termux"
hits = []
for dp, dn, fns in os.walk(root):
    for fn in fns:
        p = os.path.join(dp, fn)
        if os.path.islink(p):
            if "/data/data/com.termux" in os.readlink(p):
                hits.append(("symlink", p, os.readlink(p)))
        elif os.path.isfile(p):
            rel = os.path.relpath(p, root)
            if rel == "bin/termctl":
                continue
            if needle in open(p, "rb").read():
                hits.append(("file", p))
if hits:
    print("FAIL stale com.termux refs:", hits[:10], file=sys.stderr)
    sys.exit(1)
print("PASS: 0 stale /data/data/com.termux references in all upstream bootstrap files")
PYEOF

BOOT_ARCHIVE="${BOOTSTRAP_OUT}/bootstrap-tui-bionic.tar.zst"
BOOT_SIG="${BOOTSTRAP_OUT}/bootstrap-tui-bionic.sig"
python3 - "${BOOT_STAGE}" <<'PYEOF'
import os, sys
root = sys.argv[1]
prefix = "/data/data/io.yonuxos/files/usr/"
for dp, dn, fns in os.walk(root):
    for fn in fns:
        p = os.path.join(dp, fn)
        if os.path.islink(p):
            t = os.readlink(p)
            if t.startswith(prefix):
                rel_t = os.path.relpath(os.path.join(root, t[len(prefix):]), dp)
                os.unlink(p)
                os.symlink(rel_t, p)
PYEOF
tar -C "${BOOT_STAGE}" -cf - . | zstd -19 -T0 -f -o "${BOOT_ARCHIVE}"
"${HOST_TERMCTL}" pack-ctl sign "${BOOT_ARCHIVE}" "bootstrap-tui-bionic" "2026.12.20-yonux1" "${SECRET_FILE}" "${BOOT_SIG}"
cp -f "${PUBKEY_FILE}" "${BOOTSTRAP_OUT}/pubkey.hex"
"${HOST_TERMCTL}" pack-ctl verify "${BOOT_ARCHIVE}" "${BOOT_SIG}" "${PUBKEY_FILE}" --check-16kb

echo "=== Step 3: Building signed on-demand runtime packs in dist/packs/ ==="
build_gpkg_pack() {
  local pack_name="$1"
  local pack_ver="$2"
  local out_file="${PACKS_OUT}/${pack_name}.tar.zst"
  local sig_file="${PACKS_OUT}/${pack_name}.sig"
  shift 2
  local stage="${WORK_DIR}/stage_${pack_name}"
  mkdir -p "${stage}"

  python3 - "${CACHE_DIR}" "${stage}" "${HOST_TERMCTL}" "$@" <<'PYEOF'
import hashlib, json, os, subprocess, sys, urllib.request
cache, dest, termctl = sys.argv[1], sys.argv[2], sys.argv[3]
roots = sys.argv[4:]
skip_pkgs = set()
if roots and roots[0].startswith("--skip="):
    skip_pkgs = set(roots[0][7:].split(","))
    roots = roots[1:]

gpkg = json.loads(open(os.path.join(cache, "gpkg.json")).read())

def strip_ver(d):
    for sep in ("=", "<", ">", ":"):
        d = d.split(sep, 1)[0]
    return d.strip()

def get_deps(entry):
    d = entry.get("DEPENDS", [])
    if isinstance(d, str):
        return [strip_ver(x) for x in d.split() if x.strip()]
    return [strip_ver(x) for x in d if x.strip()]

order, seen = [], set()
stack = list(reversed(roots))
while stack:
    n = stack.pop()
    if n in seen or n in skip_pkgs or n not in gpkg:
        continue
    seen.add(n)
    for dep in get_deps(gpkg[n]):
        if dep not in seen and dep not in skip_pkgs:
            stack.append(dep)
    order.append(n)

print(f"Resolved {len(order)} packages: {order}")
for n in order:
    e = gpkg[n]
    fn = e["FILENAME"]
    pkg_path = os.path.join(cache, fn)
    if not os.path.exists(pkg_path):
        last_err = None
        for m in ("https://ftp.agdsn.de/termux-pacman", "https://mirror.clarkson.edu/termux-pacman", "https://sync.termux-pacman.dev"):
            try:
                url = f"{m}/gpkg/aarch64/{fn}"
                print(f"  Downloading gpkg/{n} ({e['CSIZE']} bytes) from {m}...")
                with urllib.request.urlopen(url, timeout=25) as r, open(pkg_path + ".part", "wb") as w:
                    w.write(r.read())
                os.replace(pkg_path + ".part", pkg_path)
                last_err = None
                break
            except Exception as exc:
                last_err = exc
        if last_err is not None:
            raise last_err
    actual = hashlib.sha256(open(pkg_path, "rb").read()).hexdigest()
    assert actual.lower() == e["SHA256SUM"].lower(), f"SHA256 mismatch for {fn}: {actual}"
    subprocess.check_call([termctl, "extract-pkg", pkg_path, dest])
PYEOF

  # Inject pack-specific shims/configs
  if [[ "${pack_name}" == "pack-glibc-arm64" ]]; then
    # Preserve Yonux native Rust `bin/grun -> termctl` instead of upstream shell wrapper
    rm -f "${stage}/bin/grun"
    rmdir "${stage}/bin" 2>/dev/null || true
    mkdir -p "${stage}/glibc/bin" "${stage}/glibc/lib" "${stage}/glibc/etc/ssl/certs"
    if [[ -e "${stage}/glibc/bin/bash" && ! -e "${stage}/glibc/bin/sh" ]]; then
      ln -sf bash "${stage}/glibc/bin/sh"
    fi
    ln -sf ../../bin/termctl "${stage}/glibc/bin/sudo"
    ln -sf ../../bin/termctl "${stage}/glibc/bin/yonuxos"
    cp -f "${ROOT_DIR}/runtime-builder/glibc-compat-preload/build/libglibc_compat.so" "${stage}/glibc/lib/"
    cp -f "${ROOT_DIR}/runtime-builder/android-shmem/build/libandroid-shmem.so" "${stage}/glibc/lib/"
    cp -f "${ROOT_DIR}/runtime-builder/fake-root-shim/build/libfakeroot_state.so" "${stage}/glibc/lib/"
    rm -f "${stage}/glibc/etc/ld.so.preload" \
      "${stage}/glibc/etc/os-release" \
      "${stage}/glibc/etc/passwd" \
      "${stage}/glibc/etc/group" \
      "${stage}/glibc/etc/hosts" \
      "${stage}/glibc/etc/resolv.conf" \
      "${stage}/glibc/etc/profile" \
      "${stage}/glibc/etc/bash.bashrc" \
      "${stage}/glibc/etc/nsswitch.conf" \
      "${stage}/glibc/etc/glibc-tunables.env" \
      "${stage}/glibc/etc/ssl/certs/ca-certificates.crt" \
      "${stage}/glibc/etc/ssl/cert.pem"
    cat > "${stage}/glibc/etc/ld.so.preload" <<'EOF'
/data/data/io.yonuxos/files/usr/glibc/lib/libglibc_compat.so
/data/data/io.yonuxos/files/usr/glibc/lib/libandroid-shmem.so
/data/data/io.yonuxos/files/usr/glibc/lib/libfakeroot_state.so
EOF
    cat > "${stage}/glibc/etc/os-release" <<'EOF'
NAME="YonuxOS"
ID=yonuxos
PRETTY_NAME="YonuxOS GNU/Linux (aarch64)"
VERSION_ID="0.2.2"
EOF
    cat > "${stage}/glibc/etc/passwd" <<'EOF'
root:x:0:0:root:/root:/bin/bash
yonux:x:1000:1000:Yonux User:/data/data/io.yonuxos/files/home:/data/data/io.yonuxos/files/usr/glibc/bin/bash
EOF
    cat > "${stage}/glibc/etc/group" <<'EOF'
root:x:0:
yonux:x:1000:
EOF
    cat > "${stage}/glibc/etc/hosts" <<'EOF'
127.0.0.1 localhost yonuxos
::1       localhost ip6-localhost ip6-loopback
EOF
    cat > "${stage}/glibc/etc/resolv.conf" <<'EOF'
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF
    ln -sf ../../../../etc/tls/cert.pem "${stage}/glibc/etc/ssl/certs/ca-certificates.crt"
    ln -sf ../../../etc/tls/cert.pem "${stage}/glibc/etc/ssl/cert.pem"
    cat > "${stage}/glibc/etc/profile" <<'EOF'
# YonuxOS Glibc-first login profile
export PREFIX="/data/data/io.yonuxos/files/usr"
export GLIBC_PREFIX="${PREFIX}/glibc"
export HOME="/data/data/io.yonuxos/files/home"
export TMPDIR="${PREFIX}/tmp"
export XDG_RUNTIME_DIR="${TMPDIR}/runtime"
export SSL_CERT_FILE="${PREFIX}/etc/tls/cert.pem"
export CURL_CA_BUNDLE="${PREFIX}/etc/tls/cert.pem"
export REQUESTS_CA_BUNDLE="${PREFIX}/etc/tls/cert.pem"
export GIT_SSL_CAINFO="${PREFIX}/etc/tls/cert.pem"
export TERM="${TERM:-xterm-256color}"
export COLORTERM="truecolor"
export LANG="en_US.UTF-8"

case "${PWD:-}" in
  /data/user/0/io.yonuxos/files/home*)
    cd "${HOME}${PWD#/data/user/0/io.yonuxos/files/home}" 2>/dev/null || true
    ;;
esac

if [ "${YONUXOS_MODE:-0}" = "1" ]; then
  export PATH="${GLIBC_PREFIX}/bin:${HOME}/.local/bin:${PREFIX}/bin"
  if [ "${YONUX_FAKE_ROOT:-0}" = "1" ]; then
    export PS1='\[\033[1;32m\]root@yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;32m\]#\[\033[0m\] '
  else
    export PS1='\[\033[1;36m\]yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;36m\]$\[\033[0m\] '
  fi
else
  export PATH="${GLIBC_PREFIX}/bin:${PREFIX}/bin:/system/bin"
fi

if [ -n "${BASH_VERSION:-}" ] && [ -r "${GLIBC_PREFIX}/etc/bash.bashrc" ]; then
  . "${GLIBC_PREFIX}/etc/bash.bashrc"
fi
EOF
    cat > "${stage}/glibc/etc/bash.bashrc" <<'EOF'
# YonuxOS interactive Glibc bash configuration
[[ $- != *i* ]] && return
shopt -s histappend histverify checkwinsize
export HISTCONTROL=ignoreboth
PROMPT_DIRTRIM=2

case "${PWD:-}" in
  /data/user/0/io.yonuxos/files/home*)
    cd "/data/data/io.yonuxos/files/home${PWD#/data/user/0/io.yonuxos/files/home}" 2>/dev/null || true
    ;;
esac

if [ "${YONUXOS_MODE:-0}" = "1" ]; then
  if [ "${YONUX_FAKE_ROOT:-0}" = "1" ]; then
    PS1='\[\033[1;32m\]root@yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;32m\]#\[\033[0m\] '
  else
    PS1='\[\033[1;36m\]yonuxos\[\033[0m\] \[\033[1;34m\]\W\[\033[0m\] \[\033[1;36m\]$\[\033[0m\] '
  fi
else
  PS1='\[\033[38;2;0;229;163m\]yonux\[\033[0m\] \[\033[38;2;139;148;158m\]\W\[\033[0m\] \[\033[38;2;0;229;163m\]$\[\033[0m\] '
fi

if [ -r "/data/data/io.yonuxos/files/usr/glibc/share/bash-completion/bash_completion" ]; then
  . "/data/data/io.yonuxos/files/usr/glibc/share/bash-completion/bash_completion"
fi
EOF
    cat > "${stage}/glibc/etc/nsswitch.conf" <<'EOF'
passwd: files
group: files
hosts: files dns
EOF
    cat > "${stage}/glibc/etc/glibc-tunables.env" <<'EOF'
GLIBC_TUNABLES=glibc.pthread.rseq=0
EOF
  elif [[ "${pack_name}" == "pack-box64-arm64" ]]; then
    mkdir -p "${stage}/glibc/etc"
    cat > "${stage}/glibc/etc/box64.box64rc" <<'EOF'
# Yonux Box64 ARM_DYNAREC presets
[default]
BOX64_DYNAREC_BIGBLOCK=2
BOX64_DYNAREC_FASTNAN=1
BOX64_DYNAREC_STRONGMEM=0
EOF
  fi

  # Relocate any remaining references and normalize internal absolute symlinks to relative paths
  "${HOST_TERMCTL}" relocate "${stage}" >/dev/null
  python3 - "${stage}" <<'PYEOF'
import os, sys
root = sys.argv[1]
prefix = "/data/data/io.yonuxos/files/usr/"
for dp, dn, fns in os.walk(root):
    for fn in fns:
        p = os.path.join(dp, fn)
        if os.path.islink(p):
            t = os.readlink(p)
            if t.startswith(prefix):
                rel_t = os.path.relpath(os.path.join(root, t[len(prefix):]), dp)
                os.unlink(p)
                os.symlink(rel_t, p)
PYEOF
  tar -C "${stage}" -cf - . | zstd -12 -T0 -f -o "${out_file}"
  "${HOST_TERMCTL}" pack-ctl sign "${out_file}" "${pack_name}" "${pack_ver}" "${SECRET_FILE}" "${sig_file}"
  "${HOST_TERMCTL}" pack-ctl verify "${out_file}" "${sig_file}" "${PUBKEY_FILE}" --check-16kb
}

build_gpkg_pack "pack-glibc-arm64" "2.44-yonux3" \
  glibc linux-api-headers-glibc gcc-libs-glibc glibc-runner bash-glibc coreutils-glibc

build_gpkg_pack "pack-gpu-turnip-zink-arm64" "24.2.6-yonux1" \
  --skip=glibc,linux-api-headers-glibc,gcc-libs-glibc,glibc-runner,bash-glibc,coreutils-glibc \
  mesa-vulkan-icd-freedreno-glibc mesa-vulkan-icd-swrast-glibc mesa-glibc \
  vulkan-icd-loader-glibc vulkan-tools-glibc mesa-demos-glibc libx11-glibc

build_gpkg_pack "pack-box64-arm64" "0.4.4-yonux1" \
  --skip=glibc,linux-api-headers-glibc,gcc-libs-glibc,glibc-runner,bash-glibc,coreutils-glibc \
  box64-glibc

echo "=== Step 4: Repacking bleeding-edge Banners-Turnip AdrenoTools driver (Bionic) ==="
TURNIP_ZIP="${CACHE_DIR}/Turnip-v27.0.0-20261225-r2.zip"
if [[ ! -f "${TURNIP_ZIP}" ]]; then
  curl -fsSL --retry 3 -o "${TURNIP_ZIP}" \
    "https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261225-r2/Turnip-v27.0.0-20261225-r2.zip"
fi
TURNIP_STAGE="${WORK_DIR}/stage_turnip_bionic"
mkdir -p "${TURNIP_STAGE}"
python3 - "${TURNIP_ZIP}" "${TURNIP_STAGE}" <<'PYEOF'
import os, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as zf:
    zf.extractall(sys.argv[2])
    print("Turnip AdrenoTools contents:", zf.namelist())
PYEOF
for so in "${TURNIP_STAGE}"/*.so; do
  [[ -f "${so}" ]] || continue
  "${HOST_TERMCTL}" gpu-driver inspect "${so}"
done
TURNIP_OUT="${PACKS_OUT}/driver-turnip-adrenotools-bionic.tar.zst"
TURNIP_SIG="${PACKS_OUT}/driver-turnip-adrenotools-bionic.sig"
tar -C "${TURNIP_STAGE}" -cf - . | zstd -12 -T0 -f -o "${TURNIP_OUT}"
"${HOST_TERMCTL}" pack-ctl sign "${TURNIP_OUT}" "driver-turnip-adrenotools-bionic" "27.0.0-20261225-r2" "${SECRET_FILE}" "${TURNIP_SIG}"
"${HOST_TERMCTL}" pack-ctl verify "${TURNIP_OUT}" "${TURNIP_SIG}" "${PUBKEY_FILE}" --check-16kb

echo "=== Step 4b: Building signed pack-x11-audio-virgl-bionic (PulseAudio AAudio + VirGL + ANGLE) ==="
AUDIO_VIRGL_STAGE="${WORK_DIR}/stage_x11_audio_virgl"
mkdir -p "${AUDIO_VIRGL_STAGE}"
python3 - "${CACHE_DIR}" "${AUDIO_VIRGL_STAGE}" "${HOST_TERMCTL}" <<'PYEOF'
import hashlib, json, os, subprocess, sys, urllib.request
cache, dest, termctl = sys.argv[1], sys.argv[2], sys.argv[3]
main_idx = json.loads(open(os.path.join(cache, "main.json")).read())

def strip_ver(d):
    for sep in ("=", "<", ">", ":"):
        d = d.split(sep, 1)[0]
    return d.strip()

def get_deps(entry):
    d = entry.get("DEPENDS") or []
    if isinstance(d, str):
        return [strip_ver(x) for x in d.split() if x.strip()]
    return [strip_ver(x) for x in d if x.strip()]

# Skip core packages already present in bootstrap-tui-bionic
skip = {"bash", "coreutils", "libandroid-support", "libandroid-glob", "libiconv", "ncurses", "openssl", "zlib", "libbz2", "liblzma", "zstd", "libcurl", "libc++"}
roots = ["pulseaudio", "virglrenderer-android"]
order, seen = [], set()
stack = list(reversed(roots))
while stack:
    n = stack.pop()
    if n in seen or n in skip or n not in main_idx:
        continue
    seen.add(n)
    for dep in get_deps(main_idx[n]):
        if dep not in seen and dep not in skip:
            stack.append(dep)
    order.append(n)

print(f"Resolved {len(order)} main packages for Audio+VirGL: {order}")
for n in order:
    e = main_idx[n]
    fn = e["FILENAME"]
    pkg_path = os.path.join(cache, fn)
    if not os.path.exists(pkg_path):
        last_err = None
        for m in ("https://ftp.agdsn.de/termux-pacman", "https://mirror.clarkson.edu/termux-pacman", "https://sync.termux-pacman.dev"):
            try:
                url = f"{m}/main/aarch64/{fn}"
                print(f"  Downloading main/{n} ({e['CSIZE']} bytes) from {m}...")
                with urllib.request.urlopen(url, timeout=25) as r, open(pkg_path + ".part", "wb") as w:
                    w.write(r.read())
                os.replace(pkg_path + ".part", pkg_path)
                last_err = None
                break
            except Exception as exc:
                last_err = exc
        if last_err is not None:
            raise last_err
    actual = hashlib.sha256(open(pkg_path, "rb").read()).hexdigest()
    assert actual.lower() == e["SHA256SUM"].lower(), f"SHA256 mismatch for {fn}"
    subprocess.check_call([termctl, "extract-pkg", pkg_path, dest])

# Also bundle xkeyboard-config (x11 repo) so $PREFIX/share/X11/xkb is guaranteed available for Xlorie
x11_idx = json.loads(open(os.path.join(cache, "x11.json")).read())
if "xkeyboard-config" in x11_idx:
    xe = x11_idx["xkeyboard-config"]
    xfn = xe["FILENAME"]
    xpkg = os.path.join(cache, xfn)
    if not os.path.exists(xpkg):
        last_err = None
        for m in ("https://ftp.agdsn.de/termux-pacman", "https://mirror.clarkson.edu/termux-pacman", "https://sync.termux-pacman.dev"):
            try:
                url = f"{m}/x11/aarch64/{xfn}"
                print(f"  Downloading x11/xkeyboard-config ({xe['CSIZE']} bytes) from {m}...")
                with urllib.request.urlopen(url, timeout=25) as r, open(xpkg + ".part", "wb") as w:
                    w.write(r.read())
                os.replace(xpkg + ".part", xpkg)
                last_err = None
                break
            except Exception as exc:
                last_err = exc
        if last_err is not None:
            raise last_err
    actual = hashlib.sha256(open(xpkg, "rb").read()).hexdigest()
    assert actual.lower() == xe["SHA256SUM"].lower(), f"SHA256 mismatch for {xfn}"
    subprocess.check_call([termctl, "extract-pkg", xpkg, dest])
PYEOF
if [[ -d "${AUDIO_VIRGL_STAGE}/share/xkeyboard-config-2" && ! -e "${AUDIO_VIRGL_STAGE}/share/X11/xkb" ]]; then
  mkdir -p "${AUDIO_VIRGL_STAGE}/share/X11"
  ln -sf ../xkeyboard-config-2 "${AUDIO_VIRGL_STAGE}/share/X11/xkb"
fi

mkdir -p "${AUDIO_VIRGL_STAGE}/etc/pulse"
cat > "${AUDIO_VIRGL_STAGE}/etc/pulse/default.pa" <<'EOF'
# Yonux On-Demand PulseAudio AAudio profile
load-module module-native-protocol-unix auth-anonymous=1 socket=/data/data/io.yonuxos/files/usr/tmp/pulse.sock
load-module module-aaudio-sink
EOF
"${HOST_TERMCTL}" relocate "${AUDIO_VIRGL_STAGE}" >/dev/null
python3 - "${AUDIO_VIRGL_STAGE}" <<'PYEOF'
import os, sys
root = sys.argv[1]
prefix = "/data/data/io.yonuxos/files/usr/"
for dp, dn, fns in os.walk(root):
    for fn in fns:
        p = os.path.join(dp, fn)
        if os.path.islink(p):
            t = os.readlink(p)
            if t.startswith(prefix):
                rel_t = os.path.relpath(os.path.join(root, t[len(prefix):]), dp)
                os.unlink(p)
                os.symlink(rel_t, p)
PYEOF
AV_OUT="${PACKS_OUT}/pack-x11-audio-virgl-bionic.tar.zst"
AV_SIG="${PACKS_OUT}/pack-x11-audio-virgl-bionic.sig"
tar -C "${AUDIO_VIRGL_STAGE}" -cf - . | zstd -12 -T0 -f -o "${AV_OUT}"
"${HOST_TERMCTL}" pack-ctl sign "${AV_OUT}" "pack-x11-audio-virgl-bionic" "17.0-virgl1.3-yonux2" "${SECRET_FILE}" "${AV_SIG}"
"${HOST_TERMCTL}" pack-ctl verify "${AV_OUT}" "${AV_SIG}" "${PUBKEY_FILE}" --check-16kb

echo "=== Step 5: Generating dist/packs/index.json ==="
python3 - "${PACKS_OUT}" <<'PYEOF'
import json, os, sys
pdir = sys.argv[1]
items = []
for fn in sorted(os.listdir(pdir)):
    if fn.endswith(".sig"):
        m = json.loads(open(os.path.join(pdir, fn)).read())
        m["archive_file"] = fn[:-4] + ".tar.zst"
        m["sig_file"] = fn
        items.append(m)
out = os.path.join(pdir, "index.json")
open(out, "w").write(json.dumps({"schema_version": 1, "brand": "Yonux", "app_id": "io.yonuxos", "packs": items}, indent=2) + "\n")
print(f"Wrote {out} with {len(items)} signed packs")
PYEOF

ls -lh "${BOOTSTRAP_OUT}" "${PACKS_OUT}"
