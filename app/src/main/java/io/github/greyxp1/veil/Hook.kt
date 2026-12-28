package io.github.greyxp1.veil

import android.app.Activity
import android.app.AndroidAppHelper
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Process
import android.database.Cursor
import android.database.MatrixCursor
import android.database.MergeCursor
import android.database.sqlite.SQLiteQueryBuilder
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.CloudMediaProviderContract
import android.provider.MediaStore
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.Executors

private const val PKG = "com.google.android.providers.media.module"
private const val PHOTOPICKER_PKG = "com.google.android.photopicker"
private const val PICKER = "com.android.providers.media.photopicker"
private const val ACTION_USER_SELECT = "android.provider.action.USER_SELECT_IMAGES_FOR_APP"
private const val VEIL_PICK_REQ = 0x5645
private const val DEVICE_FOLDERS = "com.android.providers.media.MEDIA_CATEGORY_TYPE_DEVICE_FOLDERS"
private const val SUGGESTION_ALBUM = "com.android.providers.media.SEARCH_SUGGESTION_ALBUM"
private const val SET_PREFIX = "veil/"

/** Query classes that feed the main grid, its scrubber and the merged Videos album. */
private val GRID_QUERIES = setOf("MediaQuery", "MediaPageKeyQuery", "MediaPageKeyListQuery", "VideoMediaQuery")
    .map { "$PICKER.v2.model.$it" }.toSet()

private const val ROWS_TTL_MS = 15_000L
private const val SUGGESTION_LIMIT = 10

private fun log(msg: String, t: Throwable? = null) {
    XposedBridge.log("Veil: $msg")
    t?.let(XposedBridge::log)
}

/** Callbacks run in the host app, so any failure leaves the stock behaviour untouched. */
private inline fun guard(what: String, block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        log("$what failed", t)
    }
}

private class State(
    val rows: List<Media>,
    val folders: Map<String, Folder>,
    val hidden: List<String>,
    val pinned: List<Folder>,
) {
    fun isHidden(path: String) = hidden.any { path.isUnder(it) }

    val hiddenIds by lazy { rows.filter { isHidden(it.path) }.mapTo(HashSet()) { it.id } }

    /** Device folder ids of hidden folders, which the picker lists only while Veil is unlocked. */
    val hiddenSets by lazy { folders.values.filter { it.bucket != null && isHidden(it.path) }.mapTo(HashSet()) { "$DEVICE_FOLDERS:${it.bucket}" } }

    /** WHERE clause per table name, built once per state. */
    val hideClauses = HashMap<String, String?>()

    fun hideClause(column: String) = synchronized(hideClauses) {
        hideClauses.getOrPut(column) {
            if (hiddenIds.isEmpty()) null
            else hiddenIds.joinToString(",", "($column IS NULL OR $column NOT IN (", "))") { "'$it'" }
        }
    }

    val ids by lazy { rows.mapTo(HashSet()) { it.id } }

    fun folder(path: String) = folders[path.lowercase()]
}

private object Store {
    private val prefs = XSharedPreferences("io.github.greyxp1.veil", PREFS)
    private val executor = Executors.newSingleThreadExecutor()
    private var rows: List<Media>? = null
    private var rowsAt = 0L
    private var refreshing = false
    private var state: State? = null
    private var screenOff = 0L

    /** Remembers screen-offs, which lock hidden folders even when Veil's process isn't running to lock them. */
    fun watch(app: Application) {
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = synchronized(this@Store) { screenOff = System.currentTimeMillis() }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
    }

    /** Hidden folders are locked unless Veil's unlock is unexpired and was written after the last screen-off. */
    @Synchronized
    fun locked(): Boolean {
        if (prefs.hasFileChanged()) {
            prefs.reload()
            state = null
        }
        val until = prefs.getLong(KEY_UNLOCK, 0)
        return until <= System.currentTimeMillis() || until - UNLOCK_MS <= screenOff
    }

    /** Returns current folders and settings, rescanning MediaStore in the background once they get stale. */
    @Synchronized
    fun get(): State {
        var dirty = false
        if (prefs.hasFileChanged()) {
            prefs.reload()
            dirty = true
        }
        val now = SystemClock.elapsedRealtime()
        if (rows == null) {
            rows = scan()
            rowsAt = now
            dirty = true
        } else if (now - rowsAt > ROWS_TTL_MS && !refreshing) {
            refreshing = true
            executor.execute {
                val fresh = runCatching { scan() }.onFailure { log("scan failed", it) }.getOrNull()
                synchronized(this) {
                    refreshing = false
                    rowsAt = SystemClock.elapsedRealtime()
                    if (fresh != null) {
                        rows = fresh
                        state = null
                    }
                }
            }
        }
        if (dirty) state = null
        return state ?: build(rows!!).also { state = it }
    }

    private fun build(rows: List<Media>): State {
        val folders = buildFolders(rows)
        val pinned = parsePaths(prefs.getString(KEY_PINNED, null)).mapNotNull { folders[it.lowercase()] }
        return State(rows, folders, parsePaths(prefs.getString(KEY_HIDDEN, null)), pinned)
    }

    private fun scan(): List<Media> {
        val token = Binder.clearCallingIdentity()
        try {
            return queryMedia(AndroidAppHelper.currentApplication().contentResolver)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }
}

class Hook : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == "com.google.android.GoogleCamera") {
            guard("camera review") { hookCamera(lpparam.classLoader) }
            return
        }
        if (lpparam.packageName == PHOTOPICKER_PKG) {
            guard("photopicker handoff") { hookPhotopicker(lpparam.classLoader) }
            return
        }
        if (lpparam.packageName != PKG || lpparam.processName != PKG) return
        val cl = lpparam.classLoader
        guard("hiding hook") { hookHiding(cl) }
        guard("pin hooks") { hookPins(cl) }
        guard("search hooks") { hookSearch(cl) }
        guard("screen watch") {
            XposedHelpers.findAndHookMethod(Application::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("screen watch") { Store.watch(param.thisObject as Application) }
            })
        }
    }

    // Pixel Camera 11.3 checks for Google Photos before it even builds the review intent.
    private fun hookCamera(cl: ClassLoader) {
        XposedHelpers.findAndHookMethod("mbw", cl, "b", "j\$.util.Optional", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) = guard("camera review") {
                val launcher = param.thisObject
                val secure = XposedHelpers.getObjectField(launcher, "b")
                if (XposedHelpers.callMethod(secure, "a") as Boolean) return@guard
                val provider = XposedHelpers.getObjectField(launcher, "c")
                val filmstrip = XposedHelpers.callMethod(provider, "a") as Iterable<*>
                val first = filmstrip.firstOrNull() ?: return@guard
                val item = XposedHelpers.callMethod(first, "a")
                val uri = XposedHelpers.callMethod(item, "c") as Uri
                if (uri.authority != MediaStore.AUTHORITY) return@guard
                val activity = XposedHelpers.getObjectField(launcher, "h") as Activity
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, uri)
                        .setClassName("io.github.greyxp1.veil", "io.github.greyxp1.veil.MainActivity")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
                param.result = null
            }
        })
    }

    /** Hands off system Photo Picker launches to Veil, then returns standard picker URIs or MediaGrants. */
    private fun hookPhotopicker(cl: ClassLoader) {
        val mainActivity = XposedHelpers.findClass("com.android.photopicker.MainActivity", cl)
        XposedHelpers.findAndHookMethod(
            mainActivity, "onCreate", Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("photopicker onCreate") {
                    if (param.args[0] != null) return@guard
                    val activity = param.thisObject as Activity
                    val incoming = activity.intent ?: return@guard
                    val action = incoming.action ?: return@guard
                    if (action != MediaStore.ACTION_PICK_IMAGES && action != ACTION_USER_SELECT && action != Intent.ACTION_GET_CONTENT) {
                        return@guard
                    }
                    if (action == Intent.ACTION_GET_CONTENT) {
                        val types = buildList {
                            incoming.type?.let { add(it) }
                            incoming.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.let { addAll(it) }
                        }
                        if (types.isNotEmpty() && types.any { !it.startsWith("image/") && !it.startsWith("video/") && it != "*/*" }) {
                            return@guard
                        }
                    }
                    val extraMax = incoming.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, -1)
                    val multi = when (action) {
                        ACTION_USER_SELECT -> true
                        MediaStore.ACTION_PICK_IMAGES -> extraMax > 1 || incoming.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                        else -> incoming.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                    }
                    val veilIntent = Intent(ACTION_VEIL_PICK)
                        .setClassName("io.github.greyxp1.veil", "io.github.greyxp1.veil.MainActivity")
                        .putExtra(EXTRA_PICK_MULTI, multi)
                    if (extraMax > 0) veilIntent.putExtra(EXTRA_PICK_MAX, extraMax)
                    incoming.type?.let { veilIntent.type = it }
                    incoming.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.let {
                        veilIntent.putExtra(Intent.EXTRA_MIME_TYPES, it)
                    }
                    activity.startActivityForResult(veilIntent, VEIL_PICK_REQ)
                    @Suppress("DEPRECATION")
                    runCatching { activity.overridePendingTransition(0, 0) }
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            mainActivity, "onActivityResult",
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = guard("photopicker onActivityResult") {
                    if (param.args[0] as Int != VEIL_PICK_REQ) return@guard
                    param.result = null
                    val activity = param.thisObject as Activity
                    val resultCode = param.args[1] as Int
                    val data = param.args[2] as? Intent
                    val ids = data?.getLongArrayExtra(EXTRA_PICKED_IDS)
                    if (resultCode != Activity.RESULT_OK || ids == null || ids.isEmpty()) {
                        activity.setResult(Activity.RESULT_CANCELED)
                        activity.finish()
                        return@guard
                    }
                    val incoming = activity.intent
                    val action = incoming?.action
                    val userId = runCatching {
                        XposedHelpers.callMethod(Process.myUserHandle(), "getIdentifier") as Int
                    }.getOrDefault(0)
                    val segment = if (action == Intent.ACTION_GET_CONTENT) "picker_get_content" else "picker"
                    val uris = ids.map { id ->
                        Uri.parse("content://media/$segment/$userId/$PICKER/media/$id")
                    }
                    if (action == ACTION_USER_SELECT) {
                        val uid = incoming.getIntExtra(Intent.EXTRA_UID, -1)
                        if (uid >= 0) {
                            XposedHelpers.callStaticMethod(
                                MediaStore::class.java, "grantMediaReadForPackage", activity, uid, uris,
                            )
                            activity.setResult(Activity.RESULT_OK)
                        } else {
                            log("USER_SELECT_IMAGES_FOR_APP missing EXTRA_UID")
                            activity.setResult(Activity.RESULT_CANCELED)
                        }
                        activity.finish()
                        return@guard
                    }
                    val multi = (incoming?.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 1) ?: 1) > 1 ||
                        incoming?.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) == true
                    val result = Intent().apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (uris.size == 1 && !multi) {
                            this.data = uris[0]
                        } else {
                            val clip = ClipData.newUri(activity.contentResolver, "Selected media", uris[0])
                            for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                            this.clipData = clip
                        }
                    }
                    activity.setResult(Activity.RESULT_OK, result)
                    activity.finish()
                }
            },
        )
    }

    /** Drops hidden folders from the grid by appending a local_id filter to its picker.db queries. */
    private fun hookHiding(cl: ClassLoader) {
        val projection = XposedHelpers.findClass("$PICKER.v2.sqlite.MediaProjection", cl)
        XposedHelpers.findAndHookMethod(
            "$PICKER.v2.model.MediaQuery", cl, "addWhereClause",
            "$PICKER.v2.sqlite.SelectSQLiteQueryBuilder", "$PICKER.v2.sqlite.PickerSQLConstants\$Table",
            String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("hiding") {
                    if (param.thisObject.javaClass.name !in GRID_QUERIES || param.throwable != null) return@guard
                    val column = XposedHelpers.callStaticMethod(projection, "prependTableName", param.args[1], "local_id") as String
                    val clause = Store.get().hideClause(column) ?: return@guard
                    XposedHelpers.callMethod(param.args[0], "appendWhereStandalone", clause)
                }
            },
        )
    }

    /** Puts pinned folders first in Device folders and resolves their synthetic media set ids. */
    private fun hookPins(cl: ClassLoader) {
        val facade = "$PICKER.data.ExternalDbFacade"
        XposedHelpers.findAndHookMethod(
            facade, cl, "queryMediaSets",
            String::class.java, Array<String>::class.java, Int::class.javaPrimitiveType, String::class.java,
            "com.android.providers.media.ConfigStore",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("pinning") {
                    if (param.args[0] != DEVICE_FOLDERS) return@guard
                    val original = param.result as? Cursor ?: return@guard
                    val state = Store.get()
                    val locked = Store.locked()
                    val firstPage = param.args[3] == null
                    val visiblePinned = state.pinned.filter { !locked || !state.isHidden(it.path) }
                    val prepend = if (firstPage) visiblePinned else emptyList()
                    val drop = (if (locked) state.hiddenSets else emptySet()) +
                        visiblePinned.mapNotNull { f -> f.bucket?.let { "$DEVICE_FOLDERS:$it" } }
                    if (prepend.isEmpty() && drop.isEmpty()) return@guard
                    param.result = withPinned(original, prepend, drop)
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            facade, cl, "appendWhereForMediaSets",
            SQLiteQueryBuilder::class.java, String::class.java, Array<String>::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = guard("pinned folder query") {
                    val path = (param.args[1] as? String)?.substringAfter(':')?.takeIf { it.startsWith(SET_PREFIX) }
                        ?.removePrefix(SET_PREFIX) ?: return@guard
                    @Suppress("UNCHECKED_CAST")
                    val args = XposedBridge.invokeOriginalMethod(param.method, null, arrayOf(param.args[0], null, param.args[2]))
                        as MutableList<String>
                    (param.args[0] as SQLiteQueryBuilder).appendWhereStandalone("relative_path LIKE ? ESCAPE '\\'")
                    args += escapeLike(path) + "%"
                    param.result = args
                }
            },
        )
    }

    private fun withPinned(original: Cursor, pinned: List<Folder>, drop: Set<String>): Cursor {
        val columns = original.columnNames
        val top = MatrixCursor(columns)
        for (folder in pinned) {
            top.addRow(columns.map {
                when (it) {
                    "id" -> "$DEVICE_FOLDERS:$SET_PREFIX${folder.path}"
                    "display_name" -> folder.name
                    "media_count" -> folder.count
                    "media_cover_id" -> folder.cover?.id?.toString()
                    "date_taken_millis" -> folder.cover?.date
                    else -> null
                }
            })
        }
        // Pinned folders replace their regular entry, and locked hidden folders lose theirs, keeping the original paging extras.
        val skip = pinned.mapNotNull { f -> f.bucket?.let { "$DEVICE_FOLDERS:$it" } }.toSet() + drop
        val rest = MatrixCursor(columns)
        val idIndex = original.getColumnIndex("id")
        original.use {
            while (it.moveToNext()) {
                if (idIndex >= 0 && it.getString(idIndex) in skip) continue
                rest.addRow(columns.indices.map { i -> value(it, i) })
            }
        }
        return MergeCursor(arrayOf(top, rest)).apply { extras = original.extras }
    }

    /** Adds folder suggestions to the local provider and answers searches for them. */
    private fun hookSearch(cl: ClassLoader) {
        val provider = XposedHelpers.findClass("$PICKER.PhotoPickerProvider", cl)
        // AOSP's default local search service reports no semantic search, which hides the search bar
        // entirely unless a cloud provider offers search.
        XposedHelpers.findAndHookMethod(
            provider, "onGetCapabilities",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("search capability") {
                    val caps = param.result as? CloudMediaProviderContract.Capabilities ?: return@guard
                    if (caps.isSearchEnabled) return@guard
                    param.result = CloudMediaProviderContract.Capabilities.Builder()
                        .setSearchEnabled(true)
                        .setMediaCategoriesEnabled(caps.isMediaCategoriesEnabled)
                        .build()
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            provider, "onQuerySearchSuggestions",
            String::class.java, Bundle::class.java, CancellationSignal::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("suggestions") {
                    val original = param.result as? Cursor ?: return@guard
                    val ours = suggestions(param.args[0] as String?)
                    if (ours.count > 0) param.result = MergeCursor(arrayOf(ours, original))
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            "android.provider.CloudMediaProvider", cl, "onSearchMedia",
            String::class.java, String::class.java, Bundle::class.java, CancellationSignal::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = guard("folder search") {
                    if (!provider.isInstance(param.thisObject)) return@guard
                    val path = (param.args[0] as? String)?.takeIf { it.startsWith(SET_PREFIX) }?.removePrefix(SET_PREFIX) ?: return@guard
                    val state = Store.get()
                    val ids = if (Store.locked() && state.isHidden(path)) emptyList() else state.rows.filter { it.path.isUnder(path) }.map { it.id }
                    param.result = searchResults(ids)
                }
            },
        )
        // Typed text and text suggestions reach this overload.
        XposedHelpers.findAndHookMethod(
            provider, "onSearchMedia",
            String::class.java, Bundle::class.java, CancellationSignal::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = guard("text search") {
                    val original = param.result as? Cursor ?: return@guard
                    val state = Store.get()
                    val ids = LinkedHashSet<Long>()
                    // Veil returns a single page. The picker always sends a page token, which is null on the first page.
                    if ((param.args[1] as Bundle?)?.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN) == null) {
                        photoSearch(param.args[0] as String, param.args[2] as CancellationSignal?).filterTo(ids) { it in state.ids }
                    }
                    original.use {
                        val idIndex = it.getColumnIndexOrThrow("id")
                        while (it.moveToNext()) ids += it.getLong(idIndex)
                    }
                    ids -= state.hiddenIds
                    param.result = searchResults(ids).apply { extras = original.extras }
                }
            },
        )
    }

    private fun searchResults(ids: Collection<Long>) = MatrixCursor(arrayOf("id", "media_store_uri")).apply {
        for (id in ids) addRow(arrayOf(id.toString(), MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL, id).toString()))
    }

    private fun photoSearch(text: String, signal: CancellationSignal?): List<Long> = try {
        searchPhotos(AndroidAppHelper.currentApplication().contentResolver, text, signal)
    } catch (t: Throwable) {
        log("Photo search failed", t)
        emptyList()
    }

    private fun suggestions(prefix: String?): Cursor {
        val state = Store.get()
        val query = prefix.orEmpty().trim()
        val locked = Store.locked()
        val matches = if (query.isEmpty()) {
            state.pinned.filter { !locked || !state.isHidden(it.path) }
        } else {
            state.folders.values
                .filter { it.name.contains(query, ignoreCase = true) && (!locked || !state.isHidden(it.path)) }
                .sortedWith(
                    compareByDescending<Folder> { it in state.pinned }
                        .thenByDescending { it.name.startsWith(query, ignoreCase = true) }
                        .thenByDescending { it.count },
                )
        }
        val cursor = MatrixCursor(arrayOf("media_set_id", "display_text", "type", "media_cover_id"))
        for (folder in matches.take(SUGGESTION_LIMIT)) {
            cursor.addRow(arrayOf(SET_PREFIX + folder.path, folder.name, SUGGESTION_ALBUM, folder.cover?.id?.toString()))
        }
        return cursor
    }
}

private fun value(c: Cursor, i: Int): Any? = when (c.getType(i)) {
    Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
    Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
    Cursor.FIELD_TYPE_STRING -> c.getString(i)
    Cursor.FIELD_TYPE_BLOB -> c.getBlob(i)
    else -> null
}
