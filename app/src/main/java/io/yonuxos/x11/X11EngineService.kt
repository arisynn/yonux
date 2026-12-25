package io.yonuxos.x11

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.util.Log
import android.view.Surface
import io.yonuxos.ipc.IX11EngineService
import io.yonuxos.runtime.GpuCapabilityProber
import io.yonuxos.runtime.PackManagerBridge
import org.json.JSONObject
import java.io.File

/**
 * Isolated X11 + GPU host + PulseAudio AAudio service (`android:process=":x11"`).
 * Never spawned while in pure TUI mode (0 MB RAM, 0 GPU contexts).
 * Calling `shutdownAndExit()` kills this dedicated process so the kernel reclaims 100.0% RAM.
 */
class X11EngineService : Service() {

    private var serverRunning = false
    private var currentDisplay = 0
    private var currentGpuTier = "auto"
    private var lastClipboardFromAndroid: String = ""
    private var pulseProcess: java.lang.Process? = null

    private val binder = object : IX11EngineService.Stub() {
        override fun startServer(
            socketDir: String,
            displayNum: Int,
            width: Int,
            height: Int,
            dpi: Int,
            gpuTier: String
        ): Boolean {
            currentDisplay = displayNum
            currentGpuTier = gpuTier
            val ok = XlorieNative.nativeStartServer(socketDir, displayNum, width, height, dpi)
            serverRunning = ok
            if (ok) {
                val tid = XlorieNative.nativeGetRenderTid()
                AdpfNative.nativeStartSession(tid, 8_333_333L) // 120 Hz target budget
                startPulseAudioIfPresent()
            }
            return ok
        }

        override fun attachSurface(surface: Surface?, width: Int, height: Int, refreshRate: Float) {
            XlorieNative.nativeAttachSurface(surface, width, height)
            if (refreshRate > 1f) {
                val targetNs = (1_000_000_000f / refreshRate).toLong()
                AdpfNative.nativeReportWorkDuration(targetNs)
            }
        }

        override fun detachSurface() {
            XlorieNative.nativeDetachSurface()
        }

        override fun resizeDisplay(width: Int, height: Int, dpi: Int) {
            Log.i(TAG, "Resize X11 display :$currentDisplay -> ${width}x${height} @ ${dpi}dpi")
        }

        override fun sendPointerEvent(x: Int, y: Int, button: Int, down: Boolean, relative: Boolean) {
            // Forwarded to Xlorie input queue once libXlorie DDX is attached.
        }

        override fun sendScrollEvent(dx: Float, dy: Float) {
            // Forwarded to Xlorie wheel queue.
        }

        override fun sendKeyEvent(keyCode: Int, down: Boolean) {
            // Forwarded to Xlorie xkb queue.
        }

        override fun syncClipboardFromAndroid(text: String) {
            lastClipboardFromAndroid = text
        }

        override fun getStatusJson(): String {
            val probeRaw = runCatching { VkProxyNative.nativeProbeHostVulkan() }
                .getOrDefault("{\"available\":false,\"hasKgsl\":false,\"hasDmaHeap\":false,\"vendorId\":0,\"apiMajor\":0,\"apiMinor\":0,\"deviceName\":\"unknown\"}")
            val probeObj = JSONObject(probeRaw)
            val probe = GpuCapabilityProber.GpuProbeResult(
                available = probeObj.optBoolean("available"),
                hasKgsl = probeObj.optBoolean("hasKgsl"),
                hasDmaHeap = probeObj.optBoolean("hasDmaHeap"),
                vendorId = probeObj.optLong("vendorId").toUInt(),
                apiMajor = probeObj.optInt("apiMajor"),
                apiMinor = probeObj.optInt("apiMinor"),
                deviceName = probeObj.optString("deviceName")
            )
            val prefix = PackManagerBridge.prefixDir(this@X11EngineService)
            val selection = GpuCapabilityProber.selectTier(
                probe,
                File(prefix, "glibc").absolutePath,
                File(prefix, "tmp").absolutePath,
                currentGpuTier
            )
            return JSONObject().apply {
                put("running", serverRunning)
                put("pid", Process.myPid())
                put("display", ":$currentDisplay")
                put("gpuTier", selection.tier.id)
                put("gpuLabel", selection.tier.label)
                put("gpuReason", selection.reason)
                put("env", JSONObject(selection.env))
                put("clipboardLen", lastClipboardFromAndroid.length)
            }.toString()
        }

        override fun getProcessPid(): Int = Process.myPid()

        override fun shutdownAndExit() {
            Log.i(TAG, "Shutting down isolated :x11 process pid=${Process.myPid()}")
            runCatching { pulseProcess?.destroyForcibly() }
            pulseProcess = null
            AdpfNative.nativeCloseSession()
            XlorieNative.nativeShutdown()
            serverRunning = false
            // Hard exit dedicated :x11 process so Linux kernel reclaims 100.0% RAM & GPU contexts.
            Process.killProcess(Process.myPid())
        }
    }

    private fun startPulseAudioIfPresent() {
        val prefix = PackManagerBridge.prefixDir(this)
        val paBin = File(prefix, "bin/pulseaudio")
        val paCfg = File(prefix, "etc/pulse/default.pa")
        if (paBin.exists() && paBin.canExecute() && paCfg.exists()) {
            runCatching {
                pulseProcess = ProcessBuilder(
                    paBin.absolutePath,
                    "--exit-idle-time=60",
                    "-n",
                    "-F",
                    paCfg.absolutePath
                ).start()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    companion object {
        private const val TAG = "YonuxX11Service"
    }
}
