package io.yonuxos.ui.tui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class TerminalEmulatorTest {

    @Test
    fun parsesTruecolorUndercurlAndText() {
        val emu = TerminalEmulator(rows = 10, cols = 40)
        // 24-bit fg (#00E5A3), undercurl (4:3), text "Yonux"
        emu.feed("\u001b[38;2;0;229;163;4:3mYonux\u001b[0m")
        assertEquals("Yonux", emu.buffer.rowText(0))
        val cell = emu.buffer.getCell(0, 0)
        assertEquals(0xFF00E5A3.toInt(), cell.style.fgArgb)
        assertTrue(cell.style.undercurl)
        assertFalse(emu.style.undercurl)
    }

    @Test
    fun decodesOsc52ClipboardAndTitle() {
        var title = ""
        var clip = ""
        val emu = TerminalEmulator(
            onTitleChanged = { title = it },
            onOsc52Clipboard = { clip = it }
        )
        val b64 = Base64.getEncoder().encodeToString("hello-yonux".toByteArray())
        emu.feed("\u001b]2;Yonux Shell\u0007")
        emu.feed("\u001b]52;c;$b64\u0007")
        assertEquals("Yonux Shell", title)
        assertEquals("hello-yonux", clip)
    }

    @Test
    fun encodesSgr1006MouseAndBracketedPaste() {
        val emu = TerminalEmulator()
        emu.feed("\u001b[?1006h\u001b[?2004h")
        assertTrue(emu.sgrMouse1006Enabled)
        assertTrue(emu.bracketedPasteEnabled)
        assertEquals("\u001b[<0;12;5M", emu.encodeSgrMouse(0, 12, 5, true))
        assertEquals("\u001b[<0;12;5m", emu.encodeSgrMouse(0, 12, 5, false))
        assertEquals("\u001b[200~ls -la\u001b[201~", emu.wrapBracketedPaste("ls -la"))
    }
}
