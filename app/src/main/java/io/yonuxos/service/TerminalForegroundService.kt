package io.yonuxos.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import io.yonuxos.R
import io.yonuxos.YonuxApplication
import io.yonuxos.ipc.IX11EngineService
import io.yonuxos.runtime.DnsResolvSync
import io.yonuxos.runtime.PackManagerBridge
import io.yonuxos.runtime.ThermalGovernor
import io.yonuxos.shell2000.Shell2000BinderProvider
import io.yonuxos.ui.tui.MainActivity
import io.yonuxos.x11.ClipboardSync
import io.yonuxos.x11.X11EngineService
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class TerminalForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): TerminalForegroundService = this@TerminalForegroundService
    }

    val sessions = CopyOnWriteArrayList<TerminalSession>()
    val sessionTitles = ConcurrentHashMap<TerminalSession, String>()
    var onSessionsChanged: (() -> Unit)? = null
    var onSessionTextChanged: ((TerminalSession) -> Unit)? = null
    var onX11StateChanged: ((active: Boolean, label: String) -> Unit)? = null
    var onClipboardWrite: ((String) -> Unit)? = null

    private val localBinder = LocalBinder()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var controlServer: ControlSocketServer? = null
    private var dnsSync: DnsResolvSync? = null
    private var thermalGovernor: ThermalGovernor? = null
    private var clipboardSync: ClipboardSync? = null

    var x11Service: IX11EngineService? = null
        private set
    private var x11Bound = false
    private var pendingX11Start: JSONObject? = null

    private val x11Connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            x11Service = IX11EngineService.Stub.asInterface(service)
            val pending = pendingX11Start
            pendingX11Start = null
            if (pending != null) {
                val tmpDir = File(PackManagerBridge.prefixDir(this@TerminalForegroundService), "tmp")
                val gpu = pending.optString("gpu", "auto")
                val dpi = pending.optInt("dpi", 240)
                val ok = runCatching {
                    x11Service?.startServer(tmpDir.absolutePath, 0, 1280, 720, dpi, gpu) ?: false
                }.getOrDefault(false)
                if (ok) {
                    onX11StateChanged?.invoke(true, "X11 :0")
                    launchLorieX11Activity()
                    updateNotification()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            x11Service = null
            x11Bound = false
            onX11StateChanged?.invoke(false, "")
            updateNotification()
        }
    }

    private val sessionClient = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            onSessionTextChanged?.invoke(changedSession)
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            val t = changedSession.title
            if (!t.isNullOrBlank()) {
                sessionTitles[changedSession] = t
                onSessionsChanged?.invoke()
            }
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {
            sessions.remove(finishedSession)
            sessionTitles.remove(finishedSession)
            onSessionsChanged?.invoke()
            updateNotification()
        }

        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
            if (!text.isNullOrEmpty()) {
                clipboardSync?.writeText(text)
                onClipboardWrite?.invoke(text)
            }
        }

        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            val text = clipboardSync?.readText() ?: return
            session?.write(text)
        }

        override fun onBell(session: TerminalSession) {}
        override fun onColorsChanged(session: TerminalSession) {
            onSessionTextChanged?.invoke(session)
        }

        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}
        override fun getTerminalCursorStyle(): Int = 0
        override fun logError(tag: String?, message: String?) { android.util.Log.e(tag ?: TAG, message ?: "") }
        override fun logWarn(tag: String?, message: String?) { android.util.Log.w(tag ?: TAG, message ?: "") }
        override fun logInfo(tag: String?, message: String?) { android.util.Log.i(tag ?: TAG, message ?: "") }
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
            android.util.Log.e(tag ?: TAG, message ?: "", e)
        }
        override fun logStackTrace(tag: String?, e: Exception?) {
            android.util.Log.e(tag ?: TAG, "trace", e)
        }
        override fun hasLogLevelDebug(): Boolean = false
        override fun hasLogLevelVerbose(): Boolean = false
    }

    override fun onCreate() {
        super.onCreate()
        clipboardSync = ClipboardSync(this)
        dnsSync = DnsResolvSync(this).also { it.start() }
        thermalGovernor = ThermalGovernor(this).also { it.start() }

        val sockFile = File(PackManagerBridge.prefixDir(this), "tmp/control.sock")
        controlServer = ControlSocketServer(sockFile, ::handleControlCommand).also { it.start() }

        startForeground(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_WAKELOCK -> {
                toggleWakeLock()
                updateNotification()
            }
            ACTION_STOP_X11 -> stopX11()
            ACTION_EXIT_ALL -> {
                stopX11()
                sessions.forEach { it.finishIfRunning() }
                sessions.clear()
                sessionTitles.clear()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    fun createSession(failsafe: Boolean = false): TerminalSession {
        PackManagerBridge.ensureBootstrapInstalled(this)
        val prefix = PackManagerBridge.prefixDir(this)
        val home = PackManagerBridge.homeDir(this)
        val libExec = File(prefix, "lib/libtermux_exec.so")
        val bashBin = File(prefix, "bin/bash")

        val env = mutableListOf(
            "PREFIX=${prefix.absolutePath}",
            "GLIBC_PREFIX=${prefix.absolutePath}/glibc",
            "HOME=${home.absolutePath}",
            "TMPDIR=${prefix.absolutePath}/tmp",
            "XDG_RUNTIME_DIR=${prefix.absolutePath}/tmp/runtime",
            "PATH=${prefix.absolutePath}/bin:${prefix.absolutePath}/glibc/bin:/system/bin",
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "LANG=en_US.UTF-8",
            "TERMINFO=${prefix.absolutePath}/share/terminfo"
        )
        if (failsafe) {
            env.add("YONUX_FAILSAFE=1")
        } else if (libExec.exists()) {
            env.add("LD_PRELOAD=${libExec.absolutePath}")
        }

        val shellPath = if (!failsafe && bashBin.exists() && bashBin.canExecute()) {
            bashBin.absolutePath
        } else {
            "/system/bin/sh"
        }
        val args = if (!failsafe && shellPath.endsWith("/bash")) {
            arrayOf("--login")
        } else {
            arrayOf("-i")
        }

        val session = TerminalSession(
            shellPath,
            home.absolutePath,
            args,
            env.toTypedArray(),
            4000,
            sessionClient
        )
        sessionTitles[session] = if (failsafe) "Yonux Failsafe" else "Yonux ${sessions.size + 1}"
        sessions.add(session)
        onSessionsChanged?.invoke()
        updateNotification()
        return session
    }

    private fun launchLorieX11Activity() {
        runCatching {
            val x11Intent = Intent(this, com.termux.x11.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(x11Intent)
        }
    }

    fun startX11(cmd: String = "openbox", gpuTier: String = "auto", dpi: Int = 240): JSONObject {
        val req = JSONObject().apply {
            put("cmd", cmd)
            put("gpu", gpuTier)
            put("dpi", dpi)
        }
        return if (x11Bound && x11Service != null) {
            val tmpDir = File(PackManagerBridge.prefixDir(this), "tmp")
            val ok = runCatching {
                x11Service!!.startServer(tmpDir.absolutePath, 0, 1280, 720, dpi, gpuTier)
            }.getOrDefault(false)
            if (ok) {
                onX11StateChanged?.invoke(true, "X11 :0")
                launchLorieX11Activity()
            }
            JSONObject().apply {
                put("ok", ok)
                put("message", if (ok) "Yonux X11 :0 active ($gpuTier)" else "Failed starting X11 :0")
                put("exit_code", if (ok) 0 else 1)
            }
        } else {
            pendingX11Start = req
            val intent = Intent(this, X11EngineService::class.java)
            val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_ABOVE_CLIENT
            x11Bound = bindService(intent, x11Connection, flags)
            JSONObject().apply {
                put("ok", x11Bound)
                put("message", if (x11Bound) "Launching isolated :x11 process (DISPLAY=:0, gpu=$gpuTier)" else "bindService(:x11) failed")
                put("exit_code", if (x11Bound) 0 else 1)
            }
        }
    }

    fun stopX11(): JSONObject {
        runCatching {
            sendBroadcast(Intent("com.termux.x11.ACTION_STOP").setPackage(packageName))
        }
        val svc = x11Service
        if (svc != null) {
            runCatching { svc.shutdownAndExit() }
        }
        if (x11Bound) {
            runCatching { unbindService(x11Connection) }
        }
        x11Service = null
        x11Bound = false
        onX11StateChanged?.invoke(false, "")
        updateNotification()
        return JSONObject().apply {
            put("ok", true)
            put("message", "Yonux :x11 process terminated (0 MB retained)")
            put("exit_code", 0)
        }
    }

    private fun handleControlCommand(req: JSONObject): JSONObject {
        return when (req.optString("action")) {
            "START_X11" -> startX11(
                cmd = req.optString("cmd", "openbox"),
                gpuTier = req.optString("gpu", "auto"),
                dpi = req.optInt("dpi", 240)
            )
            "STOP_X11" -> stopX11()
            "GPU_STATUS" -> {
                val status = runCatching { x11Service?.statusJson }.getOrNull()
                    ?: "{\"running\":false,\"gpuTier\":\"idle\"}"
                JSONObject().apply {
                    put("ok", true)
                    put("message", status)
                    put("exit_code", 0)
                }
            }
            "EXEC_SHELL2000" -> {
                val daemon = Shell2000BinderProvider.currentService
                if (daemon == null) {
                    JSONObject().apply {
                        put("ok", false)
                        put("message", "UID 2000 daemon not active (connect via Shizuku or Wireless ADB pairing)")
                        put("exit_code", 1)
                    }
                } else {
                    val out = daemon.execCommand(req.optString("cmd"))
                    JSONObject().apply {
                        put("ok", true)
                        put("message", out)
                        put("exit_code", 0)
                    }
                }
            }
            "FIX_PHANTOM_KILLER" -> {
                val daemon = Shell2000BinderProvider.currentService
                if (daemon == null) {
                    JSONObject().apply {
                        put("ok", false)
                        put("message", "UID 2000 daemon required to apply device_config phantom process fix")
                        put("exit_code", 1)
                    }
                } else {
                    val out = daemon.applyPhantomProcessFix()
                    JSONObject().apply {
                        put("ok", true)
                        put("message", out)
                        put("exit_code", 0)
                    }
                }
            }
            else -> JSONObject().apply {
                put("ok", false)
                put("message", "Unknown action: ${req.optString("action")}")
                put("exit_code", 2)
            }
        }
    }

    private fun toggleWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
            runCatching { wifiLock?.release() }
            wakeLock = null
            wifiLock = null
        } else {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Yonux:RuntimeWakeLock")?.apply {
                acquire()
            }
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "Yonux:WifiLock")?.apply { acquire() }
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val wlIntent = PendingIntent.getService(
            this, 1, Intent(this, TerminalForegroundService::class.java).setAction(ACTION_TOGGLE_WAKELOCK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val exitIntent = PendingIntent.getService(
            this, 2, Intent(this, TerminalForegroundService::class.java).setAction(ACTION_EXIT_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val x11Label = if (x11Bound) "X11 :0 Active" else "TUI Only (0 MB X11)"
        val wlLabel = if (wakeLock?.isHeld == true) "Release WakeLock" else "Acquire WakeLock"

        return NotificationCompat.Builder(this, YonuxApplication.CHANNEL_ID_RUNTIME)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Yonux — ${sessions.size} session(s)")
            .setContentText(x11Label)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, wlLabel, wlIntent)
            .addAction(0, "Exit", exitIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onDestroy() {
        controlServer?.stop()
        dnsSync?.stop()
        thermalGovernor?.stop()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "YonuxFGS"
        const val NOTIF_ID = 2001
        const val ACTION_TOGGLE_WAKELOCK = "io.yonuxos.TOGGLE_WAKELOCK"
        const val ACTION_STOP_X11 = "io.yonuxos.STOP_X11"
        const val ACTION_EXIT_ALL = "io.yonuxos.EXIT_ALL"
    }
}
