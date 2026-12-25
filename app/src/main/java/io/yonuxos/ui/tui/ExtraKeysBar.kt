package io.yonuxos.ui.tui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

/**
 * Customizable Extra Keys row (`ESC`, `CTRL`, `ALT`, `TAB`, `-`, `/`, arrows, etc.)
 * with sticky CTRL/ALT modifier toggles for productive tmux/nvim usage on touchscreens.
 */
class ExtraKeysBar(
    context: Context,
    private val onKeySequence: (String) -> Unit
) : HorizontalScrollView(context) {

    var ctrlActive = false
        private set
    var altActive = false
        private set

    private val buttons = mutableMapOf<String, Button>()

    init {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(Color.parseColor("#161B22"))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 6, 8, 6)
        }

        val keys = listOf(
            "ESC" to "\u001b",
            "CTRL" to "",
            "ALT" to "",
            "TAB" to "\t",
            "-" to "-",
            "/" to "/",
            "|" to "|",
            "~" to "~",
            "LEFT" to "\u001b[D",
            "DOWN" to "\u001b[B",
            "UP" to "\u001b[A",
            "RIGHT" to "\u001b[C",
            "HOME" to "\u001b[H",
            "END" to "\u001b[F"
        )

        keys.forEach { (label, seq) ->
            val btn = Button(context).apply {
                text = label
                textSize = 12f
                typeface = Typeface.MONOSPACE
                isAllCaps = false
                setTextColor(Color.parseColor("#E6EDF3"))
                setBackgroundColor(Color.parseColor("#21262D"))
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(22, 12, 22, 12)
                setOnClickListener {
                    when (label) {
                        "CTRL" -> {
                            ctrlActive = !ctrlActive
                            updateModifierStyle("CTRL", ctrlActive)
                        }
                        "ALT" -> {
                            altActive = !altActive
                            updateModifierStyle("ALT", altActive)
                        }
                        else -> onKeySequence(seq)
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = 8
            }
            buttons[label] = btn
            row.addView(btn, lp)
        }
        addView(row)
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
        val btn = buttons[label] ?: return
        if (active) {
            btn.setBackgroundColor(Color.parseColor("#00E5A3"))
            btn.setTextColor(Color.parseColor("#0D1117"))
        } else {
            btn.setBackgroundColor(Color.parseColor("#21262D"))
            btn.setTextColor(Color.parseColor("#E6EDF3"))
        }
    }
}
