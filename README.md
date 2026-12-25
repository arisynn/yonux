# Yonux

**Native TUI-First Linux Terminal + X11 On-Demand (Android Non-Root, No PRoot)**

Yonux (`io.yonuxos`) is a compact single-APK Android environment (`34.71 MiB` release APK, `sideloadApi28` default flavor) engineered for native CPU execution without root or bootloader unlock:

- **Exact 31-Byte Prefix Relocation (`io.yonuxos`):** `io.yonuxos` matches the exact 10-character length of `com.termux`, so `/data/data/io.yonuxos/files/usr` equals `/data/data/com.termux/files/usr` (31 bytes). Relocated `termux-pacman` Bionic and Glibc ELFs run with zero offset shifts and `0` stale `/data/data/com.termux` references.
- **TUI-First, 0 MB Idle X11:** Integrates upstream `termux/termux-app` (`:terminal-emulator` + `:terminal-view`) under `TerminalForegroundService` with WakeLock, DNS sync, Truecolor 24-bit, SGR 1006 Mouse, Extra Keys, multi-tab strip, and `Yonux Failsafe Shell` shortcut. `YonuxApplication` extends `LorieApp` without loading `libXlorie.so` in pure TUI mode.
- **Isolated `:x11` Sub-Process:** Real `termux/termux-x11` (`:lorie` / `libXlorie.so`) and `X11EngineService` run in `io.yonuxos:x11`, spawned lazily on `x11-start` and stopped cleanly on `x11-stop`.
- **Option A — Hybrid Rust (`rust-core`, `1.22 MiB` / `1,250 KiB` combined):**
  - `packmgr`: `Ed25519` + `SHA-256` signature verification, ZipSlip-safe streaming `.tar.zst`/`.tar.xz` extractor, atomic swap/rollback, exact-length relocator, and `goblin` 16 KB ELF + Bionic/Glibc ABI validator.
  - `termctl` / `yonuxctl`: multicall CLI (`yonux-pkg`, `relocate`, `extract-pkg`, `x11-start`, `x11-stop`, `pack-ctl`, `gpu-driver`, `perf-run`, `grun`, `run-x64`, `fake-root`, `as-shell`, `fix-phantom-killer`).
  - `adb-tls`: `SPAKE2+` + `rustls` TLS 1.3 + AES-128-GCM Wireless ADB pairing and binary framing.
- **Pure C Runtime Shims (`runtime-builder/`):** `libglibc_compat.so` (`SIGSYS -> -ENOSYS`, env sanitizer, shebang rewrite, auto `EM_X86_64` Box64 dispatch), `libtermux_exec.so` (Bionic), `libandroid-shmem.so`, and stateful `libfakeroot_state.so` (all 5 ARM64 `.so` verified `0x4000`).
- **4-Tier GPU & `libadrenotools`:** Integrates `bylaws/libadrenotools` into `libyonux_vkproxy.so` for Adreno Turnip KGSL direct loading, plus Host Vulkan Proxy (Xclipse/Mali), VirGL, and Lavapipe fallback.
- **16 KB Page Size Ready:** All 11 `.so` inside the release APK, the embedded `bootstrap-tui-bionic.tar.zst` (`352` ELFs), and all 4 signed packs in `dist/packs/` (`1,200` ELFs) pass `PT_LOAD p_align >= 0x4000` and `zipalign -P 16`.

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
gradle testSideloadApi28DebugUnitTest assembleSideloadApi28Debug assembleSideloadApi28Release --no-daemon
./scripts/verify-16kb-alignment.sh app/build/outputs/apk/sideloadApi28/release/app-sideloadApi28-release.apk
```

## Verified Metrics (Host Build & QEMU)

- **Rust tests:** 11/11 passed (`adb-tls`: 3 incl. localhost TLS 1.3 + SPAKE2+ loopback, `packmgr`: 7, `termctl`: 1).
- **C shim tests:** 4/4 host tests passed + 5/5 ARM64 `.so` aligned `0x4000`.
- **Kotlin JUnit tests:** 12/12 passed (`GpuCapabilityProberTest`: 4, `TermShellSecurityTest`: 3, `TerminalEmulatorTest`: 3, `TouchTrackpadMapperTest`: 2).
- **QEMU ARM64 tests:** 4/4 passed (`GNU bash 5.3.15`, `uname -m -> aarch64`, `PASS_ARM64_FAKEROOT uid=0 gid=0 mode=750`, `Box64 arm64 v0.4.4 Dynarec`).
- **Release APK:** `36,390,954 bytes` (`34.71 MiB`), `zipalign -P 16` passed, 11/11 `.so` `PT_LOAD 0x4000`, embedded bootstrap `27.9 MiB` (`5,023` files, `352` ELFs `0x4000`), combined Rust `1,280,328 bytes` (`1,250 KiB`).
- **Signed on-demand packs (`dist/packs/`):**
  - `pack-glibc-arm64` (`v2.44-yonux1`): `85 MiB` (`19,124` files, `722` ELFs `0x4000`)
  - `pack-gpu-turnip-zink-arm64` (`v24.2.6-yonux1`): `107 MiB` (`9,871` files, `455` ELFs `0x4000`)
  - `pack-box64-arm64` (`v0.4.4-yonux1`): `20.1 MiB` (`31` files, `22` ELFs `0x4000`)
  - `driver-turnip-adrenotools-bionic` (`v27.0.0-20261225-r2`): `2.06 MiB` (`2` files, `1` ELF `0x4000`)

> **Note:** On-device Android runtime verification (KGSL Turnip GPU rendering, live ADPF core pinning, and live Wireless ADB UID 2000 daemon) requires a physical ARM64 Android device.

