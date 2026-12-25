package io.yonuxos.x11

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

class ClipboardSync(private val context: Context) {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    fun readText(): String? {
        val clip = clipboard?.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    fun writeText(text: String) {
        val clip = ClipData.newPlainText("Yonux", text)
        clipboard?.setPrimaryClip(clip)
    }
}
