package io.yonuxos.ui.tui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextMenu
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import io.yonuxos.shell2000.ShizukuBridge
import java.io.File
import java.util.regex.Pattern
import kotlin.math.roundToInt

/**
 * Yonux primary Activity powered by real `termux-app` (`:terminal-emulator` + `:terminal-view`),
 * dp-scaled tab bar & 2-layer Extra Keys, full `More...` context menu, Control Center with direct
 * Shizuku SDK integration, and lazy-launched `termux-x11` (`:lorie` inside isolated `:x11` process).
 */
class MainActivity : AppCompatActivity() {

    private var boundService: TerminalForegroundService? = null
    private var serviceBound = false
    private var failsafeRequested = false

    private lateinit var rootLayout: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var tabStrip: LinearLayout
    private lateinit var tuiContainer: FrameLayout
    private lateinit var extraKeys: ExtraKeysBar
    private lateinit var terminalView: TerminalView
    private lateinit var themeChip: TextView
    private lateinit var x11Chip: TextView

    private var activeTabIndex = 0
    private var x11Active = false
    private var darkTheme = true
    private var keepScreenOn = false
    private var textSizePx = 36

    private val pickFontLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importCustomFont(uri)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private fun spPx(sp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics).roundToInt()

    private fun chipDrawable(fillHex: String, strokeHex: String, radiusDp: Float = 8f, strokeDp: Float = 1f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(Color.parseColor(fillHex))
            setStroke(dpF(strokeDp).roundToInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
    }

    private val viewClient = object : TerminalViewClient {
        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                val step = dp(1).coerceAtLeast(2)
                val increase = scale > 1f
                textSizePx = (textSizePx + if (increase) step else -step).coerceIn(spPx(9f), spPx(28f))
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
            keepScreenOn = svc.isWakeLockHeld()
            applyKeepScreenOnFlag()

            svc.onSessionsChanged = { runOnUiThread { syncActiveSessionAndTabs() } }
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
                    updateActionChips()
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
            syncActiveSessionAndTabs()
            applyYonuxPalette()
            applyCustomNerdFont()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        failsafeRequested = intent?.getBooleanExtra("failsafe", false) == true ||
            intent?.action == "io.yonuxos.ACTION_FAILSAFE_SHELL"
        textSizePx = spPx(13.5f)
        ShizukuBridge.initAutoBind(this)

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
            setBackgroundColor(Color.parseColor("#12171F"))
            setPadding(dp(10), dp(7), dp(8), dp(7))
        }

        val brand = TextView(this).apply {
            text = "Yonux"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#00E5A3"))
            setPadding(0, 0, dp(8), 0)
        }
        topBar.addView(brand)

        tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(tabStrip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        topBar.addView(
            tabScroll,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        )

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        actionsRow.addView(actionChip("+") {
            val svc = boundService ?: return@actionChip
            val sess = svc.createSession(failsafe = false)
            activeTabIndex = svc.sessions.lastIndex
            terminalView.attachSession(sess)
            refreshTabs()
            tabScroll.post { tabScroll.fullScroll(View.FOCUS_RIGHT) }
        })

        themeChip = actionChip(if (darkTheme) "☀" else "☾") {
            darkTheme = !darkTheme
            updateActionChips()
            applyYonuxPalette()
            terminalView.onScreenUpdated()
        }
        actionsRow.addView(themeChip)

        x11Chip = actionChip("X11") {
            val svc = boundService ?: return@actionChip
            if (x11Active) {
                startActivity(Intent(this, com.termux.x11.MainActivity::class.java))
            } else {
                svc.startX11(gpuTier = preferredGpuTier())
            }
        }
        actionsRow.addView(x11Chip)

        actionsRow.addView(actionChip("⚙") {
            openControlCenter()
        })

        topBar.addView(actionsRow)
        rootLayout.addView(topBar)

        val topDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#21262D"))
        }
        rootLayout.addView(topDivider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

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
        registerForContextMenu(terminalView)

        tuiContainer.addView(
            terminalView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val bottomDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#21262D"))
        }
        rootLayout.addView(bottomDivider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        rootLayout.addView(
            extraKeys,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        updateActionChips()
        setContentView(rootLayout)
    }

    private fun actionChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E6EDF3"))
            background = chipDrawable("#21262D", "#30363D", radiusDp = 8f)
            minWidth = dp(34)
            minimumWidth = dp(34)
            minHeight = dp(34)
            minimumHeight = dp(34)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(5)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun updateActionChips() {
        if (::themeChip.isInitialized) {
            themeChip.text = if (darkTheme) "☀" else "☾"
        }
        if (::x11Chip.isInitialized) {
            if (x11Active) {
                x11Chip.background = chipDrawable("#00E5A3", "#00E5A3", radiusDp = 8f)
                x11Chip.setTextColor(Color.parseColor("#0D1117"))
            } else {
                x11Chip.background = chipDrawable("#21262D", "#30363D", radiusDp = 8f)
                x11Chip.setTextColor(Color.parseColor("#E6EDF3"))
            }
        }
    }

    override fun onCreateContextMenu(menu: ContextMenu, v: View, menuInfo: ContextMenu.ContextMenuInfo?) {
        super.onCreateContextMenu(menu, v, menuInfo)
        menu.setHeaderTitle("Yonux Terminal")
        menu.add(Menu.NONE, MENU_SELECT_URL, 0, "Select URL")
        menu.add(Menu.NONE, MENU_SHARE_TRANSCRIPT, 1, "Share Transcript")
        menu.add(Menu.NONE, MENU_RESET_TERMINAL, 2, "Reset Terminal")
        menu.add(Menu.NONE, MENU_KILL_PROCESS, 3, "Kill Process")
        menu.add(Menu.NONE, MENU_KEEP_SCREEN_ON, 4, "Keep Screen On").apply {
            isCheckable = true
            isChecked = keepScreenOn
        }
        menu.add(Menu.NONE, MENU_CONTROL_CENTER, 5, "Control Center")
    }

    override fun onContextItemSelected(item: MenuItem): Boolean {
        val session = terminalView.currentSession
        return when (item.itemId) {
            MENU_SELECT_URL -> {
                showSelectUrlDialog(session)
                true
            }
            MENU_SHARE_TRANSCRIPT -> {
                shareTranscript(session)
                true
            }
            MENU_RESET_TERMINAL -> {
                session?.reset()
                terminalView.onScreenUpdated()
                Toast.makeText(this, "Terminal reset", Toast.LENGTH_SHORT).show()
                true
            }
            MENU_KILL_PROCESS -> {
                if (session != null) {
                    AlertDialog.Builder(this)
                        .setTitle("Kill Process")
                        .setMessage("Terminate active shell session?")
                        .setPositiveButton("Kill") { _, _ -> closeTab(session) }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                true
            }
            MENU_KEEP_SCREEN_ON -> {
                keepScreenOn = !keepScreenOn
                applyKeepScreenOnFlag()
                boundService?.setWakeLockEnabled(keepScreenOn)
                Toast.makeText(
                    this,
                    if (keepScreenOn) "Keep Screen On + WakeLock enabled" else "Keep Screen On disabled",
                    Toast.LENGTH_SHORT
                ).show()
                true
            }
            MENU_CONTROL_CENTER -> {
                openControlCenter()
                true
            }
            else -> super.onContextItemSelected(item)
        }
    }

    private fun applyKeepScreenOnFlag() {
        if (keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun showSelectUrlDialog(session: TerminalSession?) {
        val transcript = session?.emulator?.screen?.transcriptText ?: ""
        val urls = extractUrls(transcript)
        if (urls.isEmpty()) {
            Toast.makeText(this, "No URLs found in terminal buffer", Toast.LENGTH_SHORT).show()
            return
        }
        val items = urls.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select URL")
            .setItems(items) { _, which ->
                val url = items[which]
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("Yonux URL", url))
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }.onFailure {
                    Toast.makeText(this, "Copied URL to clipboard", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun extractUrls(text: String): List<String> {
        val matcher = URL_PATTERN.matcher(text)
        val found = LinkedHashSet<String>()
        while (matcher.find()) {
            val raw = matcher.group().trimEnd('.', ',', ';', ')', ']', '>', '\'', '"')
            if (raw.isNotEmpty()) found.add(raw)
        }
        return found.toList().asReversed()
    }

    private fun shareTranscript(session: TerminalSession?) {
        val full = session?.emulator?.screen?.transcriptText?.trim() ?: ""
        if (full.isEmpty()) {
            Toast.makeText(this, "Terminal transcript is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val trimmed = if (full.length > MAX_SHARE_CHARS) full.takeLast(MAX_SHARE_CHARS) else full
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Yonux Terminal Transcript")
            putExtra(Intent.EXTRA_TEXT, trimmed)
        }
        startActivity(Intent.createChooser(sendIntent, "Share Transcript"))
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

    private fun syncActiveSessionAndTabs() {
        val svc = boundService ?: return
        if (svc.sessions.isEmpty()) {
            svc.createSession(failsafe = false)
            return
        }
        activeTabIndex = activeTabIndex.coerceIn(0, svc.sessions.lastIndex)
        val target = svc.sessions[activeTabIndex]
        if (terminalView.currentSession != target) {
            terminalView.attachSession(target)
        }
        refreshTabs()
    }

    private fun closeTab(session: TerminalSession) {
        val svc = boundService ?: return
        val idx = svc.sessions.indexOf(session)
        svc.closeSession(session)
        if (idx >= 0 && activeTabIndex >= svc.sessions.size) {
            activeTabIndex = (svc.sessions.size - 1).coerceAtLeast(0)
        }
        if (svc.sessions.isEmpty()) {
            val fresh = svc.createSession(failsafe = false)
            activeTabIndex = 0
            terminalView.attachSession(fresh)
        } else {
            val target = svc.sessions[activeTabIndex.coerceIn(0, svc.sessions.lastIndex)]
            terminalView.attachSession(target)
        }
        refreshTabs()
    }

    private fun showRenameTabDialog(session: TerminalSession, currentTitle: String) {
        val input = EditText(this).apply {
            setText(currentTitle)
            setSelection(currentTitle.length)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename Tab")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                boundService?.renameSession(session, input.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildTabView(session: TerminalSession, title: String, index: Int, active: Boolean): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(34)
            setPadding(dp(10), dp(4), dp(4), dp(4))
            background = if (active) {
                chipDrawable("#132A24", "#00E5A3", radiusDp = 8f, strokeDp = 1.3f)
            } else {
                chipDrawable("#21262D", "#30363D", radiusDp = 8f, strokeDp = 1f)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }

            val labelView = TextView(this@MainActivity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(Color.parseColor(if (active) "#00E5A3" else "#C9D1D9"))
                maxLines = 1
                maxWidth = dp(128)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), dp(4), dp(2))
                setOnClickListener {
                    activeTabIndex = index
                    terminalView.attachSession(session)
                    refreshTabs()
                }
                setOnLongClickListener {
                    showRenameTabDialog(session, title)
                    true
                }
            }
            addView(labelView)

            val closeView = TextView(this@MainActivity).apply {
                text = "×"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(if (active) "#79EBC5" else "#8B949E"))
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener {
                    closeTab(session)
                }
            }
            addView(closeView)
        }
    }

    private fun refreshTabs() {
        tabStrip.removeAllViews()
        val svc = boundService ?: return
        svc.sessions.forEachIndexed { idx, sess ->
            val title = svc.sessionTitles[sess] ?: "Yonux ${idx + 1}"
            tabStrip.addView(buildTabView(sess, title, idx, idx == activeTabIndex))
        }
        if (x11Active) {
            val x11Tab = TextView(this).apply {
                text = "X11 :0"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(34)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setTextColor(Color.parseColor("#0D1117"))
                background = chipDrawable("#00E5A3", "#00E5A3", radiusDp = 8f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, com.termux.x11.MainActivity::class.java))
                }
            }
            tabStrip.addView(x11Tab)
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

        private const val MENU_SELECT_URL = 101
        private const val MENU_SHARE_TRANSCRIPT = 102
        private const val MENU_RESET_TERMINAL = 103
        private const val MENU_KILL_PROCESS = 104
        private const val MENU_KEEP_SCREEN_ON = 105
        private const val MENU_CONTROL_CENTER = 106

        private const val MAX_SHARE_CHARS = 100_000
        private val URL_PATTERN: Pattern = Pattern.compile("https?://[^\\s<>\"'\\)\\]]+")
    }
}
