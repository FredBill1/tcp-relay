package dev.tcprelay.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/** Publishes a live snapshot from the private service process through Android IPC. */
class RelayStatusProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        require(method == STATUS_METHOD)
        return Bundle().apply { putString("json", RelayService.status()) }
    }

    override fun getType(uri: Uri): String? = null
    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ) = 0

    companion object {
        private const val STATUS_METHOD = "status"

        fun read(context: Context): String {
            val uri = Uri.parse("content://" + context.packageName + ".relay")
            return checkNotNull(context.contentResolver.call(uri, STATUS_METHOD, null, null)
                ?.getString("json")) { "无法读取监听状态" }
        }
    }
}
