package io.yonuxos.ui.tui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraKeysConfigTest {

    @Test
    fun defaultJsonRoundTripsTwoRowsWithSwipeUpAlts() {
        val json = ExtraKeysConfig.defaultJson()
        val rows = ExtraKeysConfig.parseJson(json)
        assertEquals(2, rows.size)
        assertEquals("ESC", rows[0][0].label)
        assertEquals("F1", rows[0][0].altLabel)
        assertEquals("\u001bOP", rows[0][0].altSeq)
        assertTrue(rows[0][1].isModifier)
        assertEquals("/", rows[1][0].label)
        assertEquals("\\", rows[1][0].altSeq)
    }

    @Test
    fun parsesCustomCompactAndObjectKeysAndFallsBackOnBadJson() {
        val custom = """
            {
              "rows": [
                ["ESC", "CTRL", {"label": "/", "seq": "/", "altLabel": "?", "altSeq": "?"}]
              ]
            }
        """.trimIndent()
        val rows = ExtraKeysConfig.parseJson(custom)
        assertEquals(1, rows.size)
        assertEquals(3, rows[0].size)
        assertEquals("\u001b", rows[0][0].seq)
        assertTrue(rows[0][1].isModifier)
        assertEquals("?", rows[0][2].altSeq)

        val fallback = ExtraKeysConfig.parseJson("not valid json {{{")
        assertEquals(ExtraKeysConfig.DEFAULT_ROWS.size, fallback.size)
    }
}
