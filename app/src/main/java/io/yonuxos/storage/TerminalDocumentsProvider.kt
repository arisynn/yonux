package io.yonuxos.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import io.yonuxos.R
import java.io.File
import java.io.FileNotFoundException

/**
 * Exposes Yonux `$HOME` and `$PREFIX` in Android's Files app (SAF) without root.
 */
class TerminalDocumentsProvider : DocumentsProvider() {

    private val defaultRootCols = arrayOf(
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_MIME_TYPES,
        Root.COLUMN_FLAGS,
        Root.COLUMN_ICON,
        Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY,
        Root.COLUMN_DOCUMENT_ID
    )

    private val defaultDocCols = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE
    )

    private fun rootBase(): File = context!!.filesDir

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val ctx = context!!
        val cursor = MatrixCursor(projection ?: defaultRootCols)
        cursor.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_MIME_TYPES, "*/*")
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(Root.COLUMN_TITLE, ctx.getString(R.string.doc_root_title))
            add(Root.COLUMN_SUMMARY, ctx.getString(R.string.doc_root_summary))
            add(Root.COLUMN_DOCUMENT_ID, rootBase().absolutePath)
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: defaultDocCols)
        includeFile(cursor, resolveSafeFile(documentId))
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cursor = MatrixCursor(projection ?: defaultDocCols)
        val dir = resolveSafeFile(parentDocumentId)
        dir.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { includeFile(cursor, it) }
        return cursor
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val file = resolveSafeFile(documentId)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = resolveSafeFile(parentDocumentId)
        val target = File(parent, displayName)
        if (!target.canonicalPath.startsWith(rootBase().canonicalPath)) {
            throw SecurityException("Path escapes Yonux sandbox")
        }
        if (mimeType == Document.MIME_TYPE_DIR) {
            target.mkdirs()
        } else {
            target.parentFile?.mkdirs()
            target.createNewFile()
        }
        return target.absolutePath
    }

    override fun deleteDocument(documentId: String) {
        val file = resolveSafeFile(documentId)
        if (file == rootBase()) throw SecurityException("Cannot delete Yonux root")
        file.deleteRecursively()
    }

    private fun resolveSafeFile(docId: String): File {
        val base = rootBase().canonicalFile
        val target = File(docId).canonicalFile
        if (target != base && !target.path.startsWith(base.path + File.separator)) {
            throw FileNotFoundException("Document outside Yonux filesDir: $docId")
        }
        return target
    }

    private fun includeFile(cursor: MatrixCursor, file: File) {
        val mime = if (file.isDirectory) {
            Document.MIME_TYPE_DIR
        } else {
            val ext = file.extension.lowercase()
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        var flags = Document.FLAG_SUPPORTS_DELETE
        if (file.isDirectory) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        if (file.canWrite() && file.isFile) flags = flags or Document.FLAG_SUPPORTS_WRITE

        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, file.absolutePath)
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_DISPLAY_NAME, if (file == rootBase()) "Yonux" else file.name)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, if (file.isFile) file.length() else 0L)
        }
    }

    companion object {
        const val ROOT_ID = "yonux_files"
    }
}
