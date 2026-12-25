package io.yonuxos.runtime

import android.content.Context
import android.system.Os
import android.util.Log
import io.yonuxos.BuildConfig
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object PackManagerBridge {
    private const val TAG = "YonuxBootstrap"
    private const val CANONICAL_FILES_DIR = "/data/data/io.yonuxos/files"
    private val gnupgInitStarted = AtomicBoolean(false)

    init {
        System.loadLibrary("packmgr_jni")
    }

    external fun nativeVerifyAndExtractPack(
        archivePath: String,
        sigPath: String,
        pubKeyHex: String,
        targetDir: String,
        require16Kb: Boolean
    ): String

    external fun nativeInspectElf(elfPath: String): String

    external fun nativeIsElf16KbAligned(elfPath: String): Boolean

    /**
     * Normalizes `/data/user/0/io.yonuxos/files` to `/data/data/io.yonuxos/files` on primary
     * Android user 0 so `HOME`, `PWD`, and `PREFIX` match the relocated 31-byte prefix and bash
     * always collapses `$HOME` to `~`.
     */
    private fun canonicalFilesDir(context: Context): File {
        val raw = context.filesDir
        if (raw.absolutePath == "/data/user/0/io.yonuxos/files") {
            val canonical = File(CANONICAL_FILES_DIR)
            if (canonical.isDirectory) return canonical
        }
        return raw
    }

    fun prefixDir(context: Context): File = File(canonicalFilesDir(context), "usr")
    fun homeDir(context: Context): File = File(canonicalFilesDir(context), "home")
    fun glibcDir(context: Context): File = File(prefixDir(context), "glibc")

    /**
     * Extracts the bundled Ed25519-signed `bootstrap-tui-bionic.tar.zst` on first launch
     * through the Rust `packmgr` engine (anti-ZipSlip + 16KB ELF check + atomic swap).
     *
     * On in-place APK upgrades (e.g. `0.2.1` -> `0.2.2`), safely overlays only Yonux core
     * binaries, shims, mirrorlists, MOTD, `bash.bashrc`, and Glibc `/etc` files without
     * removing user packages or `$HOME`, and auto-initializes `$PREFIX/etc/pacman.d/gnupg`.
     */
    fun ensureBootstrapInstalled(context: Context): Result<Unit> {
        val prefix = prefixDir(context)
        val home = homeDir(context)
        val marker = File(prefix, "bin/termctl")
        val versionStamp = File(prefix, "etc/.yonux_bootstrap_version")
        val currentVersion = BuildConfig.VERSION_NAME

        if (marker.exists() && marker.canExecute()) {
            home.mkdirs()
            val installedVersion = runCatching { versionStamp.readText().trim() }.getOrDefault("")
            if (installedVersion == currentVersion) {
                ensureGnupgInitializedAsync(prefix, home)
                return Result.success(Unit)
            }
            val upgradeRes = upgradeBootstrapOverlay(context, prefix, home, currentVersion)
            ensureGnupgInitializedAsync(prefix, home)
            return upgradeRes
        }

        val cache = File(context.cacheDir, "bootstrap_stage").apply { mkdirs() }
        val archiveFile = File(cache, "bootstrap-tui-bionic.tar.zst")
        val sigFile = File(cache, "bootstrap-tui-bionic.sig")
        return try {
            copyBootstrapAssets(context, archiveFile, sigFile)
            val pubKeyHex = readBootstrapPubkey(context)

            val jsonRaw = nativeVerifyAndExtractPack(
                archiveFile.absolutePath,
                sigFile.absolutePath,
                pubKeyHex,
                prefix.absolutePath,
                true
            )
            val json = JSONObject(jsonRaw)
            if (!json.optBoolean("ok", false)) {
                Result.failure(IllegalStateException(json.optString("error", "Bootstrap extract failed")))
            } else {
                home.mkdirs()
                File(prefix, "tmp/.X11-unix").mkdirs()
                File(prefix, "tmp/runtime").mkdirs()
                File(prefix, "etc/pacman.d/gnupg").mkdirs()
                runCatching { Os.chmod(File(prefix, "etc/pacman.d/gnupg").absolutePath, 0x1c0) }
                runCatching {
                    versionStamp.parentFile?.mkdirs()
                    versionStamp.writeText("$currentVersion\n")
                }
                ensureGnupgInitializedAsync(prefix, home)
                Result.success(Unit)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            archiveFile.delete()
            sigFile.delete()
        }
    }

    private fun upgradeBootstrapOverlay(
        context: Context,
        prefix: File,
        home: File,
        currentVersion: String
    ): Result<Unit> {
        val cache = File(context.cacheDir, "bootstrap_upgrade").apply { mkdirs() }
        val archiveFile = File(cache, "bootstrap-tui-bionic.tar.zst")
        val sigFile = File(cache, "bootstrap-tui-bionic.sig")
        val staging = File(cache, "stage_${System.currentTimeMillis()}")
        return try {
            copyBootstrapAssets(context, archiveFile, sigFile)
            val pubKeyHex = readBootstrapPubkey(context)
            val jsonRaw = nativeVerifyAndExtractPack(
                archiveFile.absolutePath,
                sigFile.absolutePath,
                pubKeyHex,
                staging.absolutePath,
                true
            )
            val json = JSONObject(jsonRaw)
            if (!json.optBoolean("ok", false)) {
                return Result.failure(
                    IllegalStateException(json.optString("error", "Bootstrap upgrade verify failed"))
                )
            }

            val coreFiles = listOf(
                "bin/termctl",
                "bin/pkg",
                "lib/libtermux_exec.so",
                "lib/libandroid-shmem.so",
                "etc/pacman.conf",
                "etc/pacman.d/mirrorlist",
                "etc/pacman.d/mirrorlist-glibc",
                "etc/pacman.d/mirrorlist-yonux",
                "etc/pack_pubkey.hex",
                "etc/profile",
                "etc/bash.bashrc",
                "etc/motd",
                "etc/motd-playstore",
                "etc/motd.sh",
                "glibc/etc/os-release",
                "glibc/etc/ld.so.preload",
                "glibc/etc/passwd",
                "glibc/etc/group",
                "glibc/etc/hosts",
                "glibc/etc/profile",
                "glibc/etc/bash.bashrc",
                "glibc/lib/libglibc_compat.so",
                "glibc/lib/libandroid-shmem.so",
                "glibc/lib/libfakeroot_state.so"
            )
            for (rel in coreFiles) {
                val src = File(staging, rel)
                if (!src.isFile) continue
                val dst = File(prefix, rel)
                dst.parentFile?.mkdirs()
                val tmpDst = File(dst.parentFile, ".${dst.name}.new")
                src.inputStream().use { input ->
                    tmpDst.outputStream().use { output -> input.copyTo(output) }
                }
                if (rel.startsWith("bin/") || rel.endsWith(".so") || rel.endsWith(".sh")) {
                    tmpDst.setExecutable(true, false)
                }
                if (!tmpDst.renameTo(dst)) {
                    dst.delete()
                    tmpDst.renameTo(dst)
                }
            }

            // Ensure Glibc resolv.conf & CA bundle symlinks exist for TLS/DNS (handle dangling symlinks)
            val glibcResolv = File(prefix, "glibc/etc/resolv.conf")
            if (!glibcResolv.isFile) {
                val srcResolv = File(prefix, "etc/resolv.conf").takeIf { it.isFile }
                    ?: File(staging, "glibc/etc/resolv.conf")
                if (srcResolv.isFile) {
                    glibcResolv.parentFile?.mkdirs()
                    runCatching { Os.remove(glibcResolv.absolutePath) }
                    val tmpResolv = File(glibcResolv.parentFile, ".resolv.conf.new")
                    srcResolv.inputStream().use { input ->
                        tmpResolv.outputStream().use { output -> input.copyTo(output) }
                    }
                    tmpResolv.renameTo(glibcResolv)
                }
            }
            File(prefix, "glibc/etc/ssl/certs").mkdirs()
            replaceSymlink(File(prefix, "glibc/etc/ssl/certs/ca-certificates.crt"), "../../../../etc/tls/cert.pem")
            replaceSymlink(File(prefix, "glibc/etc/ssl/cert.pem"), "../../../etc/tls/cert.pem")

            // Ensure XKB data exists for Xlorie (in-place upgrade from v0.2.1 -> v0.2.2)
            val xkbDst = File(prefix, "share/xkeyboard-config-2")
            val xkbSrc = File(staging, "share/xkeyboard-config-2")
            if (!xkbDst.isDirectory && xkbSrc.isDirectory) {
                copyDirectoryRecursive(xkbSrc, xkbDst)
            }
            if (xkbDst.isDirectory && !File(prefix, "share/X11/xkb").exists()) {
                replaceSymlink(File(prefix, "share/X11/xkb"), "../xkeyboard-config-2")
            }

            // Remove stale Termux-branded profile.d scripts if present from earlier installs
            File(prefix, "etc/profile.d/01-termux-bootstrap-second-stage-fallback.sh").delete()
            File(prefix, "etc/profile.d/init-termux-properties.sh").delete()

            val binAliases = listOf(
                "yonuxctl", "yonux-pkg", "x11-start", "x11-stop", "pack-ctl", "gpu-driver",
                "perf-run", "grun", "run-x64", "fake-root", "sudo", "yonuxos",
                "as-shell", "fix-phantom-killer"
            )
            for (alias in binAliases) {
                replaceSymlink(File(prefix, "bin/$alias"), "termctl")
            }
            replaceSymlink(File(prefix, "glibc/bin/sudo"), "../../bin/termctl")
            replaceSymlink(File(prefix, "glibc/bin/yonuxos"), "../../bin/termctl")
            if (File(prefix, "glibc/bin/bash").exists() && !File(prefix, "glibc/bin/sh").exists()) {
                replaceSymlink(File(prefix, "glibc/bin/sh"), "bash")
            }

            home.mkdirs()
            File(prefix, "tmp/.X11-unix").mkdirs()
            File(prefix, "tmp/runtime").mkdirs()
            File(prefix, "etc/pacman.d/gnupg").mkdirs()
            runCatching { Os.chmod(File(prefix, "etc/pacman.d/gnupg").absolutePath, 0x1c0) }
            File(prefix, "etc/.yonux_bootstrap_version").writeText("$currentVersion\n")
            Log.i(TAG, "In-place bootstrap core overlay upgraded to $currentVersion")
            Result.success(Unit)
        } catch (t: Throwable) {
            Log.w(TAG, "Bootstrap upgrade overlay failed: ${t.message}", t)
            Result.failure(t)
        } finally {
            archiveFile.delete()
            sigFile.delete()
            staging.deleteRecursively()
        }
    }

    private fun replaceSymlink(linkFile: File, target: String) {
        runCatching {
            linkFile.parentFile?.mkdirs()
            if (linkFile.exists() || runCatching { Os.lstat(linkFile.absolutePath); true }.getOrDefault(false)) {
                linkFile.delete()
            }
            Os.symlink(target, linkFile.absolutePath)
        }
    }

    private fun copyDirectoryRecursive(srcDir: File, dstDir: File) {
        dstDir.mkdirs()
        val children = srcDir.listFiles() ?: return
        for (child in children) {
            val target = File(dstDir, child.name)
            val linkTarget = runCatching { Os.readlink(child.absolutePath) }.getOrNull()
            if (linkTarget != null) {
                replaceSymlink(target, linkTarget)
            } else if (child.isDirectory) {
                copyDirectoryRecursive(child, target)
            } else if (child.isFile) {
                target.parentFile?.mkdirs()
                child.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }

    private fun copyBootstrapAssets(context: Context, archiveFile: File, sigFile: File) {
        context.assets.open("bootstrap/bootstrap-tui-bionic.tar.zst").use { input ->
            archiveFile.outputStream().use { output -> input.copyTo(output) }
        }
        context.assets.open("bootstrap/bootstrap-tui-bionic.sig").use { input ->
            sigFile.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun readBootstrapPubkey(context: Context): String {
        return context.assets.open("bootstrap/pubkey.hex").bufferedReader().use {
            it.readText().trim()
        }
    }

    /**
     * Ensures `$PREFIX/etc/pacman.d/gnupg` exists and runs `pacman-key --init && pacman-key --populate`
     * automatically once on initial bootstrap (or on first launch after upgrade if uninitialized).
     */
    fun ensureGnupgInitializedAsync(prefix: File, home: File) {
        val gnupgDir = File(prefix, "etc/pacman.d/gnupg")
        runCatching {
            gnupgDir.mkdirs()
            Os.chmod(gnupgDir.absolutePath, 0x1c0) // 0700
        }
        val doneMarker = File(gnupgDir, ".yonux_init_done")
        if (doneMarker.exists()) return
        val pacmanKey = File(prefix, "bin/pacman-key")
        val bashBin = File(prefix, "bin/bash")
        if (!pacmanKey.exists() || !bashBin.exists()) return
        if (!gnupgInitStarted.compareAndSet(false, true)) return

        Thread({
            try {
                val logFile = File(prefix, "tmp/pacman-key-init.log")
                logFile.parentFile?.mkdirs()
                val pb = ProcessBuilder(
                    bashBin.absolutePath,
                    "-c",
                    "mkdir -p \"\$PREFIX/etc/pacman.d/gnupg\" && chmod 700 \"\$PREFIX/etc/pacman.d/gnupg\" && " +
                        "pacman-key --init && pacman-key --populate && " +
                        "touch \"\$PREFIX/etc/pacman.d/gnupg/.yonux_init_done\""
                )
                pb.directory(home)
                pb.redirectErrorStream(true)
                pb.redirectOutput(logFile)
                val env = pb.environment()
                env["PREFIX"] = prefix.absolutePath
                env["GLIBC_PREFIX"] = "${prefix.absolutePath}/glibc"
                env["HOME"] = home.absolutePath
                env["TMPDIR"] = "${prefix.absolutePath}/tmp"
                env["PATH"] = "${prefix.absolutePath}/bin:${prefix.absolutePath}/glibc/bin:/system/bin"
                val libExec = File(prefix, "lib/libtermux_exec.so")
                if (libExec.exists()) {
                    env["LD_PRELOAD"] = libExec.absolutePath
                }
                val rc = pb.start().waitFor()
                Log.i(TAG, "Auto pacman-key init finished with exit=$rc")
            } catch (t: Throwable) {
                Log.w(TAG, "Auto pacman-key init error: ${t.message}")
            } finally {
                if (!doneMarker.exists()) {
                    gnupgInitStarted.set(false)
                }
            }
        }, "yonux-gnupg-init").apply { isDaemon = true }.start()
    }
}
