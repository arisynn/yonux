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
     * `/system/bin/app_process64` with `-Djava.library.path=$nativeDir` and our APK as `CLASSPATH`.
     * `CmdEntryPoint` loads `libXlorie.so`, binds `$TMPDIR/.X11-unix/X<displayNum>`, and broadcasts
     * its `ICmdEntryInterface` binder straight to `LorieApp.Receiver` inside this same `:x11` process.
     * All stdout/stderr and launch diagnostics are mirrored to `$PREFIX/tmp/xlorie.log`.
     */
    private fun startRealLorieXorg(socketDir: String, displayNum: Int): Boolean {
        val prefix = PackManagerBridge.prefixDir(this)
        val canonicalTmpDir = File(prefix, "tmp").apply { mkdirs() }
        val effectiveTmpDir = if (socketDir.isNotBlank() && File(socketDir).isDirectory) {
            File(socketDir)
        } else {
            canonicalTmpDir
        }
        val x11UnixDir = File(effectiveTmpDir, ".X11-unix").apply { mkdirs() }
        val displaySock = File(x11UnixDir, "X$displayNum")

        if (xorgProcess?.isAlive == true && displaySock.exists()) {
            return true
        }
        if (xorgProcess?.isAlive == true) {
            runCatching { xorgProcess?.destroyForcibly() }
            xorgProcess = null
        }
        if (displaySock.exists()) {
            runCatching { displaySock.delete() }
        }

        val apkPath = applicationInfo.sourceDir
        val nativeDir = applicationInfo.nativeLibraryDir
        val logFile = File(effectiveTmpDir, "xlorie.log")
        val xkbRoot = listOf(
            File(prefix, "share/X11/xkb"),
            File(prefix, "share/xkeyboard-config-2"),
            File(prefix, "glibc/share/X11/xkb"),
            File(prefix, "glibc/share/xkeyboard-config-2")
        ).firstOrNull { it.isDirectory }

        val appProcess = listOf("/system/bin/app_process64", "/system/bin/app_process")
            .firstOrNull { File(it).canExecute() } ?: "/system/bin/app_process"

        fun appendLog(msg: String) {
            Log.i(TAG, "[Xlorie] $msg")
            runCatching { logFile.appendText("$msg\n") }
        }

        runCatching {
            logFile.parentFile?.mkdirs()
            logFile.writeText(
                "=== Yonux Xlorie launch :$displayNum ===\n" +
                    "appProcess=$appProcess\n" +
                    "apkPath=$apkPath\n" +
                    "nativeDir=$nativeDir\n" +
                    "TMPDIR=${effectiveTmpDir.absolutePath}\n" +
                    "XKB_CONFIG_ROOT=${xkbRoot?.absolutePath ?: "<MISSING>"}\n"
            )
        }

        if (xkbRoot == null) {
            appendLog("ERROR: XKB data missing (${prefix.absolutePath}/share/X11/xkb & ${prefix.absolutePath}/share/xkeyboard-config-2). Run: pack-ctl fetch audio-virgl or yonux-pkg install xkeyboard-config")
            return false
        }

        return runCatching {
            val pb = ProcessBuilder(
                appProcess,
                "-Djava.library.path=$nativeDir",
                "/",
                "com.termux.x11.CmdEntryPoint",
                ":$displayNum"
            )
            pb.directory(effectiveTmpDir)
            val env = pb.environment()
            env["CLASSPATH"] = apkPath
            env["TMPDIR"] = effectiveTmpDir.absolutePath
            env["LD_LIBRARY_PATH"] = nativeDir
            env["YONUX_NATIVE_LIB_DIR"] = nativeDir
            env["PREFIX"] = prefix.absolutePath
            env["XKB_CONFIG_ROOT"] = xkbRoot.absolutePath
            env.remove("LD_PRELOAD")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            xorgProcess = proc

            // Mirror all CmdEntryPoint stdout/stderr to both logcat and $PREFIX/tmp/xlorie.log.
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> appendLog(line) }
                    }
                }
            }, "YonuxXlorieLog").apply { isDaemon = true; start() }

            // Wait up to 4 seconds for .X11-unix/X<displayNum> creation or early exit.
            val deadline = System.currentTimeMillis() + 4000L
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) {
                    val code = runCatching { proc.exitValue() }.getOrDefault(-1)
                    appendLog("ERROR: CmdEntryPoint exited early with code=$code")
                    return@runCatching false
                }
                if (displaySock.exists()) {
                    appendLog("READY: Real Xorg Lorie listening at ${displaySock.absolutePath}")
                    return@runCatching true
                }
                Thread.sleep(50)
            }
            if (!displaySock.exists()) {
                appendLog("ERROR: Timed out waiting for ${displaySock.absolutePath} (alive=${proc.isAlive})")
                return@runCatching false
            }
            true
        }.getOrElse { err ->
            appendLog("ERROR: Failed spawning CmdEntryPoint: ${err.stackTraceToString()}")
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
