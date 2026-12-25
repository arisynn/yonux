package io.yonuxos.shell2000

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import io.yonuxos.BuildConfig
import io.yonuxos.ipc.IShell2000Service
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct Shizuku SDK integration (`Shizuku.pingBinder()`, `checkSelfPermission()`,
 * `requestPermission()`, and `bindUserService()` -> `IShell2000Service` UID 2000).
 */
object ShizukuBridge {
    private const val TAG = "YonuxShizuku"
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val REQ_CODE_SHIZUKU = 2002

    enum class ShizukuStatus {
        NOT_INSTALLED,
        STOPPED,
        PERMISSION_REQUIRED,
        GRANTED
    }

    private val binderListenerRegistered = AtomicBoolean(false)
    private val bindingInProgress = AtomicBoolean(false)
    private val pendingWaiters = CopyOnWriteArrayList<CountDownLatch>()
    private var appContextRef: Context? = null

    @Volatile
    var shizukuUserService: IShell2000Service? = null
        private set

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bindingInProgress.set(false)
            if (service != null && service.pingBinder()) {
                val iface = IShell2000Service.Stub.asInterface(service)
                shizukuUserService = iface
                Shell2000BinderProvider.currentService = iface
                Log.i(TAG, "Shizuku UID 2000 UserService connected (uid=${runCatching { iface.uid }.getOrDefault(-1)})")
            }
            pendingWaiters.forEach { it.countDown() }
            pendingWaiters.clear()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bindingInProgress.set(false)
            if (Shell2000BinderProvider.currentService === shizukuUserService) {
                Shell2000BinderProvider.currentService = null
            }
            shizukuUserService = null
            Log.i(TAG, "Shizuku UserService disconnected")
        }
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun isBinderRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isPermissionGranted(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.isPreV11()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun getStatus(context: Context): ShizukuStatus {
        if (!isShizukuInstalled(context)) return ShizukuStatus.NOT_INSTALLED
        if (!isBinderRunning()) return ShizukuStatus.STOPPED
        return if (isPermissionGranted()) ShizukuStatus.GRANTED else ShizukuStatus.PERMISSION_REQUIRED
    }

    fun statusLabel(context: Context): String {
        return when (getStatus(context)) {
            ShizukuStatus.NOT_INSTALLED -> "Not installed"
            ShizukuStatus.STOPPED -> "Stopped (start Shizuku service)"
            ShizukuStatus.PERMISSION_REQUIRED -> "Permission required"
            ShizukuStatus.GRANTED -> {
                if (activeService() != null) "Granted (UID 2000 connected)" else "Granted"
            }
        }
    }

    fun hasBinderDaemon(): Boolean = activeService() != null

    fun activeService(): IShell2000Service? {
        val current = Shell2000BinderProvider.currentService
        if (current != null && runCatching { current.asBinder().isBinderAlive }.getOrDefault(false)) {
            return current
        }
        val shiz = shizukuUserService
        if (shiz != null && runCatching { shiz.asBinder().isBinderAlive }.getOrDefault(false)) {
            Shell2000BinderProvider.currentService = shiz
            return shiz
        }
        return null
    }

    fun initAutoBind(context: Context) {
        appContextRef = context.applicationContext
        if (binderListenerRegistered.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky {
                    val ctx = appContextRef ?: return@addBinderReceivedListenerSticky
                    if (isPermissionGranted()) {
                        bindUserServiceIfGranted(ctx)
                    }
                }
            }
        }
        if (isPermissionGranted()) {
            bindUserServiceIfGranted(context)
        }
    }

    fun requestPermission(context: Context, onResult: (Boolean) -> Unit) {
        appContextRef = context.applicationContext
        if (!isBinderRunning()) {
            onResult(false)
            return
        }
        if (isPermissionGranted()) {
            bindUserServiceIfGranted(context)
            onResult(true)
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            onResult(false)
            return
        }

        val listenerHolder = arrayOfNulls<Shizuku.OnRequestPermissionResultListener>(1)
        val listener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode != REQ_CODE_SHIZUKU) return@OnRequestPermissionResultListener
            listenerHolder[0]?.let { runCatching { Shizuku.removeRequestPermissionResultListener(it) } }
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            if (granted) {
                bindUserServiceIfGranted(context)
            }
            onResult(granted)
        }
        listenerHolder[0] = listener
        runCatching {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQ_CODE_SHIZUKU)
        }.onFailure {
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
            onResult(false)
        }
    }

    fun bindUserServiceIfGranted(context: Context) {
        if (!isPermissionGranted()) return
        if (activeService() != null) return
        if (!bindingInProgress.compareAndSet(false, true)) return

        runCatching {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, ShizukuShellUserService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("shizuku_shell")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            Shizuku.bindUserService(args, userServiceConnection)
        }.onFailure { err ->
            bindingInProgress.set(false)
            Log.w(TAG, "bindUserService failed: ${err.message}")
        }
    }

    fun ensureBoundBlocking(context: Context, timeoutMs: Long = 3000L): IShell2000Service? {
        activeService()?.let { return it }
        if (!isPermissionGranted()) return null
        val latch = CountDownLatch(1)
        pendingWaiters.add(latch)
        bindUserServiceIfGranted(context)
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        pendingWaiters.remove(latch)
        return activeService()
    }
}
