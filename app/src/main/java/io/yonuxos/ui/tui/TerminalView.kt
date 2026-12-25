package io.yonuxos.ui.tui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * Custom Canvas terminal renderer with 24-bit Truecolor, undercurl wave drawing, SGR 1006
 * touch reporting, NerdFont typeface hook, pinch-to-zoom, and raw IME input flags.
 */
class TerminalView(
    context: Context,
    private val extraKeys: ExtraKeysBar
) : View(context) {

    var session: TerminalSession? = null
        set(value) {
            field?.onRedraw = null
            field = value
            value?.onRedraw = { postInvalidate() }
            recalculateGrid()
            invalidate()
        }

    var darkTheme: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private var fontSizePx: Float = 36f
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = fontSizePx
    }
    private val bgPaint = Paint()
    private val curlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val curlPath = Path()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                fontSizePx = (fontSizePx * detector.scaleFactor).coerceIn(20f, 72f)
                textPaint.textSize = fontSizePx
                recalculateGrid()
                invalidate()
                return true
            }
        }
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun setCustomTypeface(typeface: Typeface) {
        textPaint.typeface = typeface
        recalculateGrid()
        invalidate()
    }

    private fun charWidth(): Float = textPaint.measureText("M").coerceAtLeast(8f)
    private fun lineHeight(): Float {
        val fm = textPaint.fontMetrics
        return (fm.descent - fm.ascent + fm.leading).coerceAtLeast(16f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalculateGrid()
    }

    private fun recalculateGrid() {
        val s = session ?: return
        if (width <= 0 || height <= 0) return
        val cols = (width / charWidth()).toInt().coerceAtLeast(20)
        val rows = (height / lineHeight()).toInt().coerceAtLeast(5)
        s.resize(rows, cols)
    }

    override fun onDraw(canvas: Canvas) {
        val defaultBg = if (darkTheme) Color.parseColor("#0D1117") else Color.parseColor("#F6F8FA")
        val defaultFg = if (darkTheme) Color.parseColor("#E6EDF3") else Color.parseColor("#1F2328")
        canvas.drawColor(defaultBg)

        val s = session ?: return
        val cw = charWidth()
        val lh = lineHeight()
        val baselineOffset = -textPaint.fontMetrics.ascent

        synchronized(s.emulator) {
            val buf = s.emulator.buffer
            for (r in 0 until buf.rows) {
                val yTop = r * lh
                val yBase = yTop + baselineOffset
                for (c in 0 until buf.cols) {
                    val cell = buf.getCell(r, c)
                    val x = c * cw
                    val fg = if (cell.style.fgArgb == TerminalStyle.DEFAULT_FG) defaultFg else cell.style.fgArgb
                    val bg = if (cell.style.bgArgb == TerminalStyle.DEFAULT_BG) defaultBg else cell.style.bgArgb
                    val drawFg = if (cell.style.inverse) bg else fg
                    val drawBg = if (cell.style.inverse) fg else bg

                    if (drawBg != defaultBg) {
                        bgPaint.color = drawBg
                        canvas.drawRect(x, yTop, x + cw, yTop + lh, bgPaint)
                    }
                    if (cell.ch != ' ') {
                        textPaint.color = drawFg
                        textPaint.isFakeBoldText = cell.style.bold
                        textPaint.textSkewX = if (cell.style.italic) -0.25f else 0f
                        canvas.drawText(cell.ch.toString(), x, yBase, textPaint)
                    }
                    if (cell.style.undercurl) {
                        curlPaint.color = drawFg
                        curlPath.reset()
                        val uy = yBase + 4f
                        curlPath.moveTo(x, uy)
                        curlPath.quadTo(x + cw * 0.25f, uy - 3f, x + cw * 0.5f, uy)
                        curlPath.quadTo(x + cw * 0.75f, uy + 3f, x + cw, uy)
                        canvas.drawPath(curlPath, curlPaint)
                    } else if (cell.style.underline) {
                        curlPaint.color = drawFg
                        canvas.drawLine(x, yBase + 3f, x + cw, yBase + 3f, curlPaint)
                    }
                }
            }

            // Cyber-emerald cursor block
            val cx = buf.cursorCol * cw
            val cy = buf.cursorRow * lh
            bgPaint.color = Color.argb(180, 0, 229, 163)
            canvas.drawRect(cx, cy, cx + cw, cy + lh, bgPaint)
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Force raw non-predictive IME mode so commands and shortcuts are never mangled.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val str = text?.toString() ?: return true
                sendProcessedText(str)
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) session?.writeText("\u007f".repeat(beforeLength))
                return true
            }
        }
    }

    private fun sendProcessedText(text: String) {
        val s = session ?: return
        if (text.length == 1) {
            var ch = text[0]
            val useCtrl = extraKeys.consumeCtrl()
            val useAlt = extraKeys.consumeAlt()
            if (useCtrl && ch.isLetter()) {
                ch = (ch.uppercaseChar().code and 0x1F).toChar()
            }
            val payload = if (useAlt) "\u001b$ch" else "$ch"
            s.writeText(payload)
        } else {
            s.writeText(text)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = session ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_ENTER -> { s.writeText("\r"); return true }
            KeyEvent.KEYCODE_DEL -> { s.writeText("\u007f"); return true }
            KeyEvent.KEYCODE_TAB -> { s.writeText("\t"); return true }
            KeyEvent.KEYCODE_ESCAPE -> { s.writeText("\u001b"); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { s.writeText("\u001b[A"); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { s.writeText("\u001b[B"); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { s.writeText("\u001b[C"); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { s.writeText("\u001b[D"); return true }
            else -> {
                val unicode = event.unicodeChar
                if (unicode != 0) {
                    val ch = unicode.toChar()
                    val ctrl = event.isCtrlPressed || extraKeys.consumeCtrl()
                    val alt = event.isAltPressed || extraKeys.consumeAlt()
                    val mapped = if (ctrl && ch.isLetter()) (ch.uppercaseChar().code and 0x1F).toChar() else ch
                    s.writeText(if (alt) "\u001b$mapped" else "$mapped")
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        val s = session ?: return true
        if (event.actionMasked == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
            requestFocus()
            if (s.emulator.sgrMouse1006Enabled) {
                val col = (event.x / charWidth()).toInt() + 1
                val row = (event.y / lineHeight()).toInt() + 1
                s.writeText(s.emulator.encodeSgrMouse(0, col, row, true))
                s.writeText(s.emulator.encodeSgrMouse(0, col, row, false))
            } else {
                val imm = context.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        return true
    }
}
