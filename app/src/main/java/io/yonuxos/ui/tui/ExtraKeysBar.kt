package io.yonuxos.ui.tui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * 2-row configurable Extra Keys bar (`~/.yonux/extra-keys.json`) with sticky CTRL/ALT modifiers
 * and vertical swipe-up gestures for alternate symbols (`/` -> `\`, `-` -> `_`, `TAB` -> `S-TAB`, etc.).
 */
class ExtraKeysBar(
    context: Context,
    private val onKeySequence: (String) -> Unit
) : LinearLayout(context) {

    var ctrlActive = false
        private set
    var altActive = false
        private set

    private val modifierViews = mutableMapOf<String, TextView>()
    private val swipeThresholdPx = 28f * resources.displayMetrics.density

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#161B22"))
        setPadding(6, 4, 6, 6)
        renderRows(ExtraKeysConfig.DEFAULT_ROWS)
    }

    fun reloadFromHome(homeDir: File) {
        val cfgFile = File(homeDir, ".yonux/extra-keys.json")
        val rows = if (cfgFile.isFile) {
            runCatching { ExtraKeysConfig.parseJson(cfgFile.readText()) }
                .getOrElse { ExtraKeysConfig.DEFAULT_ROWS }
        } else {
            ExtraKeysConfig.DEFAULT_ROWS
        }
        renderRows(rows)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun renderRows(rows: List<List<ExtraKeySpec>>) {
        removeAllViews()
        modifierViews.clear()

        rows.forEachIndexed { rowIdx, keys ->
            val rowLayout = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            keys.forEachIndexed { keyIdx, spec ->
                val keyView = TextView(context).apply {
                    text = formatKeyLabel(spec)
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#E6EDF3"))
                    setBackgroundColor(Color.parseColor("#21262D"))
                    setPadding(4, 10, 4, 10)
                    isClickable = true
                    isFocusable = false
                }

                var downY = 0f
                keyView.setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downY = event.y
                            if (!spec.isModifier) {
                                v.setBackgroundColor(Color.parseColor("#30363D"))
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val swipedUp = (downY - event.y) > swipeThresholdPx
                            if (spec.isModifier) {
                                toggleModifier(spec.label.uppercase())
                            } else {
                                v.setBackgroundColor(Color.parseColor("#21262D"))
                                val out = if (swipedUp && !spec.altSeq.isNullOrEmpty()) {
                                    spec.altSeq
                                } else {
                                    spec.seq
                                }
                                onKeySequence(out)
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            if (!spec.isModifier) {
                                v.setBackgroundColor(Color.parseColor("#21262D"))
                            }
                            true
                        }
                        else -> true
                    }
                }

                if (spec.isModifier) {
                    modifierViews[spec.label.uppercase()] = keyView
                    updateModifierStyle(spec.label.uppercase(), if (spec.label.equals("CTRL", true)) ctrlActive else altActive)
                }

                val lp = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (keyIdx < keys.lastIndex) marginEnd = 6
                }
                rowLayout.addView(keyView, lp)
            }
            val rowLp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (rowIdx < rows.lastIndex) bottomMargin = 5
            }
            addView(rowLayout, rowLp)
        }
    }

    private fun formatKeyLabel(spec: ExtraKeySpec): CharSequence {
        val alt = spec.altLabel ?: return spec.label
        val combined = "${spec.label} $alt"
        return SpannableString(combined).apply {
            val altStart = spec.label.length + 1
            setSpan(RelativeSizeSpan(0.72f), altStart, combined.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Color.parseColor("#7D8590")), altStart, combined.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun toggleModifier(name: String) {
        when (name) {
            "CTRL" -> {
                ctrlActive = !ctrlActive
                updateModifierStyle("CTRL", ctrlActive)
            }
            "ALT" -> {
                altActive = !altActive
                updateModifierStyle("ALT", altActive)
            }
        }
    }

    fun consumeCtrl(): Boolean {
        val active = ctrlActive
        if (active) {
            ctrlActive = false
            updateModifierStyle("CTRL", false)
        }
        return active
    }

    fun consumeAlt(): Boolean {
        val active = altActive
        if (active) {
            altActive = false
            updateModifierStyle("ALT", false)
        }
        return active
    }

    private fun updateModifierStyle(label: String, active: Boolean) {
        val v = modifierViews[label] ?: return
        if (active) {
            v.setBackgroundColor(Color.parseColor("#00E5A3"))
            v.setTextColor(Color.parseColor("#0D1117"))
        } else {
            v.setBackgroundColor(Color.parseColor("#21262D"))
            v.setTextColor(Color.parseColor("#E6EDF3"))
        }
    }
}
