package io.yonuxos.shell2000

/**
 * Auto-rebootstrap controller for Wireless ADB -> `app_process` UID 2000 daemon.
 * Guarantees via a hard `finally` watchdog that `adb_wifi_enabled` is always reset to `0`
 * even if mDNS discovery fails, pairing throws, or execution times out.
 */
class WirelessAdbRebootstrapper(
    private val setAdbWifiEnabled: (Boolean) -> Unit,
    private val maxWindowMs: Long = 15_000L
) {
    fun runWithWatchdog(bootstrapAction: (deadlineMs: Long) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + maxWindowMs
        return try {
            setAdbWifiEnabled(true)
            if (System.currentTimeMillis() >= deadline) {
                false
            } else {
                bootstrapAction(deadline)
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { setAdbWifiEnabled(false) }
        }
    }
}
