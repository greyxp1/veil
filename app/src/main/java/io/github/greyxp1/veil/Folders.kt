package io.github.greyxp1.veil

import android.content.ContentResolver
import android.provider.MediaStore

const val PREFS = "veil"
const val KEY_HIDDEN = "hidden"
const val KEY_PINNED = "pinned"

class Folder(val path: String) {
    var count = 0
    var cover = 0L
    var date = 0L
    var bucket: String? = null
    val name get() = path.trimEnd('/').substringAfterLast('/')
}

class Media(val id: Long, val path: String, val bucket: String?, val date: Long)

fun parsePaths(value: String?) = value.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }

fun String.isUnder(prefix: String) = startsWith(prefix, ignoreCase = true)

/** Reads every image and video row, newest first. */
fun queryMedia(resolver: ContentResolver): List<Media> {
    val rows = ArrayList<Media>()
    resolver.query(
        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
        arrayOf("_id", "relative_path", "bucket_id", "datetaken", "date_modified"),
        "media_type IN (1, 3) AND relative_path IS NOT NULL",
        null,
        "datetaken DESC, _id DESC",
    )?.use { c ->
        while (c.moveToNext()) {
            val date = if (c.isNull(3)) c.getLong(4) * 1000 else c.getLong(3)
            rows += Media(c.getLong(0), c.getString(1), c.getString(2), date)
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
