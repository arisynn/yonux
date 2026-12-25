package io.yonuxos.ui.tui

/** Cell style bitflags and 24-bit Truecolor ARGB attributes for the Yonux terminal grid. */
data class TerminalStyle(
    val fgArgb: Int = DEFAULT_FG,
    val bgArgb: Int = DEFAULT_BG,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val undercurl: Boolean = false,
    val inverse: Boolean = false
) {
    companion object {
        const val DEFAULT_FG = 0xFFE6EDF3.toInt()
        const val DEFAULT_BG = 0xFF0D1117.toInt()
    }
}

data class TerminalCell(
    var ch: Char = ' ',
    var style: TerminalStyle = TerminalStyle()
)

class TerminalBuffer(var rows: Int, var cols: Int) {
    private var grid: Array<Array<TerminalCell>> =
        Array(rows) { Array(cols) { TerminalCell() } }
    private val scrollback = ArrayDeque<String>(MAX_SCROLLBACK)

    var cursorRow: Int = 0
    var cursorCol: Int = 0

    fun getCell(r: Int, c: Int): TerminalCell = grid[r][c]

    fun putChar(ch: Char, style: TerminalStyle) {
        if (cursorCol >= cols) {
            cursorCol = 0
            newLine()
        }
        grid[cursorRow][cursorCol] = TerminalCell(ch, style)
        cursorCol++
    }

    fun newLine() {
        if (cursorRow + 1 >= rows) {
            val topLine = buildString {
                for (c in 0 until cols) append(grid[0][c].ch)
            }.trimEnd()
            if (scrollback.size >= MAX_SCROLLBACK) scrollback.removeFirst()
            scrollback.addLast(topLine)
            for (r in 0 until rows - 1) {
                grid[r] = grid[r + 1]
            }
            grid[rows - 1] = Array(cols) { TerminalCell() }
        } else {
            cursorRow++
        }
    }

    fun carriageReturn() {
        cursorCol = 0
    }

    fun backspace() {
        if (cursorCol > 0) cursorCol--
    }

    fun tab() {
        val next = ((cursorCol / 8) + 1) * 8
        cursorCol = next.coerceAtMost(cols - 1)
    }

    fun clearScreen() {
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                grid[r][c] = TerminalCell()
            }
        }
        cursorRow = 0
        cursorCol = 0
    }

    fun clearLineToEnd() {
        for (c in cursorCol until cols) {
            grid[cursorRow][c] = TerminalCell()
        }
    }

    fun clearToScreenEnd() {
        clearLineToEnd()
        for (r in (cursorRow + 1) until rows) {
            for (c in 0 until cols) {
                grid[r][c] = TerminalCell()
            }
        }
    }

    fun setCursor(r: Int, c: Int) {
        cursorRow = r.coerceIn(0, rows - 1)
        cursorCol = c.coerceIn(0, cols - 1)
    }

    fun resize(newRows: Int, newCols: Int) {
        if (newRows == rows && newCols == cols) return
        val newGrid = Array(newRows) { r ->
            Array(newCols) { c ->
                if (r < rows && c < cols) grid[r][c] else TerminalCell()
            }
        }
        rows = newRows
        cols = newCols
        grid = newGrid
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, cols - 1)
    }

    fun rowText(r: Int): String = buildString {
        for (c in 0 until cols) append(grid[r][c].ch)
    }.trimEnd()

    companion object {
        private const val MAX_SCROLLBACK = 4000
    }
}
