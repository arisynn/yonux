package io.yonuxos.storage

import android.content.Context
import io.yonuxos.runtime.PackManagerBridge
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupSnapshotManager(private val context: Context) {
    fun listBackups(): List<File> {
        val dir = File(context.filesDir, "backups")
        if (!dir.exists()) return emptyList()
        return dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    fun snapshotMetadata(): File {
        val dir = File(context.filesDir, "backups").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(dir, "yonux_snapshot_$stamp.txt")
        val home = PackManagerBridge.homeDir(context)
        val count = home.walkTopDown().count { it.isFile }
        out.writeText("Yonux snapshot $stamp\nhome_files=$count\n")
        return out
    }
}
