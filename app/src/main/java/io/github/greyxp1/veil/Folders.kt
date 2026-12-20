package io.github.greyxp1.veil

import android.content.ContentResolver
import android.content.Context
import android.provider.MediaStore
import java.io.File
import java.util.Properties

const val PREFS = "veil"
const val KEY_HIDDEN = "hidden"
const val KEY_PINNED = "pinned"

const val KEY_SERVER = "server"
const val KEY_API_KEY = "key"
const val SEARCH_AUTHORITY = "io.github.greyxp1.veil.search"

class Folder(val path: String) {
    var count = 0
    var cover = 0L
    var date = 0L
    var bucket: String? = null
    val name get() = path.trimEnd('/').substringAfterLast('/')
}

class Media(val id: Long, val path: String, val name: String, val bucket: String?, val date: Long)

fun parsePaths(value: String?) = value.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }

fun String.isUnder(prefix: String) = startsWith(prefix, ignoreCase = true)

/** Reads every image and video row, newest first. */
fun queryMedia(resolver: ContentResolver): List<Media> {
    val rows = ArrayList<Media>()
    resolver.query(
        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
        arrayOf("_id", "relative_path", "_display_name", "bucket_id", "datetaken", "date_modified"),
        "media_type IN (1, 3) AND relative_path IS NOT NULL",
        null,
        "datetaken DESC, _id DESC",
    )?.use { c ->
        while (c.moveToNext()) {
            val date = if (c.isNull(4)) c.getLong(5) * 1000 else c.getLong(4)
            rows += Media(c.getLong(0), c.getString(1), c.getString(2).orEmpty(), c.getString(3), date)
        }
    }
    return rows
}

/** Every folder that holds media directly or in subfolders, keyed by lowercase path, with recursive counts. */
fun buildFolders(rows: List<Media>): Map<String, Folder> {
    val folders = LinkedHashMap<String, Folder>()
    for (row in rows) {
        var end = row.path.indexOf('/')
        while (end >= 0) {
            val path = row.path.substring(0, end + 1)
            val folder = folders.getOrPut(path.lowercase()) { Folder(path) }
            if (folder.count++ == 0) {
                folder.cover = row.id
                folder.date = row.date
            }
            if (end == row.path.length - 1) folder.bucket = row.bucket
            end = row.path.indexOf('/', end + 1)
        }
    }
    return folders
}

// Vector moves every SharedPreferences file of a module into its world-readable prefs folder,
// so the Immich URL and API key live in Veil's private files instead.
private fun Context.immichFile() = File(noBackupFilesDir, "immich.properties")

fun Context.immich() = Properties().apply { immichFile().takeIf { it.exists() }?.inputStream()?.use(::load) }

fun Context.saveImmich(key: String, value: String) {
    val settings = immich().apply { setProperty(key, value) }
    immichFile().outputStream().use { settings.store(it, null) }
}
