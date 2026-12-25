package io.yonuxos.ui.tui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Process
import android.text.InputType
import android.util.TypedValue
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.yonuxos.runtime.PackManagerBridge
import io.yonuxos.shell2000.AdbTlsBridge
import io.yonuxos.shell2000.Shell2000BootReceiver
import io.yonuxos.shell2000.ShizukuBridge
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * In-app Yonux Control Center dialog (Nerd Font import, Extra Keys JSON, GPU Tier selector,
 * runtime pack sync via `yonux-pkg`, direct Shizuku SDK permission/status, and UID 2000 bridge).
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
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()
        fun dpF(v: Float): Float = v * density

        fun pillBg(fillHex: String, strokeHex: String, radiusDp: Float = 8f): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(radiusDp)
                setColor(Color.parseColor(fillHex))
                setStroke(dp(1).coerceAtLeast(1), Color.parseColor(strokeHex))
            }
        }

        val prefix = PackManagerBridge.prefixDir(context)
        val home = PackManagerBridge.homeDir(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }

        fun sectionTitle(title: String) = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E5A3"))
            setPadding(0, dp(14), 0, dp(6))
        }

        fun statusLine(textStr: String) = TextView(context).apply {
            text = textStr
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, dp(2), 0, dp(2))
        }

        fun styleButton(btn: Button, accent: Boolean) {
            btn.setTextColor(if (accent) Color.parseColor("#0D1117") else Color.parseColor("#F0F6FC"))
            btn.background = if (accent) {
                pillBg("#00E5A3", "#00E5A3")
            } else {
                pillBg("#21262D", "#30363D")
            }
        }

        fun actionBtn(label: String, accent: Boolean = false, onClick: () -> Unit) = Button(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isAllCaps = false
            minHeight = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            styleButton(this, accent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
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
            onRunInTerminal("yonux-pkg update && pack-ctl fetch all\n")
        })

        // 2. Display, GPU Tier & X11
        val gpuHeader = sectionTitle("X11 On-Demand & GPU Tier ($currentGpuTier)")
        container.addView(gpuHeader)
        var selectedTier = currentGpuTier
        val tierStatus = statusLine("Active GPU profile: $selectedTier")
        container.addView(tierStatus)

        val tierButtons = mutableMapOf<String, Button>()
        fun refreshTierHighlights() {
            tierButtons.forEach { (tier, btn) ->
                styleButton(btn, tier == selectedTier)
            }
            gpuHeader.text = "X11 On-Demand & GPU Tier ($selectedTier)"
            tierStatus.text = "Active GPU profile: $selectedTier"
        }

        val tierRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        GPU_TIERS.forEachIndexed { idx, tier ->
            val b = Button(context).apply {
                text = tier
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(36)
                minimumHeight = dp(36)
                setPadding(dp(4), dp(6), dp(4), dp(6))
                styleButton(this, tier == selectedTier)
                setOnClickListener {
                    selectedTier = tier
                    onGpuTierSelected(tier)
                    refreshTierHighlights()
                    Toast.makeText(context, "GPU tier set to $tier", Toast.LENGTH_SHORT).show()
                }
            }
            tierButtons[tier] = b
            tierRow.addView(
                b,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < GPU_TIERS.lastIndex) marginEnd = dp(4)
                }
            )
        }
        container.addView(tierRow)

        val x11Row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        x11Row.addView(
            actionBtn("Start X11 :0", accent = true) {
                dialogHolder[0]?.dismiss()
                onStartX11(selectedTier)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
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

        // 4. UID 2000 Shizuku SDK & Wireless ADB
        container.addView(sectionTitle("UID 2000 Bridge (Shizuku / Wireless ADB)"))
        val uid2000Status = statusLine("")
        val shizukuStatusLine = statusLine("")
        val adbResult = statusLine("")

        var shizukuBtn: Button? = null
        fun refreshUid2000Status() {
            val status = ShizukuBridge.getStatus(context)
            val active = ShizukuBridge.activeService() != null
            uid2000Status.text = "UID 2000 Bridge: ${if (active) "ACTIVE" else "inactive"}"
            shizukuStatusLine.text = "Shizuku Status : ${ShizukuBridge.statusLabel(context)}"
            shizukuBtn?.let { btn ->
                btn.text = when (status) {
                    ShizukuBridge.ShizukuStatus.GRANTED ->
                        if (active) "Shizuku Aktif (UID 2000)" else "Sambungkan Shizuku UID 2000"
                    else -> "Minta Izin Shizuku"
                }
                styleButton(
                    btn,
                    status == ShizukuBridge.ShizukuStatus.PERMISSION_REQUIRED ||
                        (status == ShizukuBridge.ShizukuStatus.GRANTED && active)
                )
            }
        }

        container.addView(uid2000Status)
        container.addView(shizukuStatusLine)

        val createdShizukuBtn = actionBtn("Minta Izin Shizuku") {
            when (ShizukuBridge.getStatus(context)) {
                ShizukuBridge.ShizukuStatus.NOT_INSTALLED -> {
                    adbResult.text = "Shizuku belum terpasang. Install aplikasi Shizuku atau gunakan Wireless ADB di bawah."
                }
                ShizukuBridge.ShizukuStatus.STOPPED -> {
                    adbResult.text = "Layanan Shizuku belum berjalan. Jalankan Shizuku terlebih dahulu lalu coba lagi."
                }
                ShizukuBridge.ShizukuStatus.PERMISSION_REQUIRED -> {
                    adbResult.text = "Meminta izin Shizuku..."
                    ShizukuBridge.requestPermission(context) { granted ->
                        adbResult.post {
                            adbResult.text = if (granted) {
                                "Izin Shizuku diberikan! Menghubungkan UID 2000 UserService..."
                            } else {
                                "Izin Shizuku ditolak."
                            }
                            refreshUid2000Status()
                        }
                        if (granted) {
                            Thread {
                                val bound = ShizukuBridge.ensureBoundBlocking(context, 3000L)
                                adbResult.post {
                                    adbResult.text = if (bound != null) {
                                        "Shizuku UID 2000 aktif (as-shell siap dipakai)."
                                    } else {
                                        "Izin Shizuku aktif; UserService akan terhubung otomatis."
                                    }
                                    refreshUid2000Status()
                                }
                            }.start()
                        }
                    }
                }
                ShizukuBridge.ShizukuStatus.GRANTED -> {
                    adbResult.text = "Menghubungkan Shizuku UID 2000..."
                    Thread {
                        val bound = ShizukuBridge.ensureBoundBlocking(context, 3000L)
                        adbResult.post {
                            adbResult.text = if (bound != null) {
                                "Shizuku UID 2000 terhubung (uid=${runCatching { bound.uid }.getOrDefault(2000)})."
                            } else {
                                "Gagal bind Shizuku UserService. Pastikan layanan Shizuku aktif."
                            }
                            refreshUid2000Status()
                        }
                    }.start()
                }
            }
            refreshUid2000Status()
        }
        shizukuBtn = createdShizukuBtn
        container.addView(createdShizukuBtn)
        refreshUid2000Status()

        val hostPortInput = EditText(context).apply {
            hint = "127.0.0.1:<port> (Wireless Debugging)"
            setHintTextColor(Color.parseColor("#7D8590"))
            setTextColor(Color.parseColor("#F0F6FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = pillBg("#161B22", "#30363D", 6f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val codeInput = EditText(context).apply {
            hint = "6-digit Pairing Code (for Pair)"
            setHintTextColor(Color.parseColor("#7D8590"))
            setTextColor(Color.parseColor("#F0F6FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = pillBg("#161B22", "#30363D", 6f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        container.addView(hostPortInput)
        container.addView(codeInput)
        container.addView(adbResult)

        fun parseEndpoint(raw: String): Pair<String, Int>? {
            val s = raw.trim()
            val idx = s.lastIndexOf(':')
            if (idx <= 0 || idx >= s.length - 1) return null
            val p = s.substring(idx + 1).toIntOrNull() ?: return null
            return s.substring(0, idx) to p
        }

        val adbRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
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
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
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
                    adbResult.post {
                        adbResult.text = msg
                        refreshUid2000Status()
                    }
                }.start()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        container.addView(adbRow)

        container.addView(actionBtn("Fix Phantom Process Killer (Android 12–17)") {
            adbResult.text = "Applying Phantom Process Killer fix..."
            Thread {
                val svc = ShizukuBridge.activeService()
                    ?: ShizukuBridge.ensureBoundBlocking(context, 3000L)
                if (svc == null) {
                    adbResult.post {
                        adbResult.text = "UID 2000 daemon belum aktif. Beri izin Shizuku atau Pair & Bootstrap ADB dulu."
                        refreshUid2000Status()
                    }
                } else {
                    val out = runCatching { svc.applyPhantomProcessFix() }.getOrElse { it.message ?: "error" }
                    adbResult.post {
                        adbResult.text = "Phantom fix: $out"
                        refreshUid2000Status()
                    }
                }
            }.start()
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
