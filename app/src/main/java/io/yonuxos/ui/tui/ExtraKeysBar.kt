package io.yonuxos.ui.tui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import kotlin.math.roundToInt

/**
 * 2-row configurable Extra Keys bar (`~/.yonux/extra-keys.json`) with density-aware (`dp`/`sp`)
 * rounded pills, sticky CTRL/ALT modifiers, and vertical swipe-up gestures for alternate symbols.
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
    private val swipeThresholdPx = dpF(26f)

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#12171F"))
        setPadding(dp(6), dp(6), dp(6), dp(8))
        renderRows(ExtraKeysConfig.DEFAULT_ROWS)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private fun keyBackground(fillHex: String, strokeHex: String, strokeDp: Float = 1f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(7f)
            setColor(Color.parseColor(fillHex))
            setStroke(dpF(strokeDp).roundToInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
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
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = if (spec.isModifier) {
                        Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    } else {
                        Typeface.MONOSPACE
                    }
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#F0F6FC"))
                    background = keyBackground("#21262D", "#30363D")
                    minHeight = dp(44)
                    minimumHeight = dp(44)
                    setPadding(dp(3), dp(8), dp(3), dp(8))
                    isClickable = true
                    isFocusable = false
                    maxLines = 1
                }

                var downY = 0f
                keyView.setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downY = event.y
                            if (!spec.isModifier) {
                                v.background = keyBackground("#30363D", "#58A6FF")
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val swipedUp = (downY - event.y) > swipeThresholdPx
                            if (spec.isModifier) {
                                toggleModifier(spec.label.uppercase())
                            } else {
                                v.background = keyBackground("#21262D", "#30363D")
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
                                v.background = keyBackground("#21262D", "#30363D")
                            }
                            true
                        }
                        else -> true
                    }
                }

                if (spec.isModifier) {
                    modifierViews[spec.label.uppercase()] = keyView
                    updateModifierStyle(
                        spec.label.uppercase(),
                        if (spec.label.equals("CTRL", true)) ctrlActive else altActive
                    )
                }

                val lp = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (keyIdx < keys.lastIndex) marginEnd = dp(5)
                }
                rowLayout.addView(keyView, lp)
            }
            val rowLp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (rowIdx < rows.lastIndex) bottomMargin = dp(6)
            }
            addView(rowLayout, rowLp)
        }
    }

    private fun formatKeyLabel(spec: ExtraKeySpec): CharSequence {
        val alt = spec.altLabel ?: return spec.label
        val combined = "${spec.label} $alt"
        return SpannableString(combined).apply {
            val altStart = spec.label.length + 1
            setSpan(RelativeSizeSpan(0.76f), altStart, combined.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Color.parseColor("#79C0FF")), altStart, combined.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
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
            v.background = keyBackground("#00E5A3", "#00E5A3", 1.5f)
            v.setTextColor(Color.parseColor("#0D1117"))
        } else {
            v.background = keyBackground("#21262D", "#30363D", 1f)
            v.setTextColor(Color.parseColor("#F0F6FC"))
        }
    }
}
