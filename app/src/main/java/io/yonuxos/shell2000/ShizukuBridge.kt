package io.yonuxos.shell2000

import android.content.Context
import android.content.pm.PackageManager

/**
 * Detects whether Shizuku is installed so Yonux can reuse an existing UID 2000 provider
 * without forcing duplicate Wireless ADB pairing.
 */
object ShizukuBridge {
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun hasBinderDaemon(): Boolean = Shell2000BinderProvider.currentService != null
}
