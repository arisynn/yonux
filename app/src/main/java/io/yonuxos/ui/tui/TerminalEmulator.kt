package io.yonuxos.ui.tui

import java.util.Base64

/**
 * Pure Kotlin VT100/ANSI/xterm emulator core supporting:
 * - 24-bit Truecolor SGR (`38;2;r;g;b` / `48;2;r;g;b`)
 * - 256-color SGR (`38;5;n` / `48;5;n`)
 * - Undercurl (`4:3`) for Neovim LSP diagnostics
 * - SGR Mouse tracking mode `1006`
 * - Bracketed Paste mode `2004`
 * - OSC 52 Clipboard copy (`ESC ] 52 ; c ; <base64> BEL/ST`)
 */
class TerminalEmulator(
    rows: Int = 24,
    cols: Int = 80,
    private val onTitleChanged: (String) -> Unit = {},
    private val onOsc52Clipboard: (String) -> Unit = {}
) {
    val buffer = TerminalBuffer(rows, cols)
    var style = TerminalStyle()
        private set

    var sgrMouse1006Enabled = false
        private set
    var bracketedPasteEnabled = false
        private set

    private enum class State { GROUND, ESC, CSI, OSC, OSC_ESC }

    private var state = State.GROUND
    private val csiBuf = StringBuilder()
    private val oscBuf = StringBuilder()

    fun feed(text: String) {
        for (ch in text) {
            processChar(ch)
        }
    }

    fun feedBytes(bytes: ByteArray, length: Int) {
        feed(String(bytes, 0, length, Charsets.UTF_8))
    }

    fun encodeSgrMouse(button: Int, col1Based: Int, row1Based: Int, press: Boolean): String {
        val suffix = if (press) 'M' else 'm'
        return "\u001b[<$button;$col1Based;$row1Based$suffix"
    }

    fun wrapBracketedPaste(text: String): String {
        return if (bracketedPasteEnabled) "\u001b[200~$text\u001b[201~" else text
    }

    private fun processChar(ch: Char) {
        when (state) {
            State.GROUND -> when (ch) {
                '\u001b' -> state = State.ESC
                '\n' -> buffer.newLine()
                '\r' -> buffer.carriageReturn()
                '\b' -> buffer.backspace()
                '\t' -> buffer.tab()
                '\u0007' -> {} // BEL
                else -> if (ch >= ' ') buffer.putChar(ch, style)
            }
            State.ESC -> when (ch) {
                '[' -> { csiBuf.setLength(0); state = State.CSI }
                ']' -> { oscBuf.setLength(0); state = State.OSC }
                else -> state = State.GROUND
            }
            State.CSI -> {
                if (ch.code in 0x40..0x7E) {
                    handleCsi(csiBuf.toString(), ch)
                    state = State.GROUND
                } else {
                    csiBuf.append(ch)
                }
            }
            State.OSC -> when (ch) {
                '\u0007' -> { handleOsc(oscBuf.toString()); state = State.GROUND }
                '\u001b' -> state = State.OSC_ESC
                else -> oscBuf.append(ch)
            }
            State.OSC_ESC -> {
                if (ch == '\\') {
                    handleOsc(oscBuf.toString())
                }
                state = State.GROUND
            }
        }
    }

    private fun handleCsi(rawParams: String, finalChar: Char) {
        val isPrivate = rawParams.startsWith("?")
        val params = rawParams.removePrefix("?")
        when (finalChar) {
            'm' -> handleSgr(params)
            'H', 'f' -> {
                val parts = params.split(';').map { it.toIntOrNull() ?: 1 }
                val r = (parts.getOrNull(0) ?: 1) - 1
                val c = (parts.getOrNull(1) ?: 1) - 1
                buffer.setCursor(r, c)
            }
            'J' -> {
                val mode = params.toIntOrNull() ?: 0
                if (mode == 2 || mode == 3) buffer.clearScreen() else buffer.clearToScreenEnd()
            }
            'K' -> buffer.clearLineToEnd()
            'A' -> buffer.setCursor(buffer.cursorRow - (params.toIntOrNull() ?: 1), buffer.cursorCol)
            'B' -> buffer.setCursor(buffer.cursorRow + (params.toIntOrNull() ?: 1), buffer.cursorCol)
            'C' -> buffer.setCursor(buffer.cursorRow, buffer.cursorCol + (params.toIntOrNull() ?: 1))
            'D' -> buffer.setCursor(buffer.cursorRow, buffer.cursorCol - (params.toIntOrNull() ?: 1))
            'h', 'l' -> if (isPrivate) {
                val enable = finalChar == 'h'
                params.split(';').mapNotNull { it.toIntOrNull() }.forEach { code ->
                    when (code) {
                        1006 -> sgrMouse1006Enabled = enable
                        2004 -> bracketedPasteEnabled = enable
                    }
                }
            }
        }
    }

    private fun handleSgr(raw: String) {
        if (raw.isEmpty()) {
            style = TerminalStyle()
            return
        }
        val tokens = raw.split(';')
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok == "4:3") {
                style = style.copy(underline = true, undercurl = true)
                i++
                continue
            }
            val code = tok.toIntOrNull() ?: 0
            when (code) {
                0 -> style = TerminalStyle()
                1 -> style = style.copy(bold = true)
                3 -> style = style.copy(italic = true)
                4 -> style = style.copy(underline = true)
                7 -> style = style.copy(inverse = true)
                22 -> style = style.copy(bold = false)
                23 -> style = style.copy(italic = false)
                24 -> style = style.copy(underline = false, undercurl = false)
                27 -> style = style.copy(inverse = false)
                in 30..37 -> style = style.copy(fgArgb = ANSI_16[code - 30])
                39 -> style = style.copy(fgArgb = TerminalStyle.DEFAULT_FG)
                in 40..47 -> style = style.copy(bgArgb = ANSI_16[code - 40])
                49 -> style = style.copy(bgArgb = TerminalStyle.DEFAULT_BG)
                in 90..97 -> style = style.copy(fgArgb = ANSI_16[code - 90 + 8])
                in 100..107 -> style = style.copy(bgArgb = ANSI_16[code - 100 + 8])
                38, 48 -> {
                    val isFg = code == 38
                    val mode = tokens.getOrNull(i + 1)?.toIntOrNull()
                    if (mode == 2 && i + 4 < tokens.size) {
                        val r = (tokens[i + 2].toIntOrNull() ?: 0).coerceIn(0, 255)
                        val g = (tokens[i + 3].toIntOrNull() ?: 0).coerceIn(0, 255)
                        val b = (tokens[i + 4].toIntOrNull() ?: 0).coerceIn(0, 255)
                        val argb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        style = if (isFg) style.copy(fgArgb = argb) else style.copy(bgArgb = argb)
                        i += 4
                    } else if (mode == 5 && i + 2 < tokens.size) {
                        val idx = (tokens[i + 2].toIntOrNull() ?: 0).coerceIn(0, 255)
                        val argb = ansi256ToArgb(idx)
                        style = if (isFg) style.copy(fgArgb = argb) else style.copy(bgArgb = argb)
                        i += 2
                    }
                }
            }
            i++
        }
    }

    private fun handleOsc(osc: String) {
        val semi = osc.indexOf(';')
        if (semi <= 0) return
        val code = osc.substring(0, semi)
        val payload = osc.substring(semi + 1)
        when (code) {
            "0", "2" -> onTitleChanged(payload)
            "52" -> {
                val sep = payload.indexOf(';')
                if (sep >= 0) {
                    val b64 = payload.substring(sep + 1)
                    runCatching {
                        val decoded = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
                        onOsc52Clipboard(decoded)
                    }
                }
            }
        }
    }

    private fun ansi256ToArgb(n: Int): Int {
        if (n < 16) return ANSI_16[n]
        if (n >= 232) {
            val g = 8 + (n - 232) * 10
            return (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        val idx = n - 16
        val r = (idx / 36) * 51
        val g = ((idx / 6) % 6) * 51
        val b = (idx % 6) * 51
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    companion object {
        private val ANSI_16 = intArrayOf(
            0xFF0D1117.toInt(), 0xFFFF7B72.toInt(), 0xFF00E5A3.toInt(), 0xFFD29922.toInt(),
            0xFF58A6FF.toInt(), 0xFFBC8CFF.toInt(), 0xFF39C5CF.toInt(), 0xFFB1BAC4.toInt(),
            0xFF484F58.toInt(), 0xFFFFA198.toInt(), 0xFF56D364.toInt(), 0xFFE3B341.toInt(),
            0xFF79C0FF.toInt(), 0xFFD2A8FF.toInt(), 0xFF56D4DD.toInt(), 0xFFE6EDF3.toInt()
        )
    }
}
