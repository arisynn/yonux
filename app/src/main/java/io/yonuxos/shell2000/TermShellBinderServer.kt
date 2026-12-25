package io.yonuxos.shell2000

import android.os.Binder
import io.yonuxos.ipc.IShell2000Service

/**
 * Core UID 2000 Binder service implementation enforcing kernel-verified caller UID checks
 * (`Binder.getCallingUid() == expectedAppUid`) so third-party apps cannot hijack shell privileges.
 */
class TermShellBinderServiceImpl(
    private val expectedAppUid: Int,
    private val callingUidProvider: () -> Int = { Binder.getCallingUid() },
    private val myUidProvider: () -> Int = { android.os.Process.myUid() },
    private val commandRunner: (String) -> String = ::runShellCommand
) : IShell2000Service.Stub() {

    private fun enforceCaller() {
        val caller = callingUidProvider()
        if (caller != expectedAppUid) {
            throw SecurityException(
                "Unauthorized caller UID $caller for Yonux shell2000 daemon (expected $expectedAppUid)"
            )
        }
    }

    override fun getUid(): Int {
        enforceCaller()
        return myUidProvider()
    }

    override fun execCommand(command: String): String {
        enforceCaller()
        return commandRunner(command)
    }

    override fun applyPhantomProcessFix(): String {
        enforceCaller()
        val cmd = listOf(
            "device_config set_sync_disabled_for_tests persistent",
            "device_config put activity_manager max_phantom_processes 2147483647",
            "settings put global settings_enable_monitor_phantom_procs false"
        ).joinToString(" && ")
        return commandRunner(cmd)
    }

    override fun shutdown() {
        enforceCaller()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    companion object {
        private fun runShellCommand(command: String): String {
            return try {
                val proc = ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start()
                val output = proc.inputStream.bufferedReader().use { it.readText() }
                val code = proc.waitFor()
                "{\"ok\":${code == 0},\"exit_code\":$code,\"output\":${org.json.JSONObject.quote(output)}}"
            } catch (t: Throwable) {
                "{\"ok\":false,\"exit_code\":1,\"output\":${org.json.JSONObject.quote(t.message ?: "error")}}"
            }
        }
    }
}

/**
 * Entry point invoked by `app_process` under UID 2000 (`u:r:shell:s0`).
 */
object TermShellBinderServer {
    @JvmStatic
    fun main(args: Array<String>) {
        val expectedUid = args.firstOrNull()?.toIntOrNull()
            ?: error("Usage: TermShellBinderServer <expectedAppUid>")
        val service = TermShellBinderServiceImpl(expectedUid)
        // Publish binder reference to Yonux's ContentProvider via framework service manager/call.
        android.util.Log.i("YonuxShell2000", "UID ${android.os.Process.myUid()} binder server ready for appUid=$expectedUid")
        android.os.Looper.prepareMainLooper()
        // Keep strong ref alive while serving Binder IPC.
        check(service.asBinder() != null)
        android.os.Looper.loop()
    }
}
