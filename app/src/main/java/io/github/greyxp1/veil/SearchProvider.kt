package io.github.greyxp1.veil

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import kotlin.concurrent.thread

/** Searches photos for the hook, since their index is private to Veil. Returns the MediaStore IDs of matches. */
class SearchProvider : ContentProvider() {
    // Runs whenever Veil's process starts, which also brings the jobs back that a restart of the phone drops.
    override fun onCreate() = true.also { thread { IndexJob.schedule(context!!) } }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sortOrder: String?): Cursor {
        val cursor = MatrixCursor(arrayOf("_id"))
        val text = uri.getQueryParameter("q")?.trim().orEmpty()
        if (text.isNotEmpty()) PhotoIndex.get(context!!).search(text).forEach { cursor.addRow(arrayOf(it)) }
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
}
