package io.yonuxos.ui.tui

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class TerminalEmulatorTest {

    private class FakeOutput : TerminalOutput() {
        val written = StringBuilder()
        var lastTitle: String? = null
        var lastClipboard: String? = null

        override fun write(data: ByteArray, offset: Int, count: Int) {
            written.append(String(data, offset, count, StandardCharsets.UTF_8))
        }

        override fun titleChanged(oldTitle: String?, newTitle: String?) {
            lastTitle = newTitle
        }

        override fun onCopyTextToClipboard(text: String?) {
            lastClipboard = text
        }

        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }

    private val dummyClient = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {}
        override fun onTitleChanged(changedSession: TerminalSession) {}
        override fun onSessionFinished(finishedSession: TerminalSession) {}
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
        override fun onPasteTextFromClipboard(session: TerminalSession?) {}
        override fun onBell(session: TerminalSession) {}
        override fun onColorsChanged(session: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}
        override fun getTerminalCursorStyle(): Int = 0
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
        override fun hasLogLevelDebug(): Boolean = false
        override fun hasLogLevelVerbose(): Boolean = false
    }

    private fun feed(emu: TerminalEmulator, s: String) {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        emu.append(bytes, bytes.size)
    }

    @Test
    fun wrapsMultilinePasteWhenBracketedPasteModeEnabled() {
        val out = FakeOutput()
        val emu = TerminalEmulator(out, 80, 24, 10, 20, 200, dummyClient)

        // Enable DECSET 2004 (Bracketed Paste Mode), as used by TUI apps like agy/nvim/bash
        feed(emu, "\u001b[?2004h")
        emu.paste("line1\nline2\nline3")

        assertEquals("\u001b[200~line1\rline2\rline3\u001b[201~", out.written.toString())
    }

    @Test
    fun plainPasteWithoutBracketedModeConvertsNewlinesAndStripsEsc() {
        val out = FakeOutput()
        val emu = TerminalEmulator(out, 80, 24, 10, 20, 200, dummyClient)

        emu.paste("echo hi\u001b\necho bye")

        assertEquals("echo hi\recho bye", out.written.toString())
    }

    @Test
    fun decodesTitleAndTranscriptText() {
        val out = FakeOutput()
        val emu = TerminalEmulator(out, 80, 24, 10, 20, 200, dummyClient)

        feed(emu, "\u001b[38;2;0;229;163mYonux v0.2.2 https://yonux.dev\u001b[0m")
        feed(emu, "\u001b]2;Yonux Shell\u0007")

        assertEquals("Yonux Shell", out.lastTitle)
        assertEquals("Yonux Shell", emu.title)
        assertTrue(emu.screen.transcriptText.contains("Yonux v0.2.2 https://yonux.dev"))
    }
}
