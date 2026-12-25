package io.yonuxos

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.termux.x11.LorieApp

/**
 * Extends Termux:X11's `LorieApp` so `com.termux.x11.MainActivity` works cleanly inside
 * our isolated `:x11` process while `libXlorie.so` stays completely unloaded in TUI mode.
 */
class YonuxApplication : LorieApp() {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID_RUNTIME,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID_RUNTIME = "yonux_runtime"
    }
}
