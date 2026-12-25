package io.yonuxos.ui.tui

import org.json.JSONArray
import org.json.JSONObject

data class ExtraKeySpec(
    val label: String,
    val seq: String,
    val altLabel: String? = null,
    val altSeq: String? = null,
    val isModifier: Boolean = false
)

/**
 * Pure-Kotlin JSON parser and default 2-row preset for Yonux Extra Keys (`~/.yonux/extra-keys.json`).
 * Supports vertical swipe-up (`altLabel` / `altSeq`) for alternate Vim/tmux/shell symbols.
 */
object ExtraKeysConfig {

    val DEFAULT_ROWS: List<List<ExtraKeySpec>> = listOf(
        listOf(
            ExtraKeySpec("ESC", "\u001b", altLabel = "F1", altSeq = "\u001bOP"),
            ExtraKeySpec("CTRL", "", isModifier = true),
            ExtraKeySpec("ALT", "", isModifier = true),
            ExtraKeySpec("TAB", "\t", altLabel = "S-TAB", altSeq = "\u001b[Z"),
            ExtraKeySpec("HOME", "\u001b[H", altLabel = "PGUP", altSeq = "\u001b[5~"),
            ExtraKeySpec("↑", "\u001b[A", altLabel = "F2", altSeq = "\u001bOQ"),
            ExtraKeySpec("END", "\u001b[F", altLabel = "PGDN", altSeq = "\u001b[6~")
        ),
        listOf(
            ExtraKeySpec("/", "/", altLabel = "\\", altSeq = "\\"),
            ExtraKeySpec("-", "-", altLabel = "_", altSeq = "_"),
            ExtraKeySpec("|", "|", altLabel = "&", altSeq = "&"),
            ExtraKeySpec("~", "~", altLabel = "`", altSeq = "`"),
            ExtraKeySpec("←", "\u001b[D", altLabel = "{", altSeq = "{"),
            ExtraKeySpec("↓", "\u001b[B", altLabel = "}", altSeq = "}"),
            ExtraKeySpec("→", "\u001b[C", altLabel = "$", altSeq = "$")
        )
    )

    fun parseJson(raw: String): List<List<ExtraKeySpec>> {
        return runCatching {
            val root = JSONObject(raw)
            val rowsJson = root.getJSONArray("rows")
            val parsedRows = mutableListOf<List<ExtraKeySpec>>()
            for (r in 0 until rowsJson.length()) {
                val rowArr = rowsJson.getJSONArray(r)
                val keys = mutableListOf<ExtraKeySpec>()
                for (k in 0 until rowArr.length()) {
                    val item = rowArr.get(k)
                    if (item is String) {
                        keys.add(resolveNamedKey(item))
                    } else if (item is JSONObject) {
                        val label = item.optString("label")
                        if (label.isEmpty()) continue
                        val isMod = label.equals("CTRL", true) || label.equals("ALT", true)
                        val seq = if (item.has("seq")) item.optString("seq") else resolveNamedKey(label).seq
                        val altLabel = item.optString("altLabel").ifEmpty { null }
                        val altSeq = if (item.has("altSeq")) item.optString("altSeq") else altLabel?.let { resolveNamedKey(it).seq }
                        keys.add(ExtraKeySpec(label, seq, altLabel, altSeq, isMod))
                    }
                }
                if (keys.isNotEmpty()) parsedRows.add(keys)
            }
            if (parsedRows.isEmpty()) DEFAULT_ROWS else parsedRows
        }.getOrElse { DEFAULT_ROWS }
    }

    fun defaultJson(): String {
        val rowsArr = JSONArray()
        DEFAULT_ROWS.forEach { row ->
            val rArr = JSONArray()
            row.forEach { key ->
                val obj = JSONObject()
                obj.put("label", key.label)
                if (!key.isModifier) obj.put("seq", key.seq)
                if (key.altLabel != null) obj.put("altLabel", key.altLabel)
                if (key.altSeq != null) obj.put("altSeq", key.altSeq)
                rArr.put(obj)
            }
            rowsArr.put(rArr)
        }
        return JSONObject().put("rows", rowsArr).toString(2) + "\n"
    }

    private fun resolveNamedKey(name: String): ExtraKeySpec {
        return when (name.uppercase()) {
            "ESC" -> ExtraKeySpec("ESC", "\u001b")
            "CTRL" -> ExtraKeySpec("CTRL", "", isModifier = true)
            "ALT" -> ExtraKeySpec("ALT", "", isModifier = true)
            "TAB" -> ExtraKeySpec("TAB", "\t")
            "HOME" -> ExtraKeySpec("HOME", "\u001b[H")
            "END" -> ExtraKeySpec("END", "\u001b[F")
            "PGUP" -> ExtraKeySpec("PGUP", "\u001b[5~")
            "PGDN" -> ExtraKeySpec("PGDN", "\u001b[6~")
            "UP", "↑" -> ExtraKeySpec("↑", "\u001b[A")
            "DOWN", "↓" -> ExtraKeySpec("↓", "\u001b[B")
            "LEFT", "←" -> ExtraKeySpec("←", "\u001b[D")
            "RIGHT", "→" -> ExtraKeySpec("→", "\u001b[C")
            else -> ExtraKeySpec(name, name)
        }
    }
}
