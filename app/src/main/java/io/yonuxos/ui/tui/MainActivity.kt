package io.yonuxos.ui.tui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import io.yonuxos.runtime.PackManagerBridge
import io.yonuxos.service.TerminalForegroundService
import java.io.File

/**
 * Yonux primary Activity powered by real `termux-app` (`:terminal-emulator` + `:terminal-view`),
 * custom Nerd Font & 2-layer swipe-up Extra Keys, Control Center, and lazy-launched real
 * `termux-x11` (`:lorie` Xorg DDX inside isolated `:x11` process).
 */
class MainActivity : AppCompatActivity() {

    private var boundService: TerminalForegroundService? = null
    private var serviceBound = false
    private var failsafeRequested = false

    private lateinit var rootLayout: LinearLayout
    private lateinit var tabStrip: LinearLayout
    private lateinit var tuiContainer: FrameLayout
    private lateinit var extraKeys: ExtraKeysBar
    private lateinit var terminalView: TerminalView

    private var activeTabIndex = 0
    private var x11Active = false
    private var darkTheme = true
    private var textSizePx = 34

    private val pickFontLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importCustomFont(uri)
        }

    private val viewClient = object : TerminalViewClient {
        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                val increase = scale > 1f
                textSizePx = (textSizePx + if (increase) 2 else -2).coerceIn(18, 72)
                terminalView.setTextSize(textSizePx)
                return 1f
            }
            return scale
        }

        override fun onSingleTapUp(e: MotionEvent?) {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) {}

        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
        override fun onLongPress(event: MotionEvent?): Boolean = false

        override fun readControlKey(): Boolean = extraKeys.consumeCtrl()
        override fun readAltKey(): Boolean = extraKeys.consumeAlt()
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean = false

        override fun onEmulatorSet() {
            applyYonuxPalette()
            applyCustomNerdFont()
        }

        override fun logError(tag: String?, message: String?) { android.util.Log.e(tag ?: "YonuxUI", message ?: "") }
        override fun logWarn(tag: String?, message: String?) { android.util.Log.w(tag ?: "YonuxUI", message ?: "") }
        override fun logInfo(tag: String?, message: String?) { android.util.Log.i(tag ?: "YonuxUI", message ?: "") }
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as TerminalForegroundService.LocalBinder).getService()
            boundService = svc
            svc.onSessionsChanged = { runOnUiThread { refreshTabs() } }
            svc.onSessionTextChanged = { changed ->
                runOnUiThread {
                    if (terminalView.currentSession == changed) {
                        terminalView.onScreenUpdated()
                    }
                }
            }
            svc.onX11StateChanged = { active, _ ->
                runOnUiThread {
                    x11Active = active
                    refreshTabs()
                }
            }
            svc.onClipboardWrite = {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Copied via OSC 52", Toast.LENGTH_SHORT).show()
                }
            }
            if (svc.sessions.isEmpty()) {
                svc.createSession(failsafe = failsafeRequested)
            }
            val home = PackManagerBridge.homeDir(this@MainActivity)
            extraKeys.reloadFromHome(home)
            val current = svc.sessions[activeTabIndex.coerceIn(0, svc.sessions.lastIndex)]
            terminalView.attachSession(current)
            applyYonuxPalette()
            applyCustomNerdFont()
            refreshTabs()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        failsafeRequested = intent?.getBooleanExtra("failsafe", false) == true ||
            intent?.action == "io.yonuxos.ACTION_FAILSAFE_SHELL"

        buildUi()
        val svcIntent = Intent(this, TerminalForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        serviceBound = bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun preferredGpuTier(): String =
        getSharedPreferences(PREFS_UI, MODE_PRIVATE).getString(KEY_GPU_TIER, "auto") ?: "auto"

    private fun savePreferredGpuTier(tier: String) {
        getSharedPreferences(PREFS_UI, MODE_PRIVATE).edit().putString(KEY_GPU_TIER, tier).apply()
    }

    private fun buildUi() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(16, 8, 12, 8)
        }

        val brand = TextView(this).apply {
            text = "Yonux"
            textSize = 15f
            setTextColor(Color.parseColor("#00E5A3"))
            setPadding(0, 0, 16, 0)
        }
        topBar.addView(brand)

        tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topBar.addView(tabStrip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        topBar.addView(headerButton("+") {
            val svc = boundService ?: return@headerButton
            val sess = svc.createSession(failsafe = false)
            activeTabIndex = svc.sessions.lastIndex
            terminalView.attachSession(sess)
            refreshTabs()
        })

        topBar.addView(headerButton("Theme") {
            darkTheme = !darkTheme
            applyYonuxPalette()
            terminalView.onScreenUpdated()
        })

        topBar.addView(headerButton("X11") {
            val svc = boundService ?: return@headerButton
            if (x11Active) {
                startActivity(Intent(this, com.termux.x11.MainActivity::class.java))
            } else {
                svc.startX11(gpuTier = preferredGpuTier())
            }
        })

        topBar.addView(headerButton("⚙") {
            openControlCenter()
        })

        rootLayout.addView(topBar)

        tuiContainer = FrameLayout(this)
        rootLayout.addView(tuiContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        extraKeys = ExtraKeysBar(this) { seq ->
            terminalView.currentSession?.write(seq)
        }
        terminalView = TerminalView(this, null).apply {
            setTerminalViewClient(viewClient)
            setTextSize(textSizePx)
            setBackgroundColor(Color.parseColor("#0D1117"))
            isFocusable = true
            isFocusableInTouchMode = true
        }
        tuiContainer.addView(
            terminalView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        rootLayout.addView(
            extraKeys,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        setContentView(rootLayout)
    }

    private fun openControlCenter() {
        val home = PackManagerBridge.homeDir(this)
        YonuxSettingsDialog.show(
            context = this,
            currentGpuTier = preferredGpuTier(),
            onGpuTierSelected = { tier -> savePreferredGpuTier(tier) },
            onPickNerdFont = {
                pickFontLauncher.launch(arrayOf("font/ttf", "font/otf", "application/octet-stream", "*/*"))
            },
            onWriteDefaultExtraKeys = {
                val cfgFile = File(home, ".yonux/extra-keys.json")
                cfgFile.parentFile?.mkdirs()
                if (!cfgFile.exists()) {
                    cfgFile.writeText(ExtraKeysConfig.defaultJson())
                }
                extraKeys.reloadFromHome(home)
            },
            onRunInTerminal = { command ->
                terminalView.currentSession?.write(command)
            },
            onStartX11 = { tier ->
                boundService?.startX11(gpuTier = tier)
            },
            onStopX11 = {
                boundService?.stopX11()
            }
        )
    }

    private fun importCustomFont(uri: Uri) {
        val home = PackManagerBridge.homeDir(this)
        val outFile = File(home, ".yonux/font.ttf").apply { parentFile?.mkdirs() }
        val ok = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
            val tf = Typeface.createFromFile(outFile)
            terminalView.setTypeface(tf)
            terminalView.onScreenUpdated()
            true
        }.getOrElse {
            outFile.delete()
            false
        }
        Toast.makeText(
            this,
            if (ok) "Applied custom Nerd Font (~/.yonux/font.ttf)" else "Invalid font file (.ttf/.otf required)",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applyCustomNerdFont() {
        val home = PackManagerBridge.homeDir(this)
        val candidate = listOf(File(home, ".yonux/font.ttf"), File(home, ".yonux/font.otf"))
            .firstOrNull { it.isFile && it.length() > 1024L }
        val tf = if (candidate != null) {
            runCatching { Typeface.createFromFile(candidate) }.getOrElse { Typeface.MONOSPACE }
        } else {
            Typeface.MONOSPACE
        }
        terminalView.setTypeface(tf)
    }

    private fun applyYonuxPalette() {
        val bg = if (darkTheme) 0xFF0D1117.toInt() else 0xFFF6F8FA.toInt()
        val fg = if (darkTheme) 0xFFE6EDF3.toInt() else 0xFF1F2328.toInt()
        val cur = 0xFF00E5A3.toInt()
        terminalView.setBackgroundColor(bg)
        rootLayout.setBackgroundColor(bg)
        val emu = terminalView.currentSession?.emulator ?: return
        emu.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_BACKGROUND] = bg
        emu.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_FOREGROUND] = fg
        emu.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = cur
        runCatching { TerminalColors.COLOR_SCHEME.mDefaultColors[com.termux.terminal.TextStyle.COLOR_INDEX_BACKGROUND] = bg }
    }

    private fun headerButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(16, 6, 16, 6)
            setTextColor(Color.parseColor("#E6EDF3"))
            setBackgroundColor(Color.parseColor("#21262D"))
            setOnClickListener { onClick() }
        }
    }

    private fun refreshTabs() {
        tabStrip.removeAllViews()
        val svc = boundService ?: return
        svc.sessions.forEachIndexed { idx, sess ->
            val title = svc.sessionTitles[sess] ?: "Yonux ${idx + 1}"
            val btn = headerButton(title) {
                activeTabIndex = idx
                terminalView.attachSession(sess)
                refreshTabs()
            }
            if (idx == activeTabIndex) {
                btn.setTextColor(Color.parseColor("#00E5A3"))
            }
            tabStrip.addView(btn)
        }
        if (x11Active) {
            tabStrip.addView(headerButton("X11 :0") {
                startActivity(Intent(this, com.termux.x11.MainActivity::class.java))
            }.apply { setTextColor(Color.parseColor("#00E5A3")) })
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        super.onDestroy()
    }

    companion object {
        private const val PREFS_UI = "yonux_ui"
        private const val KEY_GPU_TIER = "preferred_gpu_tier"
    }
}
