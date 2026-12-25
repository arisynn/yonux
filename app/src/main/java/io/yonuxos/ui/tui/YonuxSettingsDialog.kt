package io.yonuxos.ui.tui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Process
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.yonuxos.runtime.PackManagerBridge
import io.yonuxos.shell2000.AdbTlsBridge
import io.yonuxos.shell2000.Shell2000BinderProvider
import io.yonuxos.shell2000.Shell2000BootReceiver
import io.yonuxos.shell2000.ShizukuBridge
import org.json.JSONObject
import java.io.File

/**
 * In-app Yonux Control Center dialog (Nerd Font import, Extra Keys JSON, GPU Tier selector,
 * runtime pack status, and UID 2000 Wireless ADB pairing/bootstrap + Phantom Process Killer fix).
 */
object YonuxSettingsDialog {

    private val GPU_TIERS = listOf("auto", "turnip", "vkproxy", "virgl", "software")

    fun show(
        context: Context,
        currentGpuTier: String,
        onGpuTierSelected: (String) -> Unit,
        onPickNerdFont: () -> Unit,
        onWriteDefaultExtraKeys: () -> Unit,
        onRunInTerminal: (String) -> Unit,
        onStartX11: (String) -> Unit,
        onStopX11: () -> Unit
    ) {
        val prefix = PackManagerBridge.prefixDir(context)
        val home = PackManagerBridge.homeDir(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(32, 24, 32, 24)
        }

        fun sectionTitle(title: String) = TextView(context).apply {
            text = title
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E5A3"))
            setPadding(0, 18, 0, 8)
        }

        fun statusLine(textStr: String) = TextView(context).apply {
            text = textStr
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 2, 0, 2)
        }

        fun actionBtn(label: String, accent: Boolean = false, onClick: () -> Unit) = Button(context).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(if (accent) Color.parseColor("#0D1117") else Color.parseColor("#E6EDF3"))
            setBackgroundColor(if (accent) Color.parseColor("#00E5A3") else Color.parseColor("#21262D"))
            setOnClickListener { onClick() }
        }

        fun installed(rel: String): String = if (File(prefix, rel).exists()) "INSTALLED" else "not installed"

        // 1. Runtime & Packages Status
        container.addView(sectionTitle("Runtime & Packages (io.yonuxos)"))
        container.addView(statusLine("Glibc 2.44    : ${installed("glibc/lib/ld-linux-aarch64.so.1")}"))
        container.addView(statusLine("Mesa Turnip   : ${installed("glibc/share/vulkan/icd.d/freedreno_icd.aarch64.json")}"))
        container.addView(statusLine("Box64 x86_64  : ${installed("glibc/bin/box64")}"))
        container.addView(statusLine("PulseAudio    : ${installed("bin/pulseaudio")}"))
        container.addView(statusLine("VirGL Host    : ${installed("bin/virgl_test_server_android")}"))
        container.addView(statusLine("AdrenoTools   : ${installed("drivers/bionic-adrenotools")}"))

        val dialogHolder = arrayOfNulls<AlertDialog>(1)

        container.addView(actionBtn("Sync & Fetch All Runtime Packs (Terminal)") {
            dialogHolder[0]?.dismiss()
            onRunInTerminal("pkg update && pack-ctl fetch all\n")
        })

        // 2. Display, GPU Tier & X11
        container.addView(sectionTitle("X11 On-Demand & GPU Tier ($currentGpuTier)"))
        var selectedTier = currentGpuTier
        val tierStatus = statusLine("Active GPU profile: $selectedTier")
        container.addView(tierStatus)

        val tierRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        GPU_TIERS.forEach { tier ->
            val b = Button(context).apply {
                text = tier
                textSize = 10f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(12, 6, 12, 6)
                setTextColor(if (tier == selectedTier) Color.parseColor("#0D1117") else Color.parseColor("#E6EDF3"))
                setBackgroundColor(if (tier == selectedTier) Color.parseColor("#00E5A3") else Color.parseColor("#21262D"))
                setOnClickListener {
                    selectedTier = tier
                    onGpuTierSelected(tier)
                    tierStatus.text = "Active GPU profile: $selectedTier"
                    Toast.makeText(context, "GPU tier set to $tier", Toast.LENGTH_SHORT).show()
                }
            }
            tierRow.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 4 })
        }
        container.addView(tierRow)

        val x11Row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        x11Row.addView(
            actionBtn("Start X11 :0", accent = true) {
                dialogHolder[0]?.dismiss()
                onStartX11(selectedTier)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8 }
        )
        x11Row.addView(
            actionBtn("Stop X11 (0 MB)") {
                dialogHolder[0]?.dismiss()
                onStopX11()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        container.addView(x11Row)

        // 3. TUI Customization (Nerd Font + Extra Keys JSON)
        container.addView(sectionTitle("TUI Customization"))
        val customFont = listOf(File(home, ".yonux/font.ttf"), File(home, ".yonux/font.otf")).firstOrNull { it.isFile }
        container.addView(statusLine("Font          : ${customFont?.name ?: "Built-in Monospace"}"))
        container.addView(actionBtn("Import Nerd Font (.ttf / .otf)") {
            dialogHolder[0]?.dismiss()
            onPickNerdFont()
        })
        container.addView(actionBtn("Create/Reload ~/.yonux/extra-keys.json") {
            onWriteDefaultExtraKeys()
            Toast.makeText(context, "Saved & reloaded ~/.yonux/extra-keys.json", Toast.LENGTH_SHORT).show()
        })

        // 4. UID 2000 Wireless ADB & Phantom Process Killer
        container.addView(sectionTitle("UID 2000 Bridge (Wireless ADB / Shizuku)"))
        val binderActive = Shell2000BinderProvider.currentService != null
        val shizukuInstalled = ShizukuBridge.isShizukuInstalled(context)
        val uid2000Status = statusLine(
            "Binder UID 2000: ${if (binderActive) "ACTIVE" else "inactive"} | Shizuku: ${if (shizukuInstalled) "detected" else "not installed"}"
        )
        container.addView(uid2000Status)

        val hostPortInput = EditText(context).apply {
            hint = "127.0.0.1:<port> (Wireless Debugging)"
            setHintTextColor(Color.parseColor("#7D8590"))
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val codeInput = EditText(context).apply {
            hint = "6-digit Pairing Code (for Pair)"
            setHintTextColor(Color.parseColor("#7D8590"))
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        container.addView(hostPortInput)
        container.addView(codeInput)

        val adbResult = statusLine("")
        container.addView(adbResult)

        fun parseEndpoint(raw: String): Pair<String, Int>? {
            val s = raw.trim()
            val idx = s.lastIndexOf(':')
            if (idx <= 0 || idx >= s.length - 1) return null
            val p = s.substring(idx + 1).toIntOrNull() ?: return null
            return s.substring(0, idx) to p
        }

        val adbRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        adbRow.addView(
            actionBtn("Pair ADB TLS") {
                val ep = parseEndpoint(hostPortInput.text.toString())
                val code = codeInput.text.toString().trim()
                if (ep == null || code.isEmpty()) {
                    adbResult.text = "Enter host:port and 6-digit code"
                    return@actionBtn
                }
                adbResult.text = "Pairing ${ep.first}:${ep.second}..."
                Thread {
                    val cert = AdbTlsBridge.certFile(context)
                    val key = AdbTlsBridge.keyFile(context)
                    val raw = AdbTlsBridge.nativePairWirelessAdb(ep.first, ep.second, code, cert.absolutePath, key.absolutePath)
                    val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                    val msg = if (obj.optBoolean("ok")) "Paired OK! Now enter Connect port & tap Bootstrap." else "Pair error: ${obj.optString("error", raw)}"
                    adbResult.post { adbResult.text = msg }
                }.start()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8 }
        )
        adbRow.addView(
            actionBtn("Bootstrap UID 2000") {
                val ep = parseEndpoint(hostPortInput.text.toString())
                if (ep == null) {
                    adbResult.text = "Enter Wireless Debugging connect host:port"
                    return@actionBtn
                }
                adbResult.text = "Bootstrapping UID 2000 daemon..."
                Thread {
                    val cert = AdbTlsBridge.certFile(context)
                    val key = AdbTlsBridge.keyFile(context)
                    val cmd = AdbTlsBridge.buildDaemonLaunchCommand(context.applicationInfo.sourceDir, Process.myUid())
                    val raw = AdbTlsBridge.nativeExecAdbShell(ep.first, ep.second, cert.absolutePath, key.absolutePath, cmd)
                    val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                    val ok = obj.optBoolean("ok")
                    if (ok) {
                        context.getSharedPreferences(Shell2000BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
                            .edit()
                            .putBoolean(Shell2000BootReceiver.KEY_AUTO_REBOOTSTRAP, true)
                            .apply()
                    }
                    val msg = if (ok) "UID 2000 daemon started! Auto-rebootstrap enabled." else "Bootstrap error: ${obj.optString("error", raw)}"
                    adbResult.post { adbResult.text = msg }
                }.start()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        container.addView(adbRow)

        container.addView(actionBtn("Fix Phantom Process Killer (Android 12–16)") {
            val svc = Shell2000BinderProvider.currentService
            if (svc == null) {
                adbResult.text = "UID 2000 daemon not active yet. Pair & Bootstrap first."
            } else {
                Thread {
                    val out = runCatching { svc.applyPhantomProcessFix() }.getOrElse { it.message ?: "error" }
                    adbResult.post { adbResult.text = "Phantom fix: $out" }
                }.start()
            }
        })

        val scroll = ScrollView(context).apply { addView(container) }
        val dlg = AlertDialog.Builder(context)
            .setTitle("Yonux Control Center")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .create()
        dialogHolder[0] = dlg
        dlg.show()
    }
}
