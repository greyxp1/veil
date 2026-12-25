package io.github.greyxp1.veil

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.Properties

const val PREFS = "veil"
const val KEY_HIDDEN = "hidden"
const val KEY_PINNED = "pinned"

// Emptied folders that wait for the trashed files in them to be restored or deleted.
const val KEY_EMPTIED = "emptied"

// When hidden folders lock again, in wall clock milliseconds. Veil keeps it 5 minutes past its last time in the foreground.
const val KEY_UNLOCK = "unlock"
const val UNLOCK_MS = 5 * 60_000L

const val KEY_SERVER = "server"
const val KEY_API_KEY = "key"
const val SEARCH_AUTHORITY = "io.github.greyxp1.veil.search"
const val ACTION_VEIL_PICK = "io.github.greyxp1.veil.action.PICK"
const val EXTRA_PICKED_IDS = "io.github.greyxp1.veil.extra.PICKED_IDS"
const val EXTRA_PICK_MULTI = "io.github.greyxp1.veil.extra.PICK_MULTI"
const val EXTRA_PICK_MAX = "io.github.greyxp1.veil.extra.PICK_MAX"

const val MEDIA = "media_type IN (1, 3) AND relative_path IS NOT NULL"

class Folder(val path: String) {
    var count = 0
    var cover: Media? = null
    var bucket: String? = null
    val name get() = path.trimEnd('/').substringAfterLast('/')
    val parent get() = path.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) it else "$it/" }
}

/** A MediaStore row, or a file another app opened in Veil when [id] is negative. */
data class Media(
    val id: Long,
    val path: String,
    val name: String,
    val bucket: String?,
    val date: Long,
    val mime: String,
    private val external: Uri? = null,
    val modified: Long = 0,
) {
    /** Tells the pictures of a file before and after an edit apart. */
    val version get() = id to modified
    val video get() = mime.startsWith("video/")
    val uri: Uri
        get() = external ?: ContentUris.withAppendedId(
            if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id,
        )
}

fun parsePaths(value: String?) = value.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }

fun String.isUnder(prefix: String) = startsWith(prefix, ignoreCase = true)

fun escapeLike(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

/** Vector makes these readable by the hook. Returns null when Veil isn't enabled in Vector. */
fun Context.moduleSettings(): SharedPreferences? = try {
    @Suppress("DEPRECATION")
    getSharedPreferences(PREFS, Context.MODE_WORLD_READABLE)
} catch (_: SecurityException) {
    null
}

fun Context.settings() = moduleSettings() ?: getSharedPreferences(PREFS, Context.MODE_PRIVATE)

/** Reads image and video rows newest first, all of them unless [limit] is set. */
fun queryMedia(
    resolver: ContentResolver,
    selection: String = MEDIA,
    args: Array<String>? = null,
    limit: Int = 0,
    trashedOnly: Boolean = false,
): List<Media> {
    val rows = ArrayList<Media>()
    val query = Bundle().apply {
        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "COALESCE(datetaken, date_modified * 1000) DESC, _id DESC")
        if (trashedOnly) {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
        }
        if (limit > 0) {
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
    }
    resolver.query(
        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
        arrayOf("_id", "relative_path", "_display_name", "bucket_id", "datetaken", "date_modified", "mime_type"),
        query,
        null,
    )?.use { c ->
        while (c.moveToNext()) {
            val date = if (c.isNull(4)) c.getLong(5) * 1000 else c.getLong(4)
            rows += Media(c.getLong(0), c.getString(1), c.getString(2).orEmpty(), c.getString(3), date, c.getString(6).orEmpty(), modified = c.getLong(5))
        }
    }
    return rows
}

/** Every folder that holds media directly or in subfolders, keyed by lowercase path, with recursive counts. */
fun buildFolders(rows: List<Media>): MutableMap<String, Folder> {
    val folders = LinkedHashMap<String, Folder>()
    for (row in rows) {
        var end = row.path.indexOf('/')
        while (end >= 0) {
            val path = row.path.substring(0, end + 1)
            val folder = folders.getOrPut(path.lowercase()) { Folder(path) }
            if (folder.count++ == 0) folder.cover = row
            if (end == row.path.length - 1) folder.bucket = row.bucket
            end = row.path.indexOf('/', end + 1)
        }
    }
    return folders
}

/** Android's standard top-level folders, which exist empty on most phones and only get a tile once used. */
private val STANDARD = setOf(
    Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_PODCASTS, Environment.DIRECTORY_RINGTONES, Environment.DIRECTORY_ALARMS,
    Environment.DIRECTORY_NOTIFICATIONS, Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_DOWNLOADS,
    Environment.DIRECTORY_DCIM, Environment.DIRECTORY_DOCUMENTS, Environment.DIRECTORY_AUDIOBOOKS, Environment.DIRECTORY_RECORDINGS,
)

/**
 * Adds completely empty directories under [root], so new or emptied folders show up. Skips Android/, dot folders
 * and empty standard folders, and only checks entries that aren't already known as media files or folders.
 */
fun MutableMap<String, Folder>.addEmptyFolders(root: File, rows: List<Media>) {
    val files = rows.mapTo(HashSet()) { (it.path + it.name).lowercase() }
    val dirs = HashSet(keys)
    fun walk(dir: File, path: String) {
        val names = dir.list() ?: return
        if (names.isEmpty() && path.isNotEmpty() && path.trimEnd('/') !in STANDARD) getOrPut(path.lowercase()) { Folder(path) }
        for (name in names) {
            val child = "$path$name/"
            if (name.startsWith(".") || (path + name).lowercase() in files || child == "Android/") continue
            if (child.lowercase() in dirs || File(dir, name).isDirectory) walk(File(dir, name), child)
        }
    }
    walk(root, "")
}

/**
 * Removes the folder at [path] if it's empty, then its parents while they're empty too, except standard and app
 * folders. Returns whether only trashed files, which Android keeps in their folder, are left in the way.
 */
fun removeEmptyFolder(root: File, path: String): Boolean {
    var folder = Folder(path)
    while (folder.path.isNotEmpty() && folder.path.trimEnd('/') !in STANDARD && !folder.path.isUnder("Android/")) {
        val dir = File(root, folder.path)
        val names = dir.list()
        if (names == null && dir.exists()) return false
        if (!names.isNullOrEmpty()) return names.all { it.startsWith(".trashed-") }
        if (names != null && !dir.delete()) return false
        folder = Folder(folder.parent)
    }
    return false
}

fun List<Media>.byFile() = associateBy { (it.path + it.name).lowercase() }

/** Finds the row whose relative path is the longest suffix of a search server path. */
fun Map<String, Media>.match(serverPath: String): Media? {
    var slash = serverPath.indexOf('/')
    while (slash >= 0) {
        get(serverPath.substring(slash + 1).lowercase())?.let { return it }
        slash = serverPath.indexOf('/', slash + 1)
    }
    return null
}

/** Asks Veil's SearchProvider for the server paths of photo search matches. */
fun searchPaths(resolver: ContentResolver, text: String, signal: CancellationSignal? = null): List<String> {
    val uri = Uri.Builder().scheme("content").authority(SEARCH_AUTHORITY).appendQueryParameter("q", text).build()
    return resolver.query(uri, null, null, null, null, signal)?.use {
        buildList { while (it.moveToNext()) add(it.getString(0)) }
    }.orEmpty()
}

// Vector moves every SharedPreferences file of a module into its world-readable prefs folder,
// so the search server's URL and API key live in Veil's private files instead.
private fun Context.searchFile() = File(noBackupFilesDir, "search.properties")

fun Context.searchSettings() = Properties().apply { searchFile().takeIf { it.exists() }?.inputStream()?.use(::load) }

fun Context.saveSearchSetting(key: String, value: String) {
    val settings = searchSettings().apply { setProperty(key, value) }
    searchFile().outputStream().use { settings.store(it, null) }
}
