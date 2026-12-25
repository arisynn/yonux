package io.yonuxos.shell2000

import androidx.annotation.Keep
import io.yonuxos.ipc.IShell2000Service
import org.json.JSONObject

/**
 * Shizuku UserService running under UID 2000 (`shell`) via official `Shizuku.bindUserService`.
 * Implements the exact same `IShell2000Service` AIDL interface as the Wireless ADB daemon.
 */
@Keep
class ShizukuShellUserService : IShell2000Service.Stub() {

    override fun getUid(): Int = android.os.Process.myUid()

    override fun execCommand(command: String): String {
        return try {
            val proc = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            "{\"ok\":${code == 0},\"exit_code\":$code,\"output\":${JSONObject.quote(output)}}"
        } catch (t: Throwable) {
            "{\"ok\":false,\"exit_code\":1,\"output\":${JSONObject.quote(t.message ?: "error")}}"
        }
    }

    override fun applyPhantomProcessFix(): String {
        val cmd = listOf(
            "device_config set_sync_disabled_for_tests persistent",
            "device_config put activity_manager max_phantom_processes 2147483647",
            "settings put global settings_enable_monitor_phantom_procs false"
        ).joinToString(" && ")
        return execCommand(cmd)
    }

    override fun shutdown() {
        System.exit(0)
    }
}
