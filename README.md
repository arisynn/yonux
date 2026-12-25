# Yonux

**Native TUI-First Linux Terminal + X11 On-Demand (Android Non-Root, No PRoot)**

Yonux (`io.yonuxos`) is a compact single-APK Android environment engineered for native CPU execution without root or bootloader unlock:

- **TUI-First, 0 MB Idle X11:** Opens directly into a pure TUI workspace (`TerminalForegroundService`, WakeLock, DNS sync, Truecolor 24-bit, Undercurl, SGR 1006 Mouse, Bracketed Paste, OSC 52 Clipboard, Extra Keys, `Yonux Failsafe Shell` shortcut).
- **Isolated `:x11` Sub-Process:** `X11EngineService` (`io.yonuxos:x11`) spawns lazily on `x11-start` and terminates via `Process.killProcess(myPid())` on `x11-stop`, returning RAM & GPU contexts cleanly to 0%.
- **Option A — Hybrid Rust (`rust-core`, ~1.11 MiB combined):**
  - `packmgr`: `Ed25519` + `SHA-256` signature verification, ZipSlip-safe streaming `.tar.zst` extractor, atomic directory swap/rollback, and `goblin` 16 KB ELF + Bionic/Glibc ABI validator.
  - `termctl` / `yonuxctl`: multicall CLI (`x11-start`, `x11-stop`, `pack-ctl`, `gpu-driver`, `perf-run`, `grun`, `run-x64`, `as-shell`, `fix-phantom-killer`).
  - `adb-tls`: `SPAKE2+` + `rustls` TLS 1.3 Wireless ADB pairing and binary framing.
- **Pure C Runtime Shims (`runtime-builder/`):** `libglibc_compat.so` (`SIGSYS -> -ENOSYS`, env sanitizer, shebang rewrite, auto `EM_X86_64` Box64 dispatch), `libtermux_exec.so` (Bionic), `libandroid-shmem.so`, and stateful `libfakeroot_state.so`.
- **Dual-Repo `pacman` & 4-Tier GPU Architecture:** Ready for `termux-pacman` + `glibc-packages`, Turnip KGSL Direct (Adreno), Host Vulkan Proxy (Xclipse/Mali), VirGL, and Lavapipe safe mode.
- **16 KB Page Size Ready:** Every NDK, Rust, and bootstrap ELF is built with `-Wl,-z,max-page-size=16384` and verified via `zipalign -P 16`.

## Build & Verification

```bash
cargo test --manifest-path rust-core/Cargo.toml --workspace
./scripts/test-native-shims.sh
./scripts/build-rust-android.sh
./scripts/pack-sign-runtime.sh
gradle testSideloadApi28DebugUnitTest assembleSideloadApi28Debug assembleSideloadApi28Release
./scripts/verify-16kb-alignment.sh app/build/outputs/apk/sideloadApi28/release/app-sideloadApi28-release.apk
```
