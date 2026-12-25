package io.yonuxos.runtime

import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.io.File

/**
 * Publishes thermal pressure level (0=normal, 1=moderate, 2=severe, 3=critical+) to
 * `$PREFIX/tmp/thermal.state` so Rust `perf-run` automatically drops Prime cores before throttling.
 */
class ThermalGovernor(private val context: Context) {
    private val pm = context.getSystemService(PowerManager::class.java)
    private var listener: PowerManager.OnThermalStatusChangedListener? = null

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || pm == null || listener != null) {
            writeThermalLevel(0)
            return
        }
        val l = PowerManager.OnThermalStatusChangedListener { status ->
            val level = when {
                status >= PowerManager.THERMAL_STATUS_CRITICAL -> 3
                status >= PowerManager.THERMAL_STATUS_SEVERE -> 2
                status >= PowerManager.THERMAL_STATUS_MODERATE -> 1
                else -> 0
            }
            writeThermalLevel(level)
        }
        pm.addThermalStatusListener(l)
        listener = l
        writeThermalLevel(0)
    }

    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null && listener != null) {
            runCatching { pm.removeThermalStatusListener(listener!!) }
            listener = null
        }
    }

    fun writeThermalLevel(level: Int) {
        val tmpDir = File(PackManagerBridge.prefixDir(context), "tmp")
        runCatching {
            tmpDir.mkdirs()
            val file = File(tmpDir, "thermal.state")
            file.writeText("$level\n")
        }
    }
}
