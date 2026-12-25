package io.github.greyxp1.veil

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TIMEOUT_MS = 5_000
private const val OCR_LIMIT = 100
private const val SMART_LIMIT = 50

/**
 * Runs OCR and smart searches on a server with Immich's search API for the hook, since MediaProvider has no network access.
 * Returns the server paths of matching assets from external libraries, OCR matches first.
 */
class SearchProvider : ContentProvider() {
    private val executor = Executors.newCachedThreadPool()

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sortOrder: String?): Cursor {
        val cursor = MatrixCursor(arrayOf("path"))
        val text = uri.getQueryParameter("q")?.trim().orEmpty()
        val settings = context!!.searchSettings()
        val server = settings.getProperty(KEY_SERVER)?.trim()?.trimEnd('/').orEmpty()
        val key = settings.getProperty(KEY_API_KEY)?.trim().orEmpty()
        if (text.isEmpty() || server.isEmpty() || key.isEmpty()) return cursor

        val searches = listOf(
            "metadata" to JSONObject().put("size", OCR_LIMIT).put("filter", phoneFilter().put("ocr", JSONObject().put("matches", text))),
            "smart" to JSONObject().put("size", SMART_LIMIT).put("query", text).put("filter", phoneFilter()),
        ).map { (endpoint, body) -> executor.submit<List<String>> { post("$server/api/search/$endpoint", key, body) } }
        // One deadline for both requests, which also bounds DNS lookups that ignore the socket timeouts.
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val paths = LinkedHashSet<String>()
        for (search in searches) {
            try {
                paths += search.get(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                search.cancel(true)
                Log.w("Veil", "Photo search failed: $e")
            }
        }
        paths.forEach { cursor.addRow(arrayOf(it)) }
        return cursor
    }

    /** Only external libraries mirror files that exist on the phone. */
    private fun phoneFilter() = JSONObject().put("libraryId", JSONObject().put("ne", JSONObject.NULL))

    private fun post(url: String, key: String, body: JSONObject): List<String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("x-api-key", key)
            connection.setRequestProperty("content-type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val items = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                .getJSONObject("assets").getJSONArray("items")
            return List(items.length()) { items.getJSONObject(it).getString("originalPath") }
        } finally {
            connection.disconnect()
        }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
}
