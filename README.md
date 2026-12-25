# Yonux

**Native TUI-First Linux Terminal + X11 On-Demand (Android Non-Root, No PRoot)**

Yonux (`io.yonuxos`) is a compact single-APK Android environment (`35.18 MiB` release APK, `sideloadApi28` primary + `modernApi35` secondary flavor) engineered for native CPU execution without root or bootloader unlock:

- **Exact 31-Byte Prefix Relocation (`io.yonuxos`):** `io.yonuxos` matches the exact 10-character length of `com.termux`, so `/data/data/io.yonuxos/files/usr` equals `/data/data/com.termux/files/usr` (31 bytes). Relocated `termux-pacman` Bionic and Glibc ELFs run with zero offset shifts and `0` stale `/data/data/com.termux` references.
- **TUI-First, 0 MB Idle X11:** Integrates upstream `termux/termux-app` (`:terminal-emulator` + `:terminal-view`) under `TerminalForegroundService` with WakeLock, DNS sync, Truecolor 24-bit, SGR 1006 Mouse, Extra Keys, multi-tab strip, and `Yonux Failsafe Shell` shortcut. `YonuxApplication` extends `LorieApp` without loading `libXlorie.so` in pure TUI mode.
- **Isolated `:x11` Sub-Process & Real Xorg Launch:** Real `termux/termux-x11` (`:lorie` / `libXlorie.so` via `CmdEntryPoint :0`) and `X11EngineService` run in `io.yonuxos:x11`, spawned lazily on `x11-start [wm/app]` with automatic GPU tier env propagation and PulseAudio AAudio, then cleanly reaped on `x11-stop`.
- **Option A — Hybrid Rust (`rust-core`, `1.97 MiB` / `2,013 KiB` combined):**
  - `packmgr`: `Ed25519` + `SHA-256` signature verification, ZipSlip-safe streaming `.tar.zst`/`.tar.xz` extractor, atomic swap/rollback, exact-length relocator, and `goblin` 16 KB ELF + Bionic/Glibc ABI validator.
  - `termctl` / `yonuxctl` v0.3.0: multicall CLI (`yonux-pkg`, `pack-ctl fetch <glibc|gpu|box64|turnip|all>`, `relocate`, `extract-pkg`, `x11-start`, `x11-stop`, `gpu-driver`, `perf-run`, `grun`, `run-x64`, `fake-root`, `as-shell --pair/--bootstrap/<cmd>`, `fix-phantom-killer`).
  - `adb-tls`: `SPAKE2+` + `rustls` TLS 1.3 + AES-128-GCM Wireless ADB pairing and shell execution with persistent DER identity + opt-in `Shell2000BootReceiver` (`15s` hard `adb_wifi_enabled = 0` watchdog).
- **Pure C Runtime Shims (`runtime-builder/`):** `libglibc_compat.so` (`SIGSYS -> -ENOSYS`, env sanitizer, shebang rewrite, auto `EM_X86_64` Box64 dispatch), `libtermux_exec.so` (Bionic), `libandroid-shmem.so`, and stateful `libfakeroot_state.so` (all 5 ARM64 `.so` verified `0x4000`).
- **4-Tier GPU & `libadrenotools`:** Integrates `bylaws/libadrenotools` into `libyonux_vkproxy.so` for Adreno Turnip KGSL direct loading (and auto-loads installed Bionic AdrenoTools drivers inside `:x11`), plus Host Vulkan Proxy (Xclipse/Mali), VirGL, and Lavapipe fallback.
- **16 KB Page Size Ready & CI Verified:** All 11 `.so` inside both release APKs, the embedded `bootstrap-tui-bionic.tar.zst` (`352` ELFs), and all 4 signed packs in `dist/packs/` (`1,200` ELFs) pass `PT_LOAD p_align >= 0x4000` and `zipalign -P 16`. Automated by `.github/workflows/ci.yml`.

## Pinned Upstream Components

| Component | Source | Revision / Tag |
|---|---|---|
| Terminal engine & view | `termux/termux-app` | `e61a5be` |
| X11 engine (`:lorie`) | `termux/termux-x11` | `9c566ab` |
| Custom Adreno driver loader | `bylaws/libadrenotools` (`linkernsbypass`) | `8fae8ce` (`aa39758`) |
| Bionic bootstrap (`pacman`) | `termux-pacman/termux-packages` | `bootstrap-2026.12.20-r1+pacman.android-7` |
| Glibc / Mesa / Box64 packs | `sync.termux-pacman.dev/gpkg/aarch64` | `glibc 2.44`, `mesa 24.2.6`, `box64-glibc 0.4.4` |
| Bleeding-edge Turnip driver | `The412Banner/Banners-Turnip` | `v27.0.0-20261225-r2` |

## Build & Verification

```bash
cargo test --manifest-path rust-core/Cargo.toml --workspace
./scripts/test-native-shims.sh
./scripts/build-rust-android.sh
./scripts/build-runtime-packs.sh
./scripts/test-arm64-qemu.sh
gradle testSideloadApi28DebugUnitTest testModernApi35DebugUnitTest assembleSideloadApi28Release assembleModernApi35Release --no-daemon
./scripts/verify-16kb-alignment.sh app/build/outputs/apk/sideloadApi28/release/app-sideloadApi28-release.apk
./scripts/verify-16kb-alignment.sh app/build/outputs/apk/modernApi35/release/app-modernApi35-release.apk
```

## On-Device Quick Start (Post-Install)

```bash
# Install optional Glibc, GPU (Turnip/Zink), Box64, and AdrenoTools driver packs:
pack-ctl fetch glibc gpu box64 turnip   # pass --token=$GITHUB_TOKEN for private releases or --base-url=<mirror>

# Start X11 on demand (auto-detects Adreno Turnip / Vulkan Proxy / VirGL / Lavapipe):
x11-start openbox
x11-stop                                # kills :x11 process, 0 MB retained

# Optional UID 2000 Wireless ADB bridge:
as-shell --pair <ip:pair_port> <6-digit-code>
as-shell --bootstrap <ip:connect_port>
as-shell id
fix-phantom-killer
```

## Verified Metrics (Host Build & QEMU)

- **Rust tests:** 13/13 passed (`adb-tls`: 4 incl. persistent DER identity TLS 1.3 + SPAKE2+ loopback, `packmgr`: 7, `termctl`: 2), 0 warnings.
- **C shim tests:** 4/4 host tests passed + 5/5 ARM64 `.so` aligned `0x4000`.
- **Kotlin JUnit tests:** 12/12 passed on `sideloadApi28` + 12/12 passed on `modernApi35`.
- **QEMU ARM64 tests:** 4/4 passed (`GNU bash 5.3.15`, `uname -m -> aarch64`, `PASS_ARM64_FAKEROOT uid=0 gid=0 mode=750`, `Box64 arm64 v0.4.4 Dynarec`).
- **Release APKs (`sideloadApi28` & `modernApi35`):** `36,887,134 bytes` (`35.18 MiB`) each, `zipalign -P 16` passed, 11/11 `.so` `PT_LOAD 0x4000`, embedded bootstrap `27.9 MiB` (`5,023` files, `352` ELFs `0x4000`), combined Rust `2,061,952 bytes` (`2,013 KiB`).
- **Signed on-demand packs (`dist/packs/`):**
  - `pack-glibc-arm64` (`v2.44-yonux1`): `85 MiB` (`19,124` files, `722` ELFs `0x4000`)
  - `pack-gpu-turnip-zink-arm64` (`v24.2.6-yonux1`): `107 MiB` (`9,871` files, `455` ELFs `0x4000`)
  - `pack-box64-arm64` (`v0.4.4-yonux1`): `20.1 MiB` (`31` files, `22` ELFs `0x4000`)
  - `driver-turnip-adrenotools-bionic` (`v27.0.0-20261225-r2`): `2.06 MiB` (`2` files, `1` ELF `0x4000`)

> **Note:** On-device Android runtime verification (KGSL Turnip GPU rendering, live ADPF core pinning, and live Wireless ADB UID 2000 daemon) requires a physical ARM64 Android device.

