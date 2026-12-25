package io.yonuxos.shell2000

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import io.yonuxos.ipc.IShell2000Service

/**
 * Internal provider receiving the `IShell2000Service` Binder object from `TermShellBinderServer`.
 */
class Shell2000BinderProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == METHOD_SET_BINDER && extras != null) {
            val binder = extras.getBinder(KEY_BINDER)
            if (binder != null) {
                currentService = IShell2000Service.Stub.asInterface(binder)
                return Bundle().apply { putBoolean("ok", true) }
            }
        }
        return null
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "io.yonuxos.shell2000.binder"
        const val METHOD_SET_BINDER = "set_binder"
        const val KEY_BINDER = "binder"

        @Volatile
        var currentService: IShell2000Service? = null
    }
}
