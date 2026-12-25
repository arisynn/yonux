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
    private var customAdrenoDriverLoaded = false
    private var lastClipboardFromAndroid: String = ""
    private var xorgProcess: java.lang.Process? = null
    private var virglProcess: java.lang.Process? = null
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
            val ok = startRealLorieXorg(socketDir, displayNum)
            serverRunning = ok
            if (ok) {
                AdpfNative.nativeStartSession(Process.myTid(), 8_333_333L) // 120 Hz target budget
                tryLoadCustomAdrenoDriver()
                val selection = resolveCurrentGpuSelection()
                if (selection.tier == GpuCapabilityProber.GpuTier.TIER2B_VIRGL ||
                    gpuTier.equals("virgl", ignoreCase = true)
                ) {
                    startVirglHostIfPresent(socketDir)
                }
                startPulseAudioIfPresent(socketDir)
            }
            return ok
        }

        override fun attachSurface(surface: Surface?, width: Int, height: Int, refreshRate: Float) {
            if (refreshRate > 1f) {
                val targetNs = (1_000_000_000f / refreshRate).toLong()
                AdpfNative.nativeReportWorkDuration(targetNs)
            }
        }

        override fun detachSurface() {}

        override fun resizeDisplay(width: Int, height: Int, dpi: Int) {
            Log.i(TAG, "Resize X11 display :$currentDisplay -> ${width}x${height} @ ${dpi}dpi")
        }

        override fun sendPointerEvent(x: Int, y: Int, button: Int, down: Boolean, relative: Boolean) {}

        override fun sendScrollEvent(dx: Float, dy: Float) {}

        override fun sendKeyEvent(keyCode: Int, down: Boolean) {}

        override fun syncClipboardFromAndroid(text: String) {
            lastClipboardFromAndroid = text
        }

        override fun getStatusJson(): String {
            val selection = resolveCurrentGpuSelection()
            return JSONObject().apply {
                put("running", serverRunning && (xorgProcess?.isAlive == true))
                put("pid", Process.myPid())
                put("display", ":$currentDisplay")
                put("gpuTier", selection.tier.id)
                put("gpuLabel", selection.tier.label)
                put("gpuReason", selection.reason)
                put("customAdrenoLoaded", customAdrenoDriverLoaded)
                put("virglRunning", virglProcess?.isAlive == true)
                put("pulseRunning", pulseProcess?.isAlive == true)
                put("env", JSONObject(selection.env))
                put("clipboardLen", lastClipboardFromAndroid.length)
            }.toString()
        }

        override fun getProcessPid(): Int = Process.myPid()

        override fun shutdownAndExit() {
            Log.i(TAG, "Shutting down isolated :x11 process pid=${Process.myPid()}")
            runCatching { xorgProcess?.destroyForcibly() }
            xorgProcess = null
            runCatching { virglProcess?.destroyForcibly() }
            virglProcess = null
            runCatching { pulseProcess?.destroyForcibly() }
            pulseProcess = null
            AdpfNative.nativeCloseSession()
            serverRunning = false
            // Hard exit dedicated :x11 process so Linux kernel reclaims 100.0% RAM & GPU contexts.
            Process.killProcess(Process.myPid())
        }
    }

    private fun resolveCurrentGpuSelection(): GpuCapabilityProber.GpuSelection {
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
        val prefix = PackManagerBridge.prefixDir(this)
        return GpuCapabilityProber.selectTier(
            probe,
            File(prefix, "glibc").absolutePath,
            File(prefix, "tmp").absolutePath,
            currentGpuTier
        )
    }

    /**
     * Spawns the real `termux-x11` Xorg DDX server (`com.termux.x11.CmdEntryPoint`) using
     * `/system/bin/app_process` with our APK as `CLASSPATH`. `CmdEntryPoint` loads `libXlorie.so`,
     * binds `$TMPDIR/.X11-unix/X<displayNum>`, and broadcasts its `ICmdEntryInterface` binder
     * straight to `LorieApp.Receiver` inside this same `:x11` process.
     */
    private fun startRealLorieXorg(socketDir: String, displayNum: Int): Boolean {
        if (xorgProcess?.isAlive == true) return true

        val x11UnixDir = File(socketDir, ".X11-unix").apply { mkdirs() }
        val staleSock = File(x11UnixDir, "X$displayNum")
        if (staleSock.exists()) {
            runCatching { staleSock.delete() }
        }

        val apkPath = applicationInfo.sourceDir
        val nativeDir = applicationInfo.nativeLibraryDir
        val prefix = PackManagerBridge.prefixDir(this)
        val xkbRoot = File(prefix, "share/X11/xkb")
        val appProcess = listOf("/system/bin/app_process64", "/system/bin/app_process")
            .firstOrNull { File(it).canExecute() } ?: "/system/bin/app_process"

        return runCatching {
            val pb = ProcessBuilder(
                appProcess,
                "/",
                "com.termux.x11.CmdEntryPoint",
                ":$displayNum"
            )
            val env = pb.environment()
            env["CLASSPATH"] = apkPath
            env["TMPDIR"] = socketDir
            env["LD_LIBRARY_PATH"] = nativeDir
            env["PREFIX"] = prefix.absolutePath
            if (xkbRoot.isDirectory) {
                env["XKB_CONFIG_ROOT"] = xkbRoot.absolutePath
            }
            pb.redirectErrorStream(true)
            val proc = pb.start()
            xorgProcess = proc

            // Drain Xorg stdout/stderr to logcat without blocking the server.
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { Log.i(TAG, "[Xlorie] $it") }
                    }
                }
            }, "YonuxXlorieLog").apply { isDaemon = true; start() }

            // Wait briefly for socket creation or early failure.
            val deadline = System.currentTimeMillis() + 2500L
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) {
                    Log.e(TAG, "CmdEntryPoint exited early with code=${proc.exitValue()}")
                    return@runCatching false
                }
                if (staleSock.exists()) {
                    Log.i(TAG, "Real Xorg Lorie listening at ${staleSock.absolutePath}")
                    return@runCatching true
                }
                Thread.sleep(50)
            }
            proc.isAlive
        }.getOrElse { err ->
            Log.e(TAG, "Failed spawning real CmdEntryPoint Xorg server", err)
            false
        }
    }

    private fun tryLoadCustomAdrenoDriver() {
        val prefix = PackManagerBridge.prefixDir(this)
        val drvRoot = File(prefix, "drivers/bionic-adrenotools")
        if (!drvRoot.isDirectory) return
        val soFile = drvRoot.walkTopDown().firstOrNull { it.isFile && it.name.endsWith(".so") } ?: return
        val tmpLibDir = File(cacheDir, "adrenotools_tmp").apply { mkdirs() }
        customAdrenoDriverLoaded = runCatching {
            VkProxyNative.nativeLoadCustomAdrenoDriver(
                tmpLibDir.absolutePath,
                applicationInfo.nativeLibraryDir,
                soFile.parentFile?.absolutePath ?: drvRoot.absolutePath,
                soFile.name
            )
        }.getOrDefault(false)
        Log.i(TAG, "Custom AdrenoTools driver ${soFile.name}: loaded=$customAdrenoDriverLoaded")
    }

    /**
     * Starts real `virgl_test_server_android` (ANGLE Vulkan/GLES host backend) for Tier 2B
     * non-Adreno GPUs (ARM Mali, PowerVR, Samsung Xclipse).
     */
    private fun startVirglHostIfPresent(socketDir: String) {
        if (virglProcess?.isAlive == true) return
        val prefix = PackManagerBridge.prefixDir(this)
        val virglBin = listOf(
            File(prefix, "bin/virgl_test_server_android"),
            File(prefix, "libexec/virglrenderer/virgl_test_server")
        ).firstOrNull { it.exists() && it.canExecute() } ?: return

        val virglSock = File(socketDir, "virgl.sock")
        if (virglSock.exists()) runCatching { virglSock.delete() }

        val angleVk = File(prefix, "opt/angle-android/vulkan")
        val angleGl = File(prefix, "opt/angle-android/gl")
        val angleDir = when {
            angleVk.isDirectory -> angleVk.absolutePath
            angleGl.isDirectory -> angleGl.absolutePath
            else -> ""
        }

        runCatching {
            val pb = ProcessBuilder(
                virglBin.absolutePath,
                "--socket-path",
                virglSock.absolutePath,
                "--use-egl-surfaceless"
            )
            val env = pb.environment()
            env["PREFIX"] = prefix.absolutePath
            env["TMPDIR"] = socketDir
            env["VTEST_SOCKET_NAME"] = virglSock.absolutePath
            val ldPaths = listOf(angleDir, File(prefix, "lib").absolutePath)
                .filter { it.isNotEmpty() }
                .joinToString(":")
            env["LD_LIBRARY_PATH"] = ldPaths
            pb.redirectErrorStream(true)
            val proc = pb.start()
            virglProcess = proc
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { Log.i(TAG, "[VirGL] $it") }
                    }
                }
            }, "YonuxVirglLog").apply { isDaemon = true; start() }
            Log.i(TAG, "VirGL host server started at ${virglSock.absolutePath}")
        }.onFailure { err ->
            Log.w(TAG, "VirGL host server start failed: ${err.message}")
        }
    }

    private fun startPulseAudioIfPresent(socketDir: String) {
        if (pulseProcess?.isAlive == true) return
        val prefix = PackManagerBridge.prefixDir(this)
        val home = PackManagerBridge.homeDir(this)
        val paBin = File(prefix, "bin/pulseaudio")
        if (!paBin.exists() || !paBin.canExecute()) return

        val paCfg = File(prefix, "etc/pulse/default.pa")
        if (!paCfg.exists()) {
            paCfg.parentFile?.mkdirs()
            runCatching {
                paCfg.writeText(
                    "load-module module-native-protocol-unix auth-anonymous=1 socket=$socketDir/pulse.sock\n" +
                        "load-module module-aaudio-sink\n"
                )
            }
        }
        runCatching {
            val pb = ProcessBuilder(
                paBin.absolutePath,
                "--exit-idle-time=60",
                "-n",
                "-F",
                paCfg.absolutePath
            )
            val env = pb.environment()
            env["PREFIX"] = prefix.absolutePath
            env["HOME"] = home.absolutePath
            env["TMPDIR"] = socketDir
            env["XDG_RUNTIME_DIR"] = File(socketDir, "runtime").apply { mkdirs() }.absolutePath
            env["LD_LIBRARY_PATH"] = File(prefix, "lib").absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            pulseProcess = proc
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { Log.i(TAG, "[PulseAudio] $it") }
                    }
                }
            }, "YonuxPulseLog").apply { isDaemon = true; start() }
            Log.i(TAG, "PulseAudio AAudio started (socket=$socketDir/pulse.sock)")
        }.onFailure { err ->
            Log.w(TAG, "PulseAudio start failed: ${err.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    companion object {
        private const val TAG = "YonuxX11Service"
    }
}
