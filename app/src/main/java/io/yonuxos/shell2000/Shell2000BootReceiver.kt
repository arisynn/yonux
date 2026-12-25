package io.yonuxos.shell2000

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Process
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in post-reboot auto-rebootstrap receiver (`BOOT_COMPLETED` / `USER_PRESENT`) for UID 2000.
 * Strictly guarded by:
 * 1. Explicit user opt-in preference (`shell2000_auto_rebootstrap == true`)
 * 2. Paired client identity files present on disk
 * 3. `WRITE_SECURE_SETTINGS` permission granted + active Wi-Fi transport
 * 4. `WirelessAdbRebootstrapper` hard 15s `finally` watchdog resetting `adb_wifi_enabled = 0`.
 */
class Shell2000BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_USER_PRESENT) return
        if (Shell2000BinderProvider.currentService != null) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_AUTO_REBOOTSTRAP, false)) return

        val cert = AdbTlsBridge.certFile(context)
        val key = AdbTlsBridge.keyFile(context)
        if (!cert.exists() || !key.exists()) return

        val hasSecure = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasSecure || !isWifiConnected(context)) return

        val pending = goAsync()
        Thread({
            try {
                val watchdog = WirelessAdbRebootstrapper(
                    setAdbWifiEnabled = { enabled ->
                        Settings.Global.putInt(
                            context.contentResolver,
                            "adb_wifi_enabled",
                            if (enabled) 1 else 0
                        )
                    },
                    maxWindowMs = 15_000L
                )
                watchdog.runWithWatchdog { deadlineMs ->
                    val endpoint = discoverAdbTlsConnect(context, deadlineMs) ?: return@runWithWatchdog false
                    val cmd = AdbTlsBridge.buildDaemonLaunchCommand(
                        context.applicationInfo.sourceDir,
                        Process.myUid()
                    )
                    val raw = AdbTlsBridge.nativeExecAdbShell(
                        endpoint.first,
                        endpoint.second,
                        cert.absolutePath,
                        key.absolutePath,
                        cmd
                    )
                    val ok = runCatching { JSONObject(raw).optBoolean("ok", false) }.getOrDefault(false)
                    Log.i(TAG, "Auto-rebootstrap via ${endpoint.first}:${endpoint.second} -> ok=$ok")
                    ok
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Auto-rebootstrap failed cleanly: ${t.message}")
            } finally {
                pending.finish()
            }
        }, "YonuxShell2000Boot").start()
    }

    private fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @Suppress("DEPRECATION")
    private fun discoverAdbTlsConnect(context: Context, deadlineMs: Long): Pair<String, Int>? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val found = AtomicReference<Pair<String, Int>?>(null)
        val latch = CountDownLatch(1)

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onServiceLost(service: NsdServiceInfo?) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                runCatching {
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val host = serviceInfo.host?.hostAddress ?: return
                            val port = serviceInfo.port
                            if (port > 0 && found.compareAndSet(null, host to port)) {
                                latch.countDown()
                            }
                        }
                    })
                }
            }
        }

        return try {
            nsd.discoverServices(SERVICE_TYPE_ADB_TLS, NsdManager.PROTOCOL_DNS_SD, listener)
            val waitMs = (deadlineMs - System.currentTimeMillis()).coerceIn(500L, 10_000L)
            latch.await(waitMs, TimeUnit.MILLISECONDS)
            found.get()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    companion object {
        private const val TAG = "YonuxShell2000Boot"
        const val PREFS_NAME = "yonux_shell2000"
        const val KEY_AUTO_REBOOTSTRAP = "shell2000_auto_rebootstrap"
        private const val SERVICE_TYPE_ADB_TLS = "_adb-tls-connect._tcp."
    }
}
