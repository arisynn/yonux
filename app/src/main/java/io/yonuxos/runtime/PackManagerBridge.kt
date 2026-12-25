package io.yonuxos.runtime

import android.content.Context
import org.json.JSONObject
import java.io.File

object PackManagerBridge {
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

    fun prefixDir(context: Context): File = File(context.filesDir, "usr")
    fun homeDir(context: Context): File = File(context.filesDir, "home")
    fun glibcDir(context: Context): File = File(prefixDir(context), "glibc")

    /**
     * Extracts the bundled Ed25519-signed `bootstrap-tui-bionic.tar.zst` on first launch
     * through the Rust `packmgr` engine (anti-ZipSlip + 16KB ELF check + atomic swap).
     */
    fun ensureBootstrapInstalled(context: Context): Result<Unit> {
        val prefix = prefixDir(context)
        val home = homeDir(context)
        val marker = File(prefix, "bin/termctl")
        if (marker.exists() && marker.canExecute()) {
            home.mkdirs()
            return Result.success(Unit)
        }

        val cache = File(context.cacheDir, "bootstrap_stage").apply { mkdirs() }
        val archiveFile = File(cache, "bootstrap-tui-bionic.tar.zst")
        val sigFile = File(cache, "bootstrap-tui-bionic.sig")
        return try {
            context.assets.open("bootstrap/bootstrap-tui-bionic.tar.zst").use { input ->
                archiveFile.outputStream().use { output -> input.copyTo(output) }
            }
            context.assets.open("bootstrap/bootstrap-tui-bionic.sig").use { input ->
                sigFile.outputStream().use { output -> input.copyTo(output) }
            }
            val pubKeyHex = context.assets.open("bootstrap/pubkey.hex").bufferedReader().use {
                it.readText().trim()
            }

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
                Result.success(Unit)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            archiveFile.delete()
            sigFile.delete()
        }
    }
}
