package io.github.greyxp1.veil

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.KeyguardManager
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.database.ContentObserver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.Point
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.ActionMode
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SectionIndexer
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val PAGE = 120
private const val COLUMNS = 4

private const val SHARE = 1
private const val EDIT = 2
private const val MOVE = 3
private const val DELETE = 4
private const val SETTINGS = 5
private const val HIDE = 6
private const val PIN = 7
private const val UP = 8
private const val DOWN = 9
private const val SEARCH = 10
private const val NEW_FOLDER = 11
private const val SELECT_ALL = 13
private const val DELETE_FOLDER = 14
private const val MOVE_FOLDER = 15
private const val RENAME_FOLDER = 16
private const val UNDO = 17
private const val REDO = 18
private const val TRASH = 19
private const val RESTORE = 20
private const val EMPTY_TRASH = 21
private const val PICK_DONE = 22
private const val PICK_TOGGLE = 23
private const val VIDEO_SAVE = 24
private const val VIDEO_REPLACE = 25
private const val UNDO_EDIT = 26

/** Media rows matching a selection, loaded as a first page and then the rest, or the rows for fixed [ids] in their order. */
class Source(
    private val selection: String,
    val args: Array<String>? = null,
    private val ids: List<Long>? = null,
    val trashedOnly: Boolean = false,
    /** Whether a moved file still belongs here, before the next fetch confirms it. */
    val accepts: (Media) -> Boolean = { true },
) {
    val items = ArrayList<Media>()
    /** Whether [items] run newest first rather than in the order of [ids]. */
    val dated get() = ids == null
    var more = true
    var loading = false
    var generation = 0

    fun fetch(resolver: ContentResolver, limit: Int): List<Media> {
        if (ids == null) return queryMedia(resolver, selection, args, limit, trashedOnly)
        if (ids.isEmpty()) return emptyList()
        val order = ids.withIndex().associate { it.value to it.index }
        return queryMedia(resolver, "$selection AND _id IN (${ids.joinToString(",")})", args, trashedOnly = trashedOnly)
            .sortedBy { order[it.id] }
    }

    fun fetchAll(resolver: ContentResolver): List<Media> = fetch(resolver, 0)

    fun finished(page: List<Media>, limit: Int) {
        loading = false
        more = ids == null && limit > 0 && page.size == limit
    }
}

/**
 * A screen on the back stack. [parent] is where New folder creates folders, if the screen offers it, [folder] is the
 * open folder (if any, so it can be deleted from inside), and [hidden] screens close when hidden folders lock.
 */
private class Screen(
    val view: View,
    val title: CharSequence? = null,
    val parent: String? = null,
    val folder: Folder? = null,
    val hidden: Boolean = false,
)

/** Hidden folders stay unlocked while Veil is in the foreground and [until] afterwards, or until the screen turns off. */
private object Lock {
    var until = 0L
    var foreground = false
    var watching = false
    val activities = HashSet<MainActivity>()
    val open get() = until > 0 && (foreground || System.currentTimeMillis() < until)
}

/** Process-scoped serial executor for file mutations so activity restarts never abort moves mid-flight. */
private object Ops {
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger()
    val busy get() = pending.get() > 0

    fun run(task: () -> Unit) {
        pending.incrementAndGet()
        io.execute {
            try {
                task()
            } finally {
                pending.decrementAndGet()
            }
        }
    }
}

class MainActivity : Activity() {
    val io = Executors.newCachedThreadPool()

        // Keep at most 128 queued thumbnail tasks so fast scrolling never piles up stale work.
        private val queue = object : LinkedBlockingDeque<Runnable>() {
            override fun offer(e: Runnable): Boolean {
                while (size >= 128) pollLast()
                return offerFirst(e)
            }
        }
        private val thumbIo = ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS, queue)
    val thumbs = object : LruCache<Pair<Long, Long>, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: Pair<Long, Long>, value: Bitmap) = value.allocationByteCount
    }

    private val storage = Environment.getExternalStorageDirectory()
    private lateinit var prefs: SharedPreferences
    private var moduleEnabled = false
    private val hidden = ArrayList<String>()
    private val pinned = ArrayList<String>()
    private var rows: List<Media> = emptyList()
    private var folders: MutableMap<String, Folder> = LinkedHashMap()
    private var indexGeneration = 0
    private val versions by lazy { Versions(applicationContext) }

    /** The photo open in another app's editor. */
    private var editing: Media? = null
    private val hiddenEntry = Folder("")

    private val mainHandler = Handler(Looper.getMainLooper())
    private var resumed = false
    private val mediaRefresh = object : Runnable {
        override fun run() {
            // Files still being moved would jump back to their old place.
            if (Ops.busy) mainHandler.postDelayed(this, 250) else if (resumed && stack.isNotEmpty() && !viewing) reload()
        }
    }
    private val mediaObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!resumed || stack.isEmpty() || viewing) return
            mainHandler.removeCallbacks(mediaRefresh)
            mainHandler.postDelayed(mediaRefresh, 250)
        }
    }
    private val stack = ArrayList<Screen>()
    private var viewing = false
    private var picking = false
    private var pickMulti = false
    private var pickMax = Int.MAX_VALUE
    private var pickMediaFilter = MEDIA
    private val picked = LinkedHashMap<Long, Media>()
    private var asked = false

    private class UndoEntry(val label: String, val undo: () -> Unit, val redo: () -> Unit)
    private val undoStack = ArrayList<UndoEntry>()
    private val redoStack = ArrayList<UndoEntry>()

    private lateinit var holder: FrameLayout
    private lateinit var scrim: View
    private var bars = Insets.NONE
    val bottomInset get() = bars.bottom
    private var thumbSize = 0
    private val backCallback = OnBackInvokedCallback { back() }
    private var backRegistered = false

    private fun runIo(task: () -> Unit) {
        if (isDestroyed || io.isShutdown) return
        try {
            io.execute(task)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun activeGrid(view: View? = stack.lastOrNull()?.view): Grid? = when (view) {
        is Grid -> view
        is Home -> view.grid
        is SearchScreen -> view.grid
        else -> null
    }

    private fun grids(view: View) = (view as? Home)?.pages ?: listOfNotNull(activeGrid(view))

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = currentFocus?.windowToken ?: holder.windowToken ?: return
        imm.hideSoftInputFromWindow(token, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.requestFeature(android.view.Window.FEATURE_ACTION_BAR_OVERLAY)
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        actionBar!!.setBackgroundDrawable(ColorDrawable(0xE6000000.toInt()))
        thumbSize = min(resources.displayMetrics.widthPixels / COLUMNS, 256)
        val module = moduleSettings()
        moduleEnabled = module != null
        prefs = module ?: settings()
        hidden += parsePaths(prefs.getString(KEY_HIDDEN, null))
        pinned += parsePaths(prefs.getString(KEY_PINNED, null))
        Lock.activities += this
        if (!Lock.watching) {
            Lock.watching = true
            applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    Lock.until = 0
                    context.settings().edit().putLong(KEY_UNLOCK, 0).apply()
                    Lock.activities.toList().forEach { it.lock() }
                }
            }, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        }
        // A new process starts locked, so the picker locks with it.
        saveUnlock()

        holder = FrameLayout(this)
        scrim = View(this).apply { setBackgroundColor(Color.BLACK) }
        val root = FrameLayout(this).apply {
            addView(holder)
            addView(scrim, FrameLayout.LayoutParams(-1, 0))
            setOnApplyWindowInsetsListener { _, insets ->
                bars = insets.getInsets(WindowInsets.Type.systemBars())
                scrim.layoutParams.height = bars.top
                scrim.requestLayout()
                pad()
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)

        when (intent.action) {
            Intent.ACTION_VIEW -> {
                viewing = true
                openExternal(intent)
            }
            ACTION_VEIL_PICK, Intent.ACTION_GET_CONTENT, Intent.ACTION_PICK -> {
                picking = true
                val extraMax = intent.getIntExtra(EXTRA_PICK_MAX, -1)
                pickMax = if (extraMax > 0) extraMax else Int.MAX_VALUE
                pickMulti = intent.getBooleanExtra(EXTRA_PICK_MULTI, false) ||
                    intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) ||
                    extraMax > 1
                val types = buildList {
                    intent.type?.let { add(it) }
                    intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.let { addAll(it) }
                }
                val wantImg = types.isEmpty() || types.any { it.startsWith("image/") || it == "*/*" }
                val wantVid = types.isEmpty() || types.any { it.startsWith("video/") || it == "*/*" }
                pickMediaFilter = when {
                    wantImg && !wantVid -> "media_type = 1 AND relative_path IS NOT NULL"
                    wantVid && !wantImg -> "media_type = 3 AND relative_path IS NOT NULL"
                    else -> MEDIA
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (!Lock.open) lock()
        Lock.foreground = true
        extendUnlock()
        editing?.let(::finishEdit)
        if (viewing) return
        if (stack.isNotEmpty()) {
            reload()
            return
        }
        if (Environment.isExternalStorageManager()) {
            start()
        } else if (!asked) {
            asked = true
            requestAccess()
        } else {
            holder.removeAllViews()
            holder.addView(TextView(this).apply {
                text = "Veil needs all files access to manage photos."
                gravity = Gravity.CENTER
                setOnClickListener { requestAccess() }
            })
        }
    }

    private fun requestAccess() =
        startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null)))

    private fun start() {
        push(Screen(Home("All", ::mainFolders, ::visibleSource, { null }, start = 1, main = true), parent = ""))
        Ops.run {
            sweep(emptyList())
            versions.expire()
        }
        reindex()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        mainHandler.removeCallbacks(mediaRefresh)
        Lock.foreground = false
        extendUnlock()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(mediaRefresh)
        runCatching { contentResolver.unregisterContentObserver(mediaObserver) }
        if (picking && Lock.until != 0L) {
            Lock.until = 0
            saveUnlock()
        }
        Lock.activities -= this
        (stack.lastOrNull()?.view as? Viewer)?.stop()
        (stack.lastOrNull()?.view as? VideoEditor)?.stop()
        io.shutdown()
        thumbIo.shutdownNow()
    }

    /** Opens a file another app asked Veil to view, with full actions when it's a MediaStore item. */
    private fun openExternal(intent: Intent) {
        val uri = intent.data ?: return finish()
        io.execute {
            val id = uri.takeIf { it.authority == MediaStore.AUTHORITY && it.pathSegments.firstOrNull()?.startsWith("external") == true }
                ?.let { runCatching { ContentUris.parseId(it) }.getOrNull() }
            var source = id?.takeIf { Environment.isExternalStorageManager() }?.let { Source(MEDIA, ids = listOf(it)) }
            val items = source?.let { runCatching { it.fetch(contentResolver, 1) }.getOrNull() }.orEmpty()
            if (items.isEmpty()) {
                val mime = intent.type ?: contentResolver.getType(uri).orEmpty()
                source = Source("", ids = emptyList())
                source.items += Media(-1, "", "", null, 0, mime, uri)
            } else {
                source!!.items += items
            }
            source.more = false
            val secret = items.any { isHidden(it.path) }
            runOnUiThread {
                val view = { push(Screen(Viewer(this, source, 0), hidden = secret)) }
                if (secret) requireUnlock(::finish, force = true, action = view) else view()
            }
        }
    }

    // Lock

    private fun saveUnlock() {
        if (prefs.getLong(KEY_UNLOCK, 0) != Lock.until) prefs.edit().putLong(KEY_UNLOCK, Lock.until).apply()
    }

    private fun extendUnlock() {
        if (Lock.until == 0L) return
        Lock.until = System.currentTimeMillis() + UNLOCK_MS
        saveUnlock()
    }

    private fun unlock() {
        Lock.until = System.currentTimeMillis() + UNLOCK_MS
        saveUnlock()
        refreshMenu()
    }

    /** Locks hidden folders and closes any screen showing them. */
    fun lock() {
        Lock.until = 0
        saveUnlock()
        val first = stack.indexOfFirst { it.hidden }
        if (first >= 0) {
            while (stack.size > first) {
                val screen = stack.removeAt(stack.size - 1)
                (screen.view as? Viewer)?.stop()
            }
            if (stack.isEmpty()) return finish()
            show()
        }
        changed()
        refreshMenu()
    }

    private fun requireUnlock(cancel: () -> Unit = {}, force: Boolean = false, action: () -> Unit) {
        if (!force && Lock.open) return action()
        if (!getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            unlock()
            return action()
        }
        BiometricPrompt.Builder(this)
            .setTitle("Unlock hidden folders")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()
            .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    unlock()
                    action()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED && errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED) {
                        toast(errString.toString())
                    }
                    cancel()
                }
            })
    }

    private fun refreshMenu() = invalidateOptionsMenu()

    // Folders

    private fun isHidden(path: String) = hidden.any { path.isUnder(it) }

    /** Whether [folder] can be hidden or unhidden by itself, without a hidden folder around it. */
    private fun canHide(folder: Folder) = hidden.none { folder.path.isUnder(it) && !it.equals(folder.path, ignoreCase = true) }

    private fun isPinned(path: String) = pinned.any { it.equals(path, ignoreCase = true) }

    /** Pinned folders first in pin order, then the rest by their newest item, with empty folders last. */
    private fun ordered(list: Collection<Folder>): List<Folder> {
        val pins = pinned.mapNotNull { p -> list.find { it.path.equals(p, ignoreCase = true) } }
        return pins + (list - pins.toSet()).sortedByDescending { it.cover?.date }
    }

    /** Top-level visible folders (with pins first), Hidden last. */
    private fun mainFolders(): List<Folder> {
        val shown = folders.values.filter { !isHidden(it.path) && it.parent.isEmpty() }
        val hasHidden = folders.values.any { isHidden(it.path) }
        return ordered(shown) + listOfNotNull(hiddenEntry.takeIf { hasHidden })
    }

    private fun hiddenRoot() = folders.values
        .filter { isHidden(it.path) && (it.parent.isEmpty() || !isHidden(it.parent)) }
        .singleOrNull()

    private fun hiddenSource() =
        Source("$pickMediaFilter AND (${hidden.joinToString(" OR ") { "relative_path LIKE ? ESCAPE '\\'" }})", visibleArgs()) { isHidden(it.path) }

    /** Whether [media] shows in the folder at [path], which leaves out the hidden subfolders of a visible folder. */
    private fun shows(path: String, media: Media) = media.path.isUnder(path) && (isHidden(path) || !isHidden(media.path))

    /** Everything in a folder and its subfolders, or just [ids] from it. */
    private fun folderSource(path: String, ids: List<Long>? = null): Source {
        val secret = isHidden(path)
        return Source(
            (if (secret) pickMediaFilter else visibleSelection()) + " AND relative_path LIKE ? ESCAPE '\\'",
            (if (secret) emptyArray() else visibleArgs()) + (escapeLike(path) + "%"),
            ids,
        ) { shows(path, it) }
    }

    /** Direct hidden folders (subfolders of the single hidden root, with pins first). */
    private fun hiddenFolders(): List<Folder> {
        val hiddenAll = folders.values.filter { isHidden(it.path) }
        val roots = hiddenAll.filter { f -> f.parent.isEmpty() || !isHidden(f.parent) }
        val shown = if (roots.size == 1) {
            val root = roots[0]
            hiddenAll.filter { it.parent.equals(root.path, ignoreCase = true) }
        } else {
            roots
        }
        return ordered(shown)
    }

    /** Subfolders, leaving hidden ones of a visible folder to the Hidden list. */
    private fun children(folder: Folder) = ordered(
        folders.values.filter { it.parent.equals(folder.path, ignoreCase = true) && (!isHidden(it.path) || isHidden(folder.path)) },
    )

    private fun matches(text: String, includeHidden: Boolean) = if (text.isEmpty()) emptyList() else folders.values
        .filter { it.name.contains(text, ignoreCase = true) && (includeHidden || !isHidden(it.path)) }
        .sortedWith(
            compareByDescending<Folder> { isPinned(it.path) }
                .thenByDescending { it.name.startsWith(text, ignoreCase = true) }
                .thenByDescending { it.count },
        )

    private fun visibleSelection() = pickMediaFilter + hidden.joinToString("") { " AND relative_path NOT LIKE ? ESCAPE '\\'" }

    private fun visibleArgs() = hidden.map { escapeLike(it) + "%" }.toTypedArray()

    private fun visibleSource() = Source(visibleSelection(), visibleArgs()) { !isHidden(it.path) }

    private fun open(folder: Folder) {
        when {
            folder === hiddenEntry -> requireUnlock(force = true) {
                push(Screen(Home("All", ::hiddenFolders, ::hiddenSource, { hiddenRoot()?.path }, start = 1, main = true), parent = hiddenRoot()?.path, hidden = true))
            }
            else -> {
                val secret = isHidden(folder.path)
                val home = { Home(folder.name, { children(folder) }, { folderSource(folder.path) }, { folder.path }, start = if (folder.count > 0) 0 else 1) }
                val view = { push(Screen(home(), parent = folder.path, folder = folder, hidden = secret)) }
                if (secret && stack.none { it.hidden }) requireUnlock(force = true, action = view) else view()
            }
        }
    }

    private fun openTrash() {
        val src = Source(MEDIA, trashedOnly = true)
        push(Screen(Grid({ emptyList() }, src), "Trash"))
    }

    private fun restoreFromTrash(items: List<Media>) {
        val ids = items.mapTo(HashSet()) { it.id }
        preview(trash = true) { m -> m.takeIf { it.id !in ids } }
        Ops.run {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 0) }
            val ok = items.count { m -> runCatching { contentResolver.update(m.uri, values, null, null) > 0 }.getOrDefault(false) }
            runOnUiThread {
                if (ok < items.size) toast("Couldn't restore some files")
                reload()
            }
        }
    }

    private fun deleteForever(items: List<Media>) {
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage(if (items.size == 1) "Permanently delete 1 item?" else "Permanently delete ${items.size} items?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val ids = items.mapTo(HashSet()) { it.id }
                preview(trash = true) { m -> m.takeIf { it.id !in ids } }
                Ops.run {
                    val ok = items.count { m -> runCatching { contentResolver.delete(m.uri, null, null) > 0 }.getOrDefault(false) }
                    sweep(items.map { it.path })
                    for (id in ids) versions.forget(id)
                    runOnUiThread {
                        if (ok < items.size) toast("Couldn't delete some files")
                        reload()
                    }
                }
            }
            .show()
    }

    private fun emptyTrash(source: Source) = Ops.run {
        val allTrashed = runCatching { source.fetchAll(contentResolver) }.getOrDefault(emptyList())
        runOnUiThread {
            if (allTrashed.isEmpty()) toast("Trash is empty") else deleteForever(allTrashed)
        }
    }

    private fun folderAction(action: Int, folder: Folder) {
        val pin = pinned.indexOfFirst { it.equals(folder.path, ignoreCase = true) }
        when (action) {
            HIDE -> if (!hidden.removeIf { it.equals(folder.path, ignoreCase = true) }) hidden += folder.path
            PIN -> if (pin >= 0) pinned.removeAt(pin) else pinned += folder.path
            UP -> pinned.add(pin - 1, pinned.removeAt(pin))
            DOWN -> pinned.add(pin + 1, pinned.removeAt(pin))
        }
        saveFolders()
        changed()
    }

    private fun saveFolders() {
        prefs.edit()
            .putString(KEY_HIDDEN, hidden.joinToString("\n"))
            .putString(KEY_PINNED, pinned.joinToString("\n"))
            .apply()
        for (screen in stack) (screen.view as? Home)?.updateSource()
    }

    /** Removes folders that lost their last file, now or once the trashed files in them are gone. */
    private fun sweep(paths: Collection<String>) {
        val waiting = (parsePaths(prefs.getString(KEY_EMPTIED, null)) + paths).distinct().filter { removeEmptyFolder(storage, it) }
        prefs.edit().putString(KEY_EMPTIED, waiting.joinToString("\n")).apply()
    }

    private fun createFolder(parent: String) {
        val name = EditText(this).apply {
            hint = "Name"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("New folder")
            .setView(FrameLayout(this).apply {
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(name)
            })
            .setPositiveButton("Create") { _, _ ->
                val path = parent + name.text.toString().trim().trim('/') + "/"
                if (path == "$parent/") return@setPositiveButton
                val dir = File(storage, path)
                if (dir.mkdirs() || dir.isDirectory) {
                    folders.getOrPut(path.lowercase()) { Folder(path) }
                    changed()
                } else {
                    toast("Couldn't create the folder")
                }
            }
            .show()
    }

    // Loading

    /** Shows MediaStore's folders and known empty ones first, then finds new empty ones with a slower walk over storage. */
    private fun reindex() {
        val generation = ++indexGeneration
        val empty = folders.values.filter { it.count == 0 }
        runIo {
            val loaded = runCatching { queryMedia(contentResolver, pickMediaFilter) }.getOrNull() ?: return@runIo
            val index = buildFolders(loaded)
            val show = { found: MutableMap<String, Folder> ->
                runOnUiThread {
                    if (isDestroyed || generation != indexGeneration) return@runOnUiThread
                    rows = loaded
                    folders = found
                    changed()
                }
            }
            val known = LinkedHashMap(index)
            for (folder in empty) if (File(storage, folder.path).list()?.isEmpty() == true) known.putIfAbsent(folder.path.lowercase(), folder)
            show(known)
            if (!picking) {
                runCatching { index.addEmptyFolders(storage, loaded) }.onFailure { Log.w("Veil", "Listing folders failed", it) }
                show(index)
                runOnUiThread { if (generation == indexGeneration) closeRemoved() }
            }
        }
    }

    /**
     * Shows a change to files while it's still being made, until [reload] brings in the real result. [change] returns
     * the new state of a file, or null once it's gone from the library, or from the trash if [trash] is set. Empty
     * folders under [removed] go too.
     */
    private fun preview(trash: Boolean = false, removed: List<String> = emptyList(), change: (Media) -> Media?) {
        if (!trash) {
            indexGeneration++
            val empty = folders.values.filter { f -> f.count == 0 && removed.none { f.path.isUnder(it) } }
            rows = rows.mapNotNull(change)
            folders = buildFolders(rows).apply { for (f in empty) putIfAbsent(f.path.lowercase(), f) }
        }
        for (source in sources()) {
            if (source.trashedOnly != trash) continue
            source.generation++
            val kept = source.items.mapNotNull(change).filter(source.accepts)
            source.items.clear()
            source.items += kept
        }
        changed()
        closeRemoved()
    }

    /** Previews moved folders. Hidden ones only show up at their new place once they're hidden there too. */
    private fun previewFolderMoves(moves: List<Pair<String, String>>) = preview(removed = moves.map { it.first }) { m ->
        val (from, to) = moves.find { m.path.isUnder(it.first) } ?: return@preview m
        if (hidden.any { it.isUnder(from) }) null else m.copy(path = to + m.path.substring(from.length))
    }

    /** Animates the photo out of the viewer, if it's open, which only moves on to the next one afterwards. */
    private fun animateOut() {
        (stack.lastOrNull()?.view as? Viewer)?.animateOut {
            if (!isDestroyed) {
                changed()
                closeRemoved()
            }
        }
    }

    private fun sources() = stack.flatMap { screen ->
        grids(screen.view).mapNotNull { it.source } + listOfNotNull((screen.view as? Viewer)?.source)
    }.distinct()

    /** Leaves folders that no longer exist. */
    private fun closeRemoved() {
        while (!isDestroyed) {
            val folder = stack.lastOrNull()?.folder ?: return
            if (folder.path.lowercase() in folders) return
            pop()
        }
    }

    /** Loads the first page, then replaces it with the whole list, which the timeline has to cover. */
    private fun loadMore(source: Source) {
        if (source.loading || !source.more) return
        source.loading = true
        val generation = source.generation
        val limit = if (source.items.isEmpty()) PAGE else 0
        runIo {
            val page = runCatching { source.fetch(contentResolver, limit) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || generation != source.generation) return@runOnUiThread
                if (page != null) {
                    source.items.clear()
                    source.items += page
                }
                source.finished(page.orEmpty(), limit)
                changed()
                loadMore(source)
            }
        }
    }

    /** Reloads every open list after files moved or went to the trash. */
    private fun reload() {
        if (isDestroyed) return
        reindex()
        for (source in sources()) {
            val generation = ++source.generation
            val limit = max(source.items.size, PAGE)
            source.loading = true
            runIo {
                val fresh = runCatching { source.fetch(contentResolver, limit) }.getOrNull()
                runOnUiThread {
                    if (isDestroyed || generation != source.generation) return@runOnUiThread
                    val same = fresh == source.items
                    if (fresh != null && !same) {
                        source.items.clear()
                        source.items += fresh
                    }
                    source.finished(fresh ?: source.items, limit)
                    if (!same) changed()
                    loadMore(source)
                }
            }
        }
    }

    private fun changed() {
        for (screen in stack.toList()) {
            (screen.view as? Home)?.refresh() ?: activeGrid(screen.view)?.refresh()
            (screen.view as? SearchScreen)?.updateStatus()
            (screen.view as? Viewer)?.takeUnless { it.leaving }?.let { if (it.source.items.isEmpty()) pop() else it.refresh() }
        }
    }

    // Actions

    private fun act(action: Int, items: List<Media>) {
        if (items.isEmpty()) return
        when (action) {
            SHARE -> share(items)
            EDIT -> edit(items[0])
            MOVE -> chooseFolder(items)
            DELETE -> delete(items, emptyList())
        }
    }

    private fun share(items: List<Media>) {
        val uris = items.map { it.uri }
        val type = items.map { it.mime.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        startActivity(Intent.createChooser(send, null))
    }

    private fun edit(media: Media) {
        if (media.video) {
            (stack.lastOrNull()?.view as? Viewer)?.stop()
            push(Screen(VideoEditor(this, media), title = "Edit video", hidden = stack.lastOrNull()?.hidden == true))
            return
        }
        val file = File(storage, media.path + media.name)
        if (media.id < 0 || !file.exists()) return openEditor(media)
        Ops.run {
            val kept = runCatching { versions.keep(media.id, file) }.onFailure { Log.w("Veil", "Keeping $file failed", it) }.isSuccess
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (!kept) return@runOnUiThread toast("Couldn't keep the original")
                editing = media
                openEditor(media)
            }
        }
    }

    /** Picks up what another app's editor did to [media]. */
    private fun finishEdit(media: Media) {
        editing = null
        val file = File(storage, media.path + media.name)
        Ops.run {
            versions.dropUnchanged(media.id, file)
            scanPaths(listOf(file.path))
            runOnUiThread { showEdit() }
        }
    }

    private fun undoEdit(media: Media) {
        AlertDialog.Builder(this)
            .setMessage("Undo the last edit to this ${if (media.video) "video" else "photo"}?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Undo") { _, _ ->
                (stack.lastOrNull()?.view as? Viewer)?.stop()
                val file = File(storage, media.path + media.name)
                val busy = BusyProgress("Undoing edit…")
                Ops.run {
                    val result = runCatching { versions.undo(media.id, file) }.onFailure { Log.w("Veil", "Undoing the edit of $file failed", it) }
                    scanPaths(listOfNotNull(file.path, result.getOrNull()?.path))
                    busy.dismiss()
                    runOnUiThread {
                        toast(if (result.isFailure) "Couldn't undo the edit" else if (result.getOrNull() == null) "Nothing to undo" else "Undid edit")
                        showEdit()
                    }
                }
            }
            .show()
    }

    private fun showEdit() {
        if (isDestroyed) return
        (stack.lastOrNull()?.view as? Viewer)?.reloadInfo()
        refreshMenu()
        reload()
    }

    private fun openEditor(media: Media) {
        try {
            startActivity(
                Intent(Intent.ACTION_EDIT).setDataAndType(media.uri, media.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
        } catch (_: ActivityNotFoundException) {
            toast("No app can edit this file")
        }
    }

    private fun saveEditedVideo(editor: VideoEditor, replace: Boolean) {
        val media = editor.media
        val dir = if (media.path.isNotEmpty()) File(storage, media.path) else File(storage, "Movies/")
        dir.mkdirs()
        val origName = media.name.ifEmpty { "video.mp4" }
        val base = origName.substringBeforeLast('.')
        val target = if (replace && media.path.isNotEmpty() && media.name.isNotEmpty()) {
            File(dir, origName)
        } else {
            var candidate = File(dir, "${base}_edited.mp4")
            var n = 2
            while (candidate.exists()) candidate = File(dir, "${base}_edited_${n++}.mp4")
            candidate
        }
        val tmp = File(dir, ".veil_edit_${System.currentTimeMillis()}.mp4")
        editor.stop()

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
        }
        val label = TextView(this).apply {
            text = "Saving video…"
            setPadding(0, 0, 0, dp(8))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(18))
            addView(label)
            addView(bar)
        }
        val dlg = AlertDialog.Builder(this).setView(box).setCancelable(false).create().also { it.show() }

        Ops.run {
            val err = runCatching {
                editor.saveTo(tmp) { pct ->
                    runOnUiThread {
                        bar.progress = pct
                        label.text = "Saving video… $pct%"
                    }
                }
                val replacing = replace && media.id >= 0 && target.exists()
                if (replacing) versions.keep(media.id, target)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                val latch = CountDownLatch(1)
                MediaScannerConnection.scanFile(applicationContext, arrayOf(target.absolutePath), arrayOf("video/mp4")) { _, _ ->
                    latch.countDown()
                }
                latch.await(5, TimeUnit.SECONDS)
                if (replacing) {
                    queryMedia(contentResolver, "relative_path = ? AND _display_name = ?", arrayOf(media.path, target.name))
                        .firstOrNull()?.let { versions.move(media.id, it.id) }
                }
            }.exceptionOrNull()
            if (err != null) tmp.delete()
            runOnUiThread {
                runCatching { dlg.dismiss() }
                if (err != null) {
                    Log.e("Veil", "Video save failed", err)
                    toast("Couldn't save video")
                } else {
                    toast(if (replace) "Replaced video" else "Saved ${target.name}")
                    if (stack.lastOrNull()?.view === editor) pop()
                    reload()
                }
            }
        }
    }

    fun loadInfo(media: Media, onResult: (List<Pair<String, String>>) -> Unit) = runIo {
        var size = -1L
        var width = 0
        var height = 0
        var duration = 0L
        var taken = media.date
        var displayName = media.name
        var mime = media.mime

        runCatching {
            contentResolver.query(
                media.uri,
                arrayOf("_display_name", "_size", "width", "height", "duration", "datetaken", "date_modified", "mime_type"),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotEmpty() }?.let { displayName = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                    if (!c.isNull(2)) width = c.getInt(2)
                    if (!c.isNull(3)) height = c.getInt(3)
                    if (!c.isNull(4)) duration = c.getLong(4)
                    val dt = if (!c.isNull(5)) c.getLong(5) else if (!c.isNull(6)) c.getLong(6) * 1000L else 0L
                    if (dt > 0) taken = dt
                    c.getString(7)?.takeIf { it.isNotEmpty() }?.let { mime = it }
                }
            }
        }

        if (size < 0 && media.path.isNotEmpty() && displayName.isNotEmpty()) {
            val f = File(storage, media.path + displayName)
            if (f.exists()) size = f.length()
        }

        var camera: String? = null
        var lens: String? = null
        var location: String? = null
        var description = ""
        if (!media.video) {
            runCatching {
                val file = File(storage, media.path + displayName)
                (if (media.id >= 0 && file.exists()) file.inputStream() else contentResolver.openInputStream(media.uri))?.use { stream ->
                    val exif = ExifInterface(stream)
                    if (width <= 0 || height <= 0) {
                        val ew = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                        val eh = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                        val orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                        val rotated = orient == ExifInterface.ORIENTATION_ROTATE_90 || orient == ExifInterface.ORIENTATION_ROTATE_270
                        if (ew > 0 && eh > 0) {
                            width = if (rotated) eh else ew
                            height = if (rotated) ew else eh
                        }
                    }
                    description = exif.text(ExifInterface.TAG_IMAGE_DESCRIPTION)
                    val make = exif.text(ExifInterface.TAG_MAKE)
                    val model = exif.text(ExifInterface.TAG_MODEL)
                    camera = when {
                        model.isNotEmpty() && make.isNotEmpty() && model.startsWith(make, ignoreCase = true) -> model
                        model.isNotEmpty() && make.isNotEmpty() -> "$make $model"
                        model.isNotEmpty() -> model
                        make.isNotEmpty() -> make
                        else -> null
                    }
                    val parts = ArrayList<String>()
                    exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.toDoubleOrNull()?.let {
                        parts += String.format(Locale.US, "f/%.1f", it)
                    }
                    exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { sec ->
                        parts += if (sec < 1.0) "1/${(1.0 / sec).toInt()}s" else String.format(Locale.US, "%.1fs", sec)
                    }
                    exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.takeIf { it.isNotEmpty() }?.let {
                        parts += "ISO $it"
                    }
                    exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0).takeIf { it > 0 }?.let {
                        parts += String.format(Locale.US, "%.1fmm", it)
                    }
                    if (parts.isNotEmpty()) lens = parts.joinToString("  ")
                    location = exif.location()?.let { (lat, long) -> String.format(Locale.US, "%.5f, %.5f", lat, long) }
                }
            }
        }

        val entries = ArrayList<Pair<String, String>>()
        if (displayName.isNotEmpty()) entries += "Name" to displayName
        if (media.path.isNotEmpty()) entries += "Path" to (media.path + displayName)
        if (taken > 0) entries += "Date" to DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(taken))
        if (width > 0 && height > 0) {
            val mp = (width.toLong() * height.toLong()) / 1_000_000.0
            val dim = if (!media.video && mp >= 0.1) String.format(Locale.US, "%d × %d (%.1f MP)", width, height, mp) else "$width × $height"
            entries += "Dimensions" to dim
        }
        if (media.video && duration > 0) {
            val totalSec = duration / 1000
            val h = totalSec / 3600
            val m = (totalSec % 3600) / 60
            val s = totalSec % 60
            entries += "Duration" to if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
        }
        if (size >= 0) entries += "Size" to Formatter.formatFileSize(this, size)
        if (mime.isNotEmpty()) entries += "Type" to mime
        camera?.let { entries += "Camera" to it }
        lens?.let { entries += "Exposure" to it }
        location?.let { entries += "Location" to it }
        if (description.isNotEmpty()) entries += "Description" to description

        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            onResult(entries)
        }
    }

    fun canEditInfo(media: Media) = !picking && media.id >= 0

    fun editInfo(media: Media) {
        val file = File(storage, media.path + media.name)
        runIo {
            val old = runCatching { readMetadata(media, file) }.onFailure { Log.w("Veil", "Reading $file failed", it) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (old == null) toast("Couldn't read the metadata") else showInfoEditor(media, file, old)
            }
        }
    }

    private fun showInfoEditor(media: Media, file: File, old: Metadata) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun field(label: String, value: String) = EditText(this).apply {
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT
            form.addView(TextView(context).apply {
                text = label
                textSize = 12f
                setPadding(dp(4), dp(8), 0, 0)
            })
            form.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        val zone = ZoneId.systemDefault()
        var date = Instant.ofEpochMilli(old.date).atZone(zone)
        var dateChanged = false
        val extension = file.extension.let { if (it.isEmpty()) it else ".$it" }
        val name = field("Name", old.name.removeSuffix(extension))
        field("Date", "").apply {
            isFocusable = false
            fun update() = setText(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date.from(date.toInstant())))
            update()
            setOnClickListener {
                DatePickerDialog(context, { _, year, month, day ->
                    TimePickerDialog(context, { _, hour, minute ->
                        date = date.toLocalDateTime().withDayOfMonth(1).withYear(year).withMonth(month + 1).withDayOfMonth(day)
                            .withHour(hour).withMinute(minute).atZone(zone)
                        dateChanged = true
                        update()
                    }, date.hour, date.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
                }, date.year, date.monthValue - 1, date.dayOfMonth).show()
            }
        }
        val coordinates = old.location?.let { (lat, long) -> String.format(Locale.US, "%.6f, %.6f", lat, long) }.orEmpty()
        val exif = media.writableExif
        val location = if (exif) field("Location", coordinates).apply { hint = "Latitude, longitude" } else null
        val make = if (exif) field("Camera make", old.make) else null
        val model = if (exif) field("Camera model", old.model) else null
        val description = if (exif) field("Description", old.description) else null

        /** Reads the form, or marks the first field that can't be saved. */
        fun read(): Metadata? {
            val stem = name.text.toString().trim()
            val newName = stem + extension
            if (stem.isEmpty() || stem.startsWith(".") || '/' in stem) {
                name.error = "Enter a file name"
                return null
            }
            if (!newName.equals(old.name, ignoreCase = true) && File(file.parentFile, newName).exists()) {
                name.error = "Already used in this folder"
                return null
            }
            val place = location?.text?.toString()?.trim().orEmpty()
            val parts = place.split(',').mapNotNull { it.trim().toDoubleOrNull() }
            if (place.isNotEmpty() && !(parts.size == 2 && parts[0] in -90.0..90.0 && parts[1] in -180.0..180.0)) {
                location?.error = "Enter a latitude and longitude, such as 45.5, -73.6"
                return null
            }
            for (input in listOfNotNull(make, model, description)) {
                if (input.text.any { it.code > 127 }) {
                    input.error = "EXIF only allows unaccented characters here"
                    return null
                }
            }
            return Metadata(
                newName,
                if (dateChanged) date.toInstant().toEpochMilli() else old.date,
                if (place == coordinates) old.location else if (place.isEmpty()) null else parts[0] to parts[1],
                make?.text?.toString()?.trim().orEmpty(),
                model?.text?.toString()?.trim().orEmpty(),
                description?.text?.toString()?.trim().orEmpty(),
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Edit metadata")
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .show()
        // Set after showing, so an invalid field keeps the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val new = read() ?: return@setOnClickListener
            dialog.dismiss()
            if (new != old) saveInfo(media, file, old, new)
        }
    }

    private fun saveInfo(media: Media, file: File, old: Metadata, new: Metadata) {
        val busy = BusyProgress("Saving…")
        Ops.run {
            val error = runCatching {
                versions.keep(media.id, file)
                writeMetadata(media, file, cacheDir, old, new)
                val target = File(file.parentFile, new.name)
                if (new.name != old.name && !file.renameTo(target)) throw IOException("Couldn't rename $file")
                scanPaths(listOf(file.absolutePath, target.absolutePath))
                if (new.date != old.date) {
                    val stored = queryMedia(contentResolver, "relative_path = ? AND _display_name = ?", arrayOf(media.path, new.name)).firstOrNull()?.date
                    if (stored == null || stored / 1000 != new.date / 1000) throw IOException("MediaStore dates $target $stored")
                }
            }.onFailure { Log.w("Veil", "Saving metadata of $file failed", it) }.exceptionOrNull()
            busy.dismiss()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (error != null) toast("Couldn't save all of the metadata")
                showEdit()
            }
        }
    }

    private fun recordUndo(label: String, undo: () -> Unit, redo: () -> Unit) {
        undoStack += UndoEntry(label, undo, redo)
        if (undoStack.size > 20) undoStack.removeAt(0)
        redoStack.clear()
        refreshMenu()
    }

    private fun doUndo() {
        val entry = undoStack.removeLastOrNull() ?: return
        redoStack += entry
        refreshMenu()
        entry.undo()
        toast("Undid ${entry.label}")
    }

    private fun doRedo() {
        val entry = redoStack.removeLastOrNull() ?: return
        undoStack += entry
        refreshMenu()
        entry.redo()
        toast("Redid ${entry.label}")
    }

    private fun hiddenRootPath() = folders.values
        .firstOrNull { isHidden(it.path) && (it.parent.isEmpty() || !isHidden(it.parent)) }
        ?.path ?: hidden.firstOrNull().orEmpty()

    private fun chooseFolder(
        items: List<Media>,
        chosen: List<Folder> = emptyList(),
        dir: String = "",
        pickerUnlocked: Boolean = false,
        onDone: (() -> Unit)? = null,
    ) {
        val unlocked = pickerUnlocked || stack.any { it.hidden }
        val locked = !unlocked && hidden.isNotEmpty()
        val shown = folders.values.filter { f ->
            (!locked || !isHidden(f.path)) && chosen.none { f.path.isUnder(it.path) }
        }
        val entries = if (dir.isEmpty()) {
            ordered(shown.filter { it.parent.isEmpty() && !isHidden(it.path) })
        } else {
            ordered(shown.filter { it.parent.equals(dir, ignoreCase = true) })
        }
        val applyMove = { target: String ->
            if (chosen.isNotEmpty()) moveFolders(chosen, target, onDone) else move(items, target)
        }
        val canMoveHere = dir.isNotEmpty() || chosen.isNotEmpty()
        val builder = AlertDialog.Builder(this)
            .setTitle(dir.trimEnd('/').ifEmpty { "Move to folder" })
            .setNeutralButton("New folder") { _, _ -> newFolder(items, chosen, dir, onDone) }
            .setNegativeButton("Cancel", null)
        if (canMoveHere) {
            builder.setPositiveButton("Move here") { _, _ -> applyMove(dir) }
        }
        val dialog = builder.create()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), 0)
        }
        val query = EditText(this).apply {
            hint = "Search folders"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(0x18FFFFFF)
                cornerRadius = dp(10).toFloat()
            }
        }
        val list = ListView(this).apply {
            divider = null
            dividerHeight = 0
        }
        var displayed: List<Pair<String, () -> Unit>> = emptyList()
        fun rowView(text: String, subtitle: Boolean = false) = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(if (subtitle) 0xFFB0B0B0.toInt() else Color.WHITE)
            setPadding(dp(8), dp(12), dp(8), dp(12))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        fun rebuild(text: String) {
            val q = text.trim()
            displayed = buildList {
                if (q.isEmpty()) {
                    if (dir.isNotEmpty()) {
                        val up = dir.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                        add("←  Back" to { dialog.dismiss(); chooseFolder(items, chosen, up, pickerUnlocked && up.isNotEmpty(), onDone) })
                    }
                    for (f in entries) {
                        val prefix = if (isPinned(f.path)) "📌 " else ""
                        val label = "$prefix${f.name}  ›"
                        add(label to {
                            dialog.dismiss()
                            chooseFolder(items, chosen, f.path, pickerUnlocked, onDone)
                        })
                    }
                    if (dir.isEmpty() && hidden.isNotEmpty()) {
                        add("Hidden  ›" to {
                            dialog.dismiss()
                            if (unlocked) chooseFolder(items, chosen, hiddenRootPath(), true, onDone)
                            else requireUnlock(force = true) {
                                Lock.until = 0
                                saveUnlock()
                                chooseFolder(items, chosen, hiddenRootPath(), true, onDone)
                            }
                        })
                    }
                } else {
                    val found = shown.filter { it.path.contains(q, ignoreCase = true) }
                        .sortedWith(compareByDescending<Folder> { it.name.startsWith(q, ignoreCase = true) }.thenBy { it.path.lowercase() })
                    for (f in found) {
                        add("${f.path.trimEnd('/')}  ›" to {
                            dialog.dismiss()
                            chooseFolder(items, chosen, f.path, pickerUnlocked, onDone)
                        })
                    }
                    if (locked) {
                        add("Unlock Hidden…" to {
                            dialog.dismiss()
                            requireUnlock(force = true) {
                                Lock.until = 0
                                saveUnlock()
                                chooseFolder(items, chosen, hiddenRootPath(), true, onDone)
                            }
                        })
                    }
                }
            }
            list.adapter = object : BaseAdapter() {
                override fun getCount() = displayed.size
                override fun getItem(p: Int) = displayed[p]
                override fun getItemId(p: Int) = p.toLong()
                override fun getView(p: Int, convertView: View?, parent: ViewGroup): View {
                    val text = displayed[p].first
                    val isBack = text.startsWith("←")
                    return rowView(text, isBack)
                }
            }
        }
        list.setOnItemClickListener { _, _, pos, _ -> displayed.getOrNull(pos)?.second?.invoke() }
        query.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = rebuild(s.toString())
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
        })
        rebuild("")
        box.addView(query, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(8)) })
        box.addView(list, LinearLayout.LayoutParams(-1, dp(320)))
        dialog.setView(box)
        dialog.show()
    }

    private fun newFolder(items: List<Media>, chosen: List<Folder> = emptyList(), parent: String = "", onDone: (() -> Unit)? = null) {
        val name = EditText(this).apply {
            hint = "Name"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            if (parent.isNotEmpty()) {
                addView(TextView(context).apply {
                    text = "In ${parent.trimEnd('/')}"
                    setPadding(0, 0, 0, dp(8))
                })
            }
            addView(name)
        }
        AlertDialog.Builder(this)
            .setTitle("New folder")
            .setView(form)
            .setPositiveButton("Move") { _, _ ->
                val folder = name.text.toString().trim().trim('/')
                if (folder.isNotEmpty()) {
                    val dest = parent + folder + "/"
                    if (chosen.isNotEmpty()) moveFolders(chosen, dest, onDone) else move(items, dest)
                }
            }
            .show()
    }

    private inner class BusyProgress(initial: String) {
        private var dialog: AlertDialog? = null
        private var label: TextView? = null
        private var closed = false
        private var current = initial
        private val showTask = Runnable {
            if (closed || isDestroyed || isFinishing) return@Runnable
            val text = TextView(this@MainActivity).apply {
                this.text = current
                textSize = 15f
                setPadding(dp(16), 0, 0, 0)
            }
            label = text
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(20), dp(24), dp(20))
                addView(ProgressBar(context))
                addView(text)
            }
            dialog = AlertDialog.Builder(this@MainActivity)
                .setView(row)
                .setCancelable(false)
                .show()
        }

        init {
            mainHandler.postDelayed(showTask, 250)
        }

        fun update(message: String) {
            current = message
            mainHandler.post { label?.text = message }
        }

        fun dismiss() {
            closed = true
            mainHandler.removeCallbacks(showTask)
            mainHandler.post {
                if (!isDestroyed) runCatching { dialog?.dismiss() }
                dialog = null
                label = null
            }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    private fun mergeDirs(src: File, dst: File): Int {
        if (!dst.exists() && !dst.mkdirs()) return 1
        var failed = 0
        for (child in src.listFiles().orEmpty()) {
            val target = if (child.isDirectory) File(dst, child.name) else uniqueFile(dst, child.name)
            if (child.isDirectory) {
                if (!target.exists() && child.renameTo(target)) continue
                failed += mergeDirs(child, target)
            } else if (!child.renameTo(target)) {
                failed++
            }
        }
        src.delete()
        return failed
    }

    private fun scanPaths(paths: Collection<String>) {
        val unique = paths.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return
        val latch = CountDownLatch(unique.size)
        MediaScannerConnection.scanFile(applicationContext, unique.toTypedArray(), null) { _, _ -> latch.countDown() }
        runCatching { latch.await(30, TimeUnit.SECONDS) }
    }

    private fun updateFolderPrefs(moves: List<Pair<String, String>>) {
        for ((oldPath, newPath) in moves) {
            for (i in hidden.indices) {
                if (hidden[i].isUnder(oldPath)) hidden[i] = newPath + hidden[i].substring(oldPath.length)
            }
            for (i in pinned.indices) {
                if (pinned[i].isUnder(oldPath)) pinned[i] = newPath + pinned[i].substring(oldPath.length)
            }
        }
        saveFolders()
    }

    private fun moveFolders(chosen: List<Folder>, targetParent: String, onDone: (() -> Unit)? = null) {
        previewFolderMoves(chosen.map { it.path to targetParent + it.name + "/" }.filterNot { (from, to) -> to.isUnder(from) })
        val busy = BusyProgress("Moving folders…")
        Ops.run {
            var failed = 0
            val movedMap = ArrayList<Pair<String, String>>()
            val toScan = LinkedHashSet<String>()
            for (folder in chosen) {
                val destBase = targetParent + folder.name + "/"
                if (destBase.equals(folder.path, ignoreCase = true) || destBase.isUnder(folder.path)) continue
                val srcDir = File(storage, folder.path)
                val dstDir = File(storage, destBase)
                dstDir.parentFile?.mkdirs()
                val ok = if (!dstDir.exists() && srcDir.renameTo(dstDir)) {
                    true
                } else {
                    mergeDirs(srcDir, dstDir) == 0
                }
                if (ok) {
                    movedMap += folder.path to destBase
                    toScan += srcDir.absolutePath
                    toScan += dstDir.absolutePath
                } else {
                    failed++
                }
            }
            if (toScan.isNotEmpty()) {
                busy.update("Updating library…")
                scanPaths(toScan)
            }
            sweep(movedMap.map { it.first })
            busy.dismiss()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (movedMap.isNotEmpty()) {
                    updateFolderPrefs(movedMap)
                    val pairs = movedMap.toList()
                    recordUndo(
                        "move",
                        undo = { performBatchFolderMove(pairs.map { it.second to it.first }) },
                        redo = { performBatchFolderMove(pairs) },
                    )
                }
                if (failed > 0) toast("Couldn't move some files")
                onDone?.invoke()
                reload()
            }
        }
    }

    private fun performBatchFolderMove(pairs: List<Pair<String, String>>) {
        previewFolderMoves(pairs)
        val busy = BusyProgress("Moving folders…")
        Ops.run {
            val moved = ArrayList<Pair<String, String>>()
            val toScan = LinkedHashSet<String>()
            for ((oldPath, newPath) in pairs) {
                val srcDir = File(storage, oldPath)
                val dstDir = File(storage, newPath)
                if (!srcDir.exists()) continue
                dstDir.parentFile?.mkdirs()
                val ok = (!dstDir.exists() && srcDir.renameTo(dstDir)) || mergeDirs(srcDir, dstDir) == 0
                if (ok) {
                    moved += oldPath to newPath
                    toScan += srcDir.absolutePath
                    toScan += dstDir.absolutePath
                }
            }
            if (toScan.isNotEmpty()) {
                busy.update("Updating library…")
                scanPaths(toScan)
            }
            sweep(moved.map { it.first })
            busy.dismiss()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (moved.isNotEmpty()) updateFolderPrefs(moved)
                reload()
            }
        }
    }

    private fun renameFolder(folder: Folder, onDone: (() -> Unit)? = null) {
        val input = EditText(this).apply {
            setText(folder.name)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle("Rename folder")
            .setView(FrameLayout(this).apply {
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(input)
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim().trim('/')
                if (newName.isEmpty() || newName == folder.name || newName.contains('/')) return@setPositiveButton
                val destBase = folder.parent + newName + "/"
                performFolderMove(folder.path, destBase, record = true, onDone = onDone)
            }
            .show()
    }

    private fun performFolderMove(oldPath: String, newPath: String, record: Boolean = false, onDone: (() -> Unit)? = null) {
        previewFolderMoves(listOf(oldPath to newPath))
        val busy = BusyProgress("Renaming folder…")
        Ops.run {
            val srcDir = File(storage, oldPath)
            val dstDir = File(storage, newPath)
            dstDir.parentFile?.mkdirs()
            val failed = if (!dstDir.exists() && srcDir.renameTo(dstDir)) {
                0
            } else {
                mergeDirs(srcDir, dstDir)
            }
            busy.update("Updating library…")
            scanPaths(listOf(srcDir.absolutePath, dstDir.absolutePath))
            busy.dismiss()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (failed == 0) {
                    updateFolderPrefs(listOf(oldPath to newPath))
                    if (record) {
                        recordUndo("rename", { performFolderMove(newPath, oldPath) }, { performFolderMove(oldPath, newPath) })
                    }
                } else {
                    toast("Couldn't move some files")
                }
                onDone?.invoke()
                reload()
            }
        }
    }

    private fun moveFilesByPath(pairs: List<Pair<String, String>>) {
        val targets = pairs.toMap()
        preview { m ->
            val target = targets[File(storage, m.path + m.name).path]?.let(::File) ?: return@preview m
            m.copy(path = target.parentFile!!.toRelativeString(storage) + "/", name = target.name)
        }
        val busy = BusyProgress("Moving ${pairs.size} items…")
        Ops.run {
            val affectedDirs = LinkedHashSet<String>()
            val scannedFiles = ArrayList<String>()
            var done = 0
            for ((from, to) in pairs) {
                val src = File(from)
                val dst = File(to)
                if (!src.exists()) continue
                dst.parentFile?.mkdirs()
                val finalDst = if (dst.exists()) uniqueFile(dst.parentFile!!, dst.name) else dst
                if (src.renameTo(finalDst)) {
                    src.parentFile?.absolutePath?.let(affectedDirs::add)
                    finalDst.parentFile?.absolutePath?.let(affectedDirs::add)
                    if (pairs.size <= 20) {
                        scannedFiles += src.absolutePath
                        scannedFiles += finalDst.absolutePath
                    }
                }
                done++
                if (done % 100 == 0) busy.update("Moving $done / ${pairs.size}…")
            }
            busy.update("Updating library…")
            scanPaths(if (pairs.size <= 20) scannedFiles else affectedDirs)
            sweep(pairs.map { (from, _) -> File(from).parentFile!!.toRelativeString(storage) + "/" })
            busy.dismiss()
            runOnUiThread { if (!isDestroyed) reload() }
        }
    }

    private fun move(items: List<Media>, path: String, record: Boolean = true) {
        val ids = items.mapTo(HashSet()) { it.id }
        animateOut()
        preview { if (it.id in ids) it.copy(path = path) else it }
        val busy = BusyProgress("Moving ${items.size} items…")
        Ops.run {
            val destDir = File(storage, path).apply { mkdirs() }
            val movedFiles = ArrayList<Pair<String, String>>()
            val movedUris = ArrayList<Pair<Uri, String>>()
            val affectedDirs = LinkedHashSet<String>()
            var failed = 0
            var done = 0
            for (media in items) {
                if (media.path.equals(path, ignoreCase = true)) {
                    done++
                    continue
                }
                val srcFile = File(storage, media.path + media.name)
                if (srcFile.exists()) {
                    val dstFile = uniqueFile(destDir, media.name)
                    if (srcFile.renameTo(dstFile)) {
                        movedFiles += srcFile.absolutePath to dstFile.absolutePath
                        srcFile.parentFile?.absolutePath?.let(affectedDirs::add)
                        affectedDirs += destDir.absolutePath
                    } else {
                        val ok = runCatching {
                            contentResolver.update(media.uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, path) }, null, null) > 0
                        }.onFailure { Log.w("Veil", "Moving ${media.uri} failed", it) }.getOrDefault(false)
                        if (ok) movedUris += media.uri to media.path else failed++
                    }
                } else {
                    val ok = runCatching {
                        contentResolver.update(media.uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, path) }, null, null) > 0
                    }.onFailure { Log.w("Veil", "Moving ${media.uri} failed", it) }.getOrDefault(false)
                    if (ok) movedUris += media.uri to media.path else failed++
                }
                done++
                if (done % 100 == 0) busy.update("Moving $done / ${items.size}…")
            }
            if (movedFiles.isNotEmpty()) {
                busy.update("Updating library…")
                if (movedFiles.size <= 20) {
                    scanPaths(movedFiles.flatMap { listOf(it.first, it.second) })
                } else {
                    scanPaths(affectedDirs)
                }
            }
            sweep(items.map { it.path })
            busy.dismiss()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (failed > 0) toast("Couldn't move some files")
                if (record && (movedFiles.isNotEmpty() || movedUris.isNotEmpty())) {
                    recordUndo(
                        "move",
                        undo = {
                            if (movedFiles.isNotEmpty()) moveFilesByPath(movedFiles.map { it.second to it.first })
                            if (movedUris.isNotEmpty()) Ops.run {
                                for ((uri, oldPath) in movedUris) {
                                    runCatching { contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, oldPath) }, null, null) }
                                }
                                sweep(listOf(path))
                                runOnUiThread { if (!isDestroyed) reload() }
                            }
                        },
                        redo = {
                            if (movedFiles.isNotEmpty()) moveFilesByPath(movedFiles)
                            if (movedUris.isNotEmpty()) Ops.run {
                                for ((uri, _) in movedUris) {
                                    runCatching { contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, path) }, null, null) }
                                }
                                sweep(movedUris.map { it.second })
                                runOnUiThread { if (!isDestroyed) reload() }
                            }
                        },
                    )
                }
                reload()
            }
        }
    }

    /**
     * Moves media and everything inside folders to the trash, then removes the folders once empty. Trashed files
     * stay in their folder until restored or deleted, so a folder holding only those stays on disk out of view until then.
     */
    private fun delete(media: List<Media>, chosen: List<Folder>, onDone: (() -> Unit)? = null) {
        val ids = media.mapTo(HashSet()) { it.id }
        val items = if (chosen.isEmpty()) media else rows.filter { m -> m.id in ids || chosen.any { m.path.isUnder(it.path) } }
        val gone = items.mapTo(HashSet()) { it.id }
        val hide = { preview(removed = chosen.map { it.path }) { m -> m.takeIf { it.id !in gone } } }
        val run = {
            Ops.run {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
                val trashedUris = ArrayList<Uri>()
                // MediaProvider only trashes items one URI at a time.
                for (m in items) {
                    val ok = runCatching { contentResolver.update(m.uri, values, null, null) > 0 }
                        .onFailure { Log.w("Veil", "Trashing ${m.uri} failed", it) }.getOrDefault(false)
                    if (ok) trashedUris += m.uri
                }
                val kept = chosen.filter { prune(File(storage, it.path)) }
                val emptied = items.map { it.path } + chosen.map { it.path }
                sweep(emptied)
                runOnUiThread {
                    if (trashedUris.isNotEmpty()) {
                        val restore = {
                            Ops.run {
                                val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 0) }
                                for (u in trashedUris) runCatching { contentResolver.update(u, v, null, null) }
                                runOnUiThread { if (!isDestroyed) reload() }
                            }
                        }
                        val retrash = {
                            hide()
                            Ops.run {
                                val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
                                for (u in trashedUris) runCatching { contentResolver.update(u, v, null, null) }
                                sweep(emptied)
                                runOnUiThread { if (!isDestroyed) reload() }
                            }
                        }
                        recordUndo("delete", restore, retrash)
                    }
                    when {
                        trashedUris.size < items.size -> toast("Couldn't delete some files")
                        kept.isNotEmpty() -> toast("Kept ${kept.joinToString { it.name }} because of other files in it")
                    }
                    onDone?.invoke()
                    reload()
                }
            }
        }
        val message = if (chosen.isEmpty()) {
            if (items.size == 1) "Move this item to the trash?" else "Move ${items.size} items to the trash?"
        } else {
            val folder = if (chosen.size == 1) "the folder" else "the folders"
            when (items.size) {
                0 -> "Delete ${if (chosen.size == 1) "the empty folder" else "the empty folders"}?"
                1 -> "Move 1 item to the trash and delete $folder?"
                else -> "Move ${items.size} items to the trash and delete $folder?"
            }
        }
        AlertDialog.Builder(this)
            .setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                animateOut()
                hide()
                run()
            }
            .show()
    }

    /** Removes empty directories below and including [dir], and returns whether files other than trashed media remain. */
    private fun prune(dir: File): Boolean {
        var kept = false
        for (file in dir.listFiles().orEmpty()) {
            kept = (if (file.isDirectory) prune(file) else !file.name.startsWith(".trashed-")) || kept
        }
        dir.delete()
        return kept
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // Screens

    private fun push(screen: Screen) {
        hideKeyboard()
        activeGrid()?.mode?.finish()
        val animate = stack.isNotEmpty()
        stack += screen
        show(if (animate) 1 else 0)
    }

    private fun pop() {
        hideKeyboard()
        val top = stack.removeLastOrNull() ?: return finish()
        (top.view as? Viewer)?.stop()
        (top.view as? VideoEditor)?.stop()
        (top.view as? SearchScreen)?.cancel()
        if (top.hidden && stack.none { it.hidden }) {
            Lock.until = 0
            saveUnlock()
        }
        if (stack.isEmpty()) finish() else show(-1)
    }

    private fun back() {
        val viewer = stack.lastOrNull()?.view as? Viewer
        if (viewer?.dismissInfo() == true) return
        val grid = activeGrid()
        if (grid?.mode != null) return grid.mode!!.finish()
        pop()
        closeRemoved()
    }

    /** Takes over back only when it should do something other than leave Veil. */
    private fun updateBack() {
        val needed = stack.size > 1 || viewing || activeGrid()?.mode != null
        if (needed == backRegistered) return
        if (needed) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback)
        backRegistered = needed
    }

    private fun show(direction: Int = 0) {
        val top = stack.last()
        holder.removeAllViews()
        holder.addView(top.view)
        // A list that changed while off screen would otherwise first draw its old rows.
        grids(top.view).forEach { it.requestLayout() }
        top.view.animate().cancel()
        when {
            direction > 0 && top.view is Viewer -> {
                top.view.alpha = 0f
                top.view.scaleX = 0.94f
                top.view.scaleY = 0.94f
                top.view.translationY = 0f
                top.view.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(180).setInterpolator(DecelerateInterpolator()).start()
            }
            direction > 0 -> {
                top.view.alpha = 0f
                top.view.scaleX = 1f
                top.view.scaleY = 1f
                top.view.translationY = dp(16).toFloat()
                top.view.animate()
                    .alpha(1f).translationY(0f)
                    .setDuration(160).setInterpolator(DecelerateInterpolator()).start()
            }
            direction < 0 -> {
                top.view.alpha = 0.5f
                top.view.scaleX = 1f
                top.view.scaleY = 1f
                top.view.translationY = 0f
                top.view.animate()
                    .alpha(1f)
                    .setDuration(140).setInterpolator(DecelerateInterpolator()).start()
            }
            else -> {
                top.view.alpha = 1f
                top.view.scaleX = 1f
                top.view.scaleY = 1f
                top.view.translationY = 0f
            }
        }
        updatePickTitle(top)
        val home = top.view as? Home
        actionBar!!.apply {
            customView = home?.tabs
            setDisplayShowCustomEnabled(home != null)
            setDisplayHomeAsUpEnabled(stack.size > 1)
            show()
        }
        window.insetsController?.show(WindowInsets.Type.systemBars())
        scrim.visibility = if (top.view is Viewer) View.GONE else View.VISIBLE
        setRecentsScreenshotEnabled(stack.none { it.hidden })
        updateBack()
        pad()
        invalidateOptionsMenu()
        (top.view as? SearchScreen)?.onShown()
    }

    private fun updatePickTitle(top: Screen = stack.last()) {
        val bar = actionBar ?: return
        val label = if (picking) {
            when {
                picked.isNotEmpty() -> "${picked.size} selected"
                top.title != null -> top.title
                pickMulti -> "Select items"
                else -> "Select item"
            }
        } else {
            top.title
        }
        bar.title = label
        bar.setDisplayShowTitleEnabled(label != null)
    }

    private fun togglePick(item: Media) {
        if (picked.remove(item.id) == null) {
            if (picked.size >= pickMax) {
                toast("Limit: $pickMax")
                return
            }
            picked[item.id] = item
        }
        updatePickTitle()
        invalidateOptionsMenu()
        activeGrid()?.refresh()
    }

    private fun finishPick(chosen: List<Media>) {
        if (chosen.isEmpty()) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        if (Lock.until != 0L) {
            Lock.until = 0
            saveUnlock()
        }
        val result = Intent().apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(EXTRA_PICKED_IDS, chosen.map { it.id }.toLongArray())
            if (chosen.size == 1 && !pickMulti) {
                data = chosen[0].uri
            } else {
                val clip = ClipData.newUri(contentResolver, "Selected media", chosen[0].uri)
                for (i in 1 until chosen.size) clip.addItem(ClipData.Item(chosen[i].uri))
                clipData = clip
                if (chosen.size == 1) data = chosen[0].uri
            }
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun pad() {
        val view = stack.lastOrNull()?.view ?: return
        if (view is Viewer) return
        // In overlay mode the top inset already includes the action bar.
        val padded = (view as? Home)?.pages ?: listOf(view)
        padded.forEach { it.setPadding(0, bars.top, 0, bars.bottom + dp(8)) }
    }

    fun toggleChrome() {
        val bar = actionBar!!
        if (bar.isShowing) {
            bar.hide()
            window.insetsController?.hide(WindowInsets.Type.statusBars())
        } else {
            bar.show()
            window.insetsController?.show(WindowInsets.Type.statusBars())
        }
    }

    private fun openSearch() {
        val current = stack.lastOrNull()?.view as? SearchScreen
        if (current != null) {
            current.focusInput()
            return
        }
        val secret = stack.any { it.hidden }
        push(Screen(SearchScreen(secret), title = "Search", hidden = secret))
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        val top = stack.lastOrNull() ?: return true
        if (picking) {
            when (val view = (top.view as? Home)?.grid ?: top.view) {
                is Viewer -> {
                    val m = view.media
                    if (m != null) {
                        if (pickMulti) {
                            menu.add(0, PICK_TOGGLE, 0, if (m.id in picked) "Remove" else "Add")
                                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                            if (picked.isNotEmpty()) {
                                menu.add(0, PICK_DONE, 0, "Done (${picked.size})")
                                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                            }
                        } else {
                            menu.add(0, PICK_DONE, 0, "Select")
                                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                        }
                    }
                }
                is Grid -> {
                    menu.add(0, SEARCH, 0, "Search").setIcon(R.drawable.ic_search).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    if (pickMulti && picked.isNotEmpty()) {
                        menu.add(0, PICK_DONE, 0, "Done (${picked.size})")
                            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    }
                }
                is SearchScreen -> {
                    if (pickMulti && picked.isNotEmpty()) {
                        menu.add(0, PICK_DONE, 0, "Done (${picked.size})")
                            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    }
                }
            }
            return true
        }
        when (val view = (top.view as? Home)?.grid ?: top.view) {
            is Viewer -> {
                menu.add(0, SHARE, 0, "Share").setIcon(R.drawable.ic_share).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, EDIT, 0, "Edit").setIcon(R.drawable.ic_edit).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                if ((view.media?.id ?: -1) >= 0) {
                    menu.add(0, MOVE, 0, "Move").setIcon(R.drawable.ic_move).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, DELETE, 0, "Delete").setIcon(R.drawable.ic_delete).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                if (!view.source.trashedOnly && view.media?.let { versions.has(it.id) } == true) {
                    menu.add(0, UNDO_EDIT, 0, "Undo edit").setIcon(R.drawable.ic_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
            }
            is Grid -> {
                if (view.source?.trashedOnly != true) {
                    menu.add(0, SEARCH, 0, "Search").setIcon(R.drawable.ic_search).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                if (undoStack.isNotEmpty()) menu.add(0, UNDO, 0, "Undo").setIcon(R.drawable.ic_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                if (redoStack.isNotEmpty()) menu.add(0, REDO, 0, "Redo").setIcon(R.drawable.ic_redo).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, SELECT_ALL, 0, "Select all")
                if (view.source?.trashedOnly == true) {
                    menu.add(0, EMPTY_TRASH, 0, "Empty trash")
                } else {
                    if (top.parent != null && (top.folder != null || (top.view as Home).grid.source == null)) menu.add(0, NEW_FOLDER, 0, "New folder")
                    top.folder?.let { folder ->
                        menu.add(0, PIN, 0, if (isPinned(folder.path)) "Unpin folder" else "Pin folder")
                        if (canHide(folder)) menu.add(0, HIDE, 0, if (isHidden(folder.path)) "Unhide folder" else "Hide folder")
                        menu.add(0, RENAME_FOLDER, 0, "Rename folder")
                        menu.add(0, MOVE_FOLDER, 0, "Move folder")
                        menu.add(0, DELETE_FOLDER, 0, "Delete folder")
                    }
                    menu.add(0, TRASH, 0, "Trash")
                }
                menu.add(0, SETTINGS, 0, "Settings")
            }
            is VideoEditor -> {
                menu.add(0, VIDEO_SAVE, 0, "Save").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                if (view.media.path.isNotEmpty()) menu.add(0, VIDEO_REPLACE, 0, "Replace original")
            }
            is SearchScreen -> {
                if (undoStack.isNotEmpty()) menu.add(0, UNDO, 0, "Undo").setIcon(R.drawable.ic_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                if (redoStack.isNotEmpty()) menu.add(0, REDO, 0, "Redo").setIcon(R.drawable.ic_redo).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, SELECT_ALL, 0, "Select all")
                menu.add(0, SETTINGS, 0, "Settings")
            }
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> pop()
            SEARCH -> openSearch()
            PICK_TOGGLE -> (stack.lastOrNull()?.view as? Viewer)?.media?.let(::togglePick)
            VIDEO_SAVE -> (stack.lastOrNull()?.view as? VideoEditor)?.let { saveEditedVideo(it, replace = false) }
            VIDEO_REPLACE -> (stack.lastOrNull()?.view as? VideoEditor)?.let { saveEditedVideo(it, replace = true) }
            PICK_DONE -> {
                val viewer = stack.lastOrNull()?.view as? Viewer
                if (!pickMulti && viewer?.media != null) finishPick(listOf(viewer.media!!))
                else finishPick(picked.values.toList())
            }
            SETTINGS -> push(Screen(settingsView(), "Settings"))
            UNDO -> doUndo()
            UNDO_EDIT -> (stack.last().view as? Viewer)?.media?.let(::undoEdit)
            REDO -> doRedo()
            TRASH -> openTrash()
            EMPTY_TRASH -> activeGrid()?.source?.let(::emptyTrash)
            SELECT_ALL -> activeGrid()?.selectAll()
            NEW_FOLDER -> stack.last().parent?.let(::createFolder)
            HIDE -> stack.last().folder?.let { folder ->
                pop()
                folderAction(HIDE, folder)
            }
            PIN -> stack.last().folder?.let { folder ->
                folderAction(PIN, folder)
                invalidateOptionsMenu()
            }
            RENAME_FOLDER -> stack.last().folder?.let { folder ->
                val screen = stack.last()
                renameFolder(folder) { if (stack.lastOrNull() === screen) pop() }
            }
            MOVE_FOLDER -> stack.last().folder?.let { folder ->
                val screen = stack.last()
                chooseFolder(emptyList(), listOf(folder)) { if (stack.lastOrNull() === screen) pop() }
            }
            DELETE_FOLDER -> stack.last().folder?.let { folder ->
                val screen = stack.last()
                delete(emptyList(), listOf(folder)) { if (stack.lastOrNull() === screen) pop() }
            }
            SHARE, EDIT, MOVE, DELETE -> act(item.itemId, listOfNotNull((stack.last().view as? Viewer)?.media))
            else -> return false
        }
        return true
    }

    private inner class SearchScreen(private val includeHidden: Boolean) : LinearLayout(this@MainActivity) {
        var query = ""
            private set
        private var seq = 0
        private var signal: CancellationSignal? = null
        private var searching = false
        private var firstShow = true
        private val pending = Runnable { runRemote(query) }

        val grid: Grid = Grid({ matches(query, includeHidden) }, null)
        private val clearBtn: TextView
        private val status: TextView
        private val input: EditText

        init {
            orientation = VERTICAL

            val barBg = GradientDrawable().apply {
                setColor(0xFF222222.toInt())
                cornerRadius = dp(12).toFloat()
            }
            input = EditText(context).apply {
                hint = "Search folders and photos"
                setTextColor(Color.WHITE)
                setHintTextColor(0x99FFFFFF.toInt())
                background = null
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setPadding(dp(14), dp(10), dp(8), dp(10))
                setOnEditorActionListener { _, actionId, event ->
                    if (actionId == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                        removeCallbacks(pending)
                        hideKeyboard()
                        if (query.isNotEmpty()) runRemote(query)
                        true
                    } else {
                        false
                    }
                }
            }
            clearBtn = TextView(context).apply {
                text = "✕"
                textSize = 16f
                setTextColor(0xCCFFFFFF.toInt())
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(14), dp(8))
                visibility = GONE
                setOnClickListener {
                    input.setText("")
                    focusInput()
                }
            }
            val bar = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = barBg
                addView(input, LayoutParams(0, -2, 1f))
                addView(clearBtn, LayoutParams(-2, -2))
            }
            addView(bar, LayoutParams(-1, -2).apply { setMargins(dp(12), dp(8), dp(12), dp(8)) })

            status = TextView(context).apply {
                setTextColor(0x99FFFFFF.toInt())
                textSize = 13f
                setPadding(dp(16), dp(2), dp(16), dp(8))
                visibility = GONE
            }
            addView(status, LayoutParams(-1, -2))
            addView(grid, LayoutParams(-1, 0, 1f))

            input.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable) {
                    val next = s.toString().trim()
                    clearBtn.visibility = if (s.isEmpty()) GONE else VISIBLE
                    if (next == query) return
                    query = next
                    removeCallbacks(pending)
                    signal?.cancel()
                    grid.refresh()
                    if (query.isEmpty()) {
                        seq++
                        searching = false
                        grid.source = null
                        updateStatus()
                    } else {
                        searching = true
                        updateStatus()
                        postDelayed(pending, 350)
                    }
                }
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            })
        }

        fun onShown() {
            if (firstShow) {
                firstShow = false
                focusInput()
            } else {
                input.clearFocus()
            }
        }

        fun focusInput() {
            input.requestFocus()
            input.setSelection(input.text.length)
            input.post {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        fun cancel() {
            removeCallbacks(pending)
            signal?.cancel()
        }

        private fun runRemote(text: String) {
            val mySeq = ++seq
            signal?.cancel()
            val sig = CancellationSignal().also { signal = it }
            searching = true
            updateStatus()
            runIo {
                val byFile = rows.byFile()
                val ids = runCatching { immichPaths(contentResolver, text, sig) }.getOrDefault(emptyList())
                    .mapNotNull { byFile.match(it)?.id }.distinct()
                runOnUiThread {
                    if (isDestroyed || mySeq != seq) return@runOnUiThread
                    searching = false
                    grid.source = if (ids.isEmpty()) null else Source(
                        if (includeHidden) pickMediaFilter else visibleSelection(),
                        if (includeHidden) null else visibleArgs(),
                        ids,
                    )
                    updateStatus()
                }
            }
        }

        fun updateStatus() {
            val hasResults = grid.adapter.count > 0
            when {
                query.isEmpty() -> status.visibility = GONE
                searching -> {
                    status.text = "Searching…"
                    status.visibility = VISIBLE
                }
                !hasResults -> {
                    status.text = "No matches"
                    status.visibility = VISIBLE
                }
                else -> status.visibility = GONE
            }
        }
    }

    private fun settingsView() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (!moduleEnabled) {
            addView(TextView(context).apply {
                text = "Enable Veil in Vector for MediaProvider, then reopen it."
                setPadding(dp(16), dp(12), dp(16), dp(12))
            })
        }
        val immich = immich()
        for ((key, label, variation) in listOf(
            Triple(KEY_SERVER, "Immich server URL", InputType.TYPE_TEXT_VARIATION_URI),
            Triple(KEY_API_KEY, "Immich API key", InputType.TYPE_TEXT_VARIATION_PASSWORD),
        )) {
            addView(EditText(context).apply {
                hint = label
                inputType = InputType.TYPE_CLASS_TEXT or variation
                setText(immich.getProperty(key))
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable) = saveImmich(key, s.toString().trim())
                    override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
                })
            }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(8), dp(12), 0) })
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // Grid

    /** A folder's name and count, with its parent's name when another tile has the same name. */
    private fun label(folder: Folder, ambiguous: Boolean): CharSequence = when (folder) {
        hiddenEntry -> "Hidden"
        else -> SpannableStringBuilder(
            when {
                ambiguous && folder.parent.isNotEmpty() -> folder.parent.trimEnd('/').substringAfterLast('/') + "/" + folder.name
                else -> folder.name
            },
        ).append('\n').apply {
            val start = length
            append(folder.count.toString())
            setSpan(RelativeSizeSpan(0.8f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(0xB3FFFFFF.toInt()), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /**
     * The media of a folder and all its subfolders beside the list of those subfolders, switched by swiping or from
     * [tabs]. Without subfolders only the media shows, and only the list when it has room for everything in the folder
     * at [own], except on the main screen and in Hidden, which are [main].
     */
    private inner class Home(
        title: String,
        folderTiles: () -> List<Folder>,
        private val media: () -> Source,
        own: () -> String?,
        start: Int = 0,
        private val main: Boolean = false,
    ) : FrameLayout(this@MainActivity) {
        val pages = listOf(Grid({ emptyList() }, media()), Grid(folderTiles, null, own))
        private val only get() = if (main) null else if (pages[1].tiles.isEmpty()) 0 else if (pages[1].complete) 1 else null
        private var page = only ?: start
        val grid get() = pages[page]
        private val labels = listOf(title, "Folders").mapIndexed { i, name ->
            TextView(context).apply {
                text = name
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                maxWidth = dp(160)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { settle(only ?: i) }
            }
        }
        val tabs = LinearLayout(context).apply { labels.forEach { addView(it, LinearLayout.LayoutParams(-2, -1)) } }

        // The page at the left edge, fractional while swiping.
        private var position = page.toFloat()
        private var dragStart = 0f
        private var downX = 0f
        private var downY = 0f
        private var settling: ValueAnimator? = null
        private var velocity: VelocityTracker? = null
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val flingSpeed = dp(300)

        init {
            pages.forEach { addView(it) }
            showTabs()
        }

        private fun showTabs() {
            labels[1].visibility = if (only != null) GONE else VISIBLE
            place()
        }

        fun refresh() {
            pages.forEach { it.refresh() }
            showTabs()
            only?.let { if (it != page) settle(it) }
        }

        /** Follows changes to which folders are hidden. */
        fun updateSource() {
            val fresh = media()
            if (!pages[0].source?.args.contentEquals(fresh.args)) pages[0].source = fresh
        }

        private fun place() = pages.forEachIndexed { i, view ->
            val distance = i - position
            view.translationX = distance * width
            view.visibility = if (abs(distance) < 1) VISIBLE else INVISIBLE
            labels[i].alpha = if (only != null) 1f else 1 - 0.5f * abs(distance)
        }

        /** Whether there's a page to the right for 1, or to the left for -1. */
        fun canTurn(direction: Int) = only == null && page + direction in pages.indices

        fun turn(direction: Int) = settle(page + direction)

        private fun settle(target: Int) {
            if (target != page) {
                grid.mode?.finish()
                page = target
                invalidateOptionsMenu()
            }
            settling?.cancel()
            settling = ValueAnimator.ofFloat(position, target.toFloat()).apply {
                duration = 220
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    position = it.animatedValue as Float
                    place()
                }
                start()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            place()
            // How many folders fit open depends on the size.
            post(::refresh)
        }

        // Also makes the scrollbar wait for a drag, so taps on its handle reach the photo under it.
        override fun shouldDelayChildPressedState() = true

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) velocity = VelocityTracker.obtain()
            velocity?.addMovement(ev)
            val handled = super.dispatchTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                velocity?.recycle()
                velocity = null
            }
            return handled
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    if (only != null || grid.mode != null || abs(dx) < slop || abs(dx) < abs(ev.y - downY) * 1.5f) return false
                    settling?.cancel()
                    downX = ev.x
                    dragStart = position
                    return true
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    position = (dragStart - (ev.x - downX) / width).coerceIn(0f, 1f)
                    place()
                }
                MotionEvent.ACTION_UP -> {
                    val speed = velocity?.run {
                        computeCurrentVelocity(1000)
                        xVelocity
                    } ?: 0f
                    settle(if (abs(speed) > flingSpeed) (if (speed < 0) 1 else 0) else position.roundToInt())
                }
                MotionEvent.ACTION_CANCEL -> settle(page)
            }
            return true
        }
    }

    /**
     * Moves [media] or [folders] by dragging them onto a folder. Holding over a folder opens it, holding at a side of
     * the screen turns the page or goes back, and the list scrolls near its top and bottom.
     */
    private inner class Drag(private val media: List<Media>, private val folders: List<Folder>) : View.OnDragListener {
        private val origin = stack.last()
        private var x = Float.NaN
        private var y = 0f
        private var startX = 0f
        private var startY = 0f
        private var moved = false

        // Edges only count after leaving them, so a drag can start there and doesn't turn several pages at once.
        private var edgesReady = false
        private var target: String? = null
        private var held: Any? = null
        private var lit: Grid? = null

        private val hold = Runnable {
            when (val spot = held) {
                is Folder -> open(spot)
                is Int -> (stack.last().view as? Home)?.takeIf { it.canTurn(spot) }?.turn(spot) ?: pop()
            }
            edgesReady = false
            // Letting go as a folder opens drops into it.
            val opened = (held as? Folder)?.path
            held = null
            aim(opened?.takeIf { accepts(it, direct = true) })
            mainHandler.postDelayed(settled, 300)
        }
        private val settled = Runnable { update() }
        private val scroll = object : Runnable {
            override fun run() {
                val grid = activeGrid() ?: return
                val edge = dp(72)
                val top = y - top(grid)
                when {
                    top < grid.paddingTop + edge -> grid.scrollListBy(-dp(10))
                    top > grid.height - grid.paddingBottom - edge -> grid.scrollListBy(dp(10))
                    else -> return
                }
                update()
            }
        }

        private lateinit var cards: Cards

        /** Picks up the selection of [grid] at [view], with the finger at a point in the window. */
        fun start(grid: Grid, view: View, fingerX: Float, fingerY: Float) {
            holder.setOnDragListener(this)
            if (!holder.startDragAndDrop(null, NoShadow(), null, 0)) return holder.setOnDragListener(null)
            cards = Cards(grid, view, media.size + folders.size, fingerX, fingerY)
            grid.lifted = true
        }

        override fun onDrag(v: View, event: DragEvent): Boolean {
            when (event.action) {
                DragEvent.ACTION_DRAG_LOCATION -> {
                    if (x.isNaN()) {
                        startX = event.x
                        startY = event.y
                    }
                    x = event.x
                    y = event.y
                    val origin = IntArray(2).also(holder::getLocationInWindow)
                    cards.follow(x + origin[0], y + origin[1])
                    if (abs(x - startX) + abs(y - startY) > dp(24)) moved = true
                    if (moved) update()
                }
                DragEvent.ACTION_DRAG_EXITED -> stop()
                DragEvent.ACTION_DROP -> {
                    val path = target
                    stop()
                    cards.finish(dropped = path != null)
                    if (path != null) {
                        for (screen in stack) activeGrid(screen.view)?.mode?.finish()
                        if (folders.isEmpty()) move(media, path) else moveFolders(folders, path)
                    }
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    stop()
                    cards.finish(dropped = false)
                    holder.setOnDragListener(null)
                }
            }
            return true
        }

        private fun top(grid: Grid) = IntArray(2).also(grid::getLocationInWindow)[1] - IntArray(2).also(holder::getLocationInWindow)[1]

        private fun update() {
            val grid = activeGrid() ?: return stop()
            val side = if (x < dp(24)) -1 else if (x > holder.width - dp(24)) 1 else 0
            if (side == 0) edgesReady = true
            val turns = side != 0 && edgesReady &&
                ((stack.last().view as? Home)?.canTurn(side) == true || side < 0 && stack.size > 1)
            val over = if (turns) null else grid.folderAt(x, y - top(grid))
            val folder = over?.second?.takeIf { f -> folders.none { f.path.isUnder(it.path) } }

            val spot: Any? = if (turns) side else folder
            if (spot != held) {
                mainHandler.removeCallbacks(hold)
                held = spot
                if (spot != null) mainHandler.postDelayed(hold, 800)
            }
            // Dropping between photos only means the open folder after going there.
            val path = over?.first ?: stack.last().folder?.path?.takeIf { !turns && stack.last() !== origin }
            aim(path?.takeIf { accepts(it, direct = over == null || folder != null) }, grid)
            holder.removeCallbacks(scroll)
            holder.postOnAnimation(scroll)
        }

        /** Whether dropping into [path] would move anything. Photos listed under a folder already count as in it unless [direct]. */
        private fun accepts(path: String, direct: Boolean) = if (folders.isEmpty()) {
            media.any { if (direct) !it.path.equals(path, ignoreCase = true) else !it.path.isUnder(path) }
        } else {
            folders.none { path.isUnder(it.path) || path.equals(it.parent, ignoreCase = true) }
        }

        private fun aim(path: String?, grid: Grid? = null) {
            target = path
            if (lit !== grid) lit?.dropPath = null
            lit = grid
            grid?.dropPath = path
        }

        private fun stop() {
            mainHandler.removeCallbacks(hold)
            mainHandler.removeCallbacks(settled)
            holder.removeCallbacks(scroll)
            held = null
            target = null
            lit?.dropPath = null
        }
    }

    /** Replaces the system's drag image, which can't be animated, with [Cards]. */
    private class NoShadow : View.DragShadowBuilder() {
        override fun onProvideShadowMetrics(size: Point, touch: Point) = size.set(1, 1)
        override fun onDrawShadow(canvas: Canvas) {}
    }

    /**
     * The selection of [grid] gathering from its places into a stack of cards on the finger, with the [held] one in the
     * middle on top and the [count] of dragged items.
     */
    private inner class Cards(private val grid: Grid, held: View, private val count: Int, private var x: Float, private var y: Float) : View(this@MainActivity) {
        private inner class Card(val key: Any, view: View) {
            val width = if (view is TextView) min(view.width, view.layout.getLineWidth(0).toInt() + view.totalPaddingLeft + view.totalPaddingRight) else view.width
            val height = view.height
            var x = 0f
            var y = 0f

            // Whether it fades out where it is, without a place to return to.
            var lost = false
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            init {
                place(view)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                // Leaves out the selection's outline.
                val foreground = view.foreground
                view.foreground = null
                view.draw(Canvas(bitmap))
                view.foreground = foreground
                paint.shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }

            fun place(view: View) {
                val corner = IntArray(2).also(view::getLocationInWindow)
                x = corner[0] + width / 2f
                y = corner[1] + height / 2f
            }
        }

        private val cards = grid.selectedViews().entries.sortedBy { it.value === held }.map { (key, view) -> Card(key, view) }
        private val overlay = (window.decorView as ViewGroup).overlay
        private val radius = dp(10).toFloat()
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setShadowLayer(dp(6).toFloat(), 0f, dp(2).toFloat(), 0x80000000.toInt())
        }
        private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(18).toFloat()
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private var gathered = 0f
        private var size = 1f
        private var finished = false
        private val gather = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            addUpdateListener {
                gathered = it.animatedValue as Float
                invalidate()
            }
        }

        init {
            layout(0, 0, window.decorView.width, window.decorView.height)
            overlay.add(this)
            gather.start()
        }

        fun follow(x: Float, y: Float) {
            this.x = x
            this.y = y
            invalidate()
        }

        /** Shrinks the cards into the folder they were [dropped] on, or returns them to their places that are still on the screen. */
        fun finish(dropped: Boolean) {
            if (finished) return
            finished = true
            gather.cancel()
            if (dropped) {
                grid.lifted = false
            } else {
                val views = if (grid === activeGrid()) grid.selectedViews() else emptyMap()
                for (card in cards) views[card.key]?.let(card::place) ?: run { card.lost = true }
            }
            val start = gathered
            ValueAnimator.ofFloat(1f, 0f).apply {
                duration = if (dropped) 200 else 350
                addUpdateListener {
                    size = it.animatedValue as Float
                    if (dropped) alpha = size else gathered = start * size
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        overlay.remove(this@Cards)
                        grid.lifted = false
                    }
                })
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (finished && alpha < 1) canvas.scale(size, size, x, y)
            val depth = min(cards.lastIndex, 7)
            val spacing = if (depth > 0) min(dp(14), dp(40) / ((depth + 1) / 2)) else 0
            val border = dp(2) * gathered
            cards.forEachIndexed { i, card ->
                // Cards go behind the top one, left and right in turn, and those beyond the stack disappear behind it.
                val behind = cards.lastIndex - i
                val hidden = behind > depth
                if (hidden && gathered == 1f) return@forEachIndexed
                val side = if (hidden) 0 else (behind + 1) / 2 * (if (behind % 2 == 1) -1 else 1)
                val opacity = ((if (card.lost && finished) size else if (hidden) 1 - gathered else 1f) * 255).toInt()
                // Lost cards stay with the finger.
                val gathered = if (card.lost) 1f else gathered
                val scale = 1 - 0.3f * gathered
                canvas.save()
                canvas.translate(card.x + (x + side * spacing - card.x) * gathered, card.y + (y - card.y) * gathered)
                canvas.rotate(side * 5f * gathered)
                canvas.scale(scale, scale)
                canvas.translate(-card.width / 2f, -card.height / 2f)
                val w = card.width.toFloat()
                val h = card.height.toFloat()
                edge.alpha = opacity
                card.paint.alpha = opacity
                canvas.drawRoundRect(-border, -border, w + border, h + border, radius + border, radius + border, edge)
                canvas.drawRoundRect(0f, 0f, w, h, radius, radius, card.paint)
                if (behind == 0 && count > 1) {
                    badge.color = getColor(android.R.color.system_accent1_200)
                    badge.alpha = (opacity * this.gathered).toInt()
                    canvas.drawCircle(w - dp(6), dp(6).toFloat(), dp(18).toFloat(), badge)
                    badge.color = Color.BLACK
                    badge.alpha = (opacity * this.gathered).toInt()
                    canvas.drawText(count.toString(), w - dp(6), dp(6) - (badge.ascent() + badge.descent()) / 2, badge)
                }
                canvas.restore()
            }
        }
    }

    /** A line of a [Grid], either the [title] of a month or [folder] or a row of [count] tiles from [start]. */
    private class Line(val title: String?, val start: Int = 0, val count: Int = 0, val folder: Folder? = null)

    /** The [media] of the folder at [path], listed under its heading. */
    private class Group(val path: String, val media: List<Media>)

    /** The part of a [Grid] from [line] on, shown by name while dragging the scrollbar. */
    private class Section(val name: String, val line: Int) {
        override fun toString() = name
    }

    /**
     * Folder tiles followed by the media of a [Source], under a heading per month when they're sorted by date. Long
     * press selects a tile, dragging on from there selects a range, and long pressing a selected tile picks up
     * the selection. Swiping sideways while selecting covers a range too.
     * With [own], the smallest folders list their media under a heading instead, as far as that fits on the screen, and
     * the media directly in the folder at that path comes first if everything does.
     */
    private inner class Grid(
        private val folderTiles: () -> List<Folder>,
        source: Source?,
        private val own: (() -> String?)? = null,
    ) : ListView(this@MainActivity) {
        var source = source
            set(value) {
                field = value
                mode?.finish()
                value?.let(::loadMore)
                refresh()
            }
        var tiles: List<Folder> = emptyList()
            private set
        private var ambiguous: Set<String> = emptySet()
        private val entries = ArrayList<Any>()
        private var groups: List<Group> = emptyList()

        /** Whether everything in the folder at [own] is listed. */
        var complete = false
            private set
        private val selected = LinkedHashSet<Any>()
        var mode: ActionMode? = null

        /** The folder that a drag would drop into. */
        var dropPath: String? = null
            set(value) {
                if (field == value) return
                field = value
                tilesAdapter.notifyDataSetChanged()
            }

        /** Whether the selection is being dragged, which dims its tiles. */
        var lifted = false
            set(value) {
                field = value
                tilesAdapter.notifyDataSetChanged()
            }
        private var anchor = -1

        // The current touch selected a tile with a long press.
        private var pressed = false
        private var adding = true
        private var base: Set<Any> = emptySet()
        private var touchX = 0f
        private var touchY = 0f

        private val lines = ArrayList<Line>()
        private var months = emptyArray<Section>()
        private val sticky = heading().apply { layoutParams = LayoutParams(-1, -2) }

        private val tilesAdapter = object : BaseAdapter(), SectionIndexer {
            override fun getCount() = lines.size
            override fun getItem(position: Int) = lines[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(position: Int) = if (lines[position].title == null) 0 else 1
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = false
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val line = lines[position]
                if (line.title != null) return (convertView as? TextView ?: heading()).also { bindHeading(it, line) }
                return (convertView as? Row ?: Row()).also { it.bind(line) }
            }

            override fun getSections(): Array<out Any> = months
            override fun getPositionForSection(section: Int) = months.getOrNull(section)?.line ?: 0
            override fun getSectionForPosition(position: Int) = months.indexOfLast { it.line <= position }.coerceAtLeast(0)
        }

        private fun bindHeading(view: TextView, line: Line) {
            val folder = line.folder
            view.text = if (folder == null) line.title else SpannableStringBuilder(line.title).apply {
                val start = length
                append("  ${folder.count}  ›")
                setSpan(ForegroundColorSpan(0xB3FFFFFF.toInt()), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (folder != null && isPinned(folder.path)) R.drawable.ic_pin else 0, 0)
            view.setBackgroundColor(if (folder != null && (folder.path == dropPath || key(folder) in selected)) 0xFF404040.toInt() else 0xE6000000.toInt())
            view.setOnClickListener { if (folder != null) click(folder) }
            view.setOnLongClickListener { folder == null || longClick(it, folder) }
        }

        private inner class Row : LinearLayout(this@MainActivity) {
            private var line = Line(null)
            private val cells = List(COLUMNS) { i ->
                Tile().apply {
                    setOnClickListener { click(entries[line.start + i]) }
                    setOnLongClickListener { longClick(it, entries[line.start + i]) }
                }
            }

            init {
                cells.forEachIndexed { i, cell ->
                    addView(cell, LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = dp(2) })
                }
            }

            fun cells() = cells.take(line.count).mapIndexed { i, cell -> item(line.start + i) to cell }

            fun bind(line: Line) {
                this.line = line
                cells.forEachIndexed { i, cell ->
                    cell.visibility = if (i < line.count) VISIBLE else INVISIBLE
                    if (i >= line.count) return@forEachIndexed
                    cell.alpha = if (lifted && key(item(line.start + i)) in selected) 0.3f else 1f
                    when (val item = item(line.start + i)) {
                        is Folder -> cell.bind(item.cover, label(item, item.name.lowercase() in ambiguous), item.path == dropPath || !picking && key(item) in selected, isPinned(item.path))
                        is Media -> cell.bind(item, null, if (picking) item.id in picked else item.id in selected)
                    }
                }
            }
        }

        private val actions = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu) = true

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.clear()
                if (source?.trashedOnly == true) {
                    menu.add(0, RESTORE, 0, "Restore").setIcon(R.drawable.ic_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, DELETE, 0, "Delete forever").setIcon(R.drawable.ic_delete).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, SELECT_ALL, 0, "Select all").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                    return true
                }
                val folders = chosenFolders()
                val media = chosenMedia()
                if (folders.isEmpty()) {
                    menu.add(0, SHARE, 0, "Share").setIcon(R.drawable.ic_share).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, MOVE, 0, "Move").setIcon(R.drawable.ic_move).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                } else {
                    if (media.isEmpty()) {
                        menu.add(0, MOVE, 0, "Move").setIcon(R.drawable.ic_move).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    }
                    if (folders.size == 1 && selected.size == 1) {
                        val folder = folders[0]
                        val pin = pinned.indexOfFirst { it.equals(folder.path, ignoreCase = true) }
                        if (canHide(folder)) {
                            menu.add(0, HIDE, 0, if (isHidden(folder.path)) "Unhide" else "Hide")
                                .setIcon(R.drawable.ic_hide).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                        }
                        menu.add(0, PIN, 0, if (pin >= 0) "Unpin" else "Pin")
                            .setIcon(R.drawable.ic_pin).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                        if (pin > 0) menu.add(0, UP, 0, "Move up")
                        if (pin >= 0 && pin < pinned.size - 1) menu.add(0, DOWN, 0, "Move down")
                        menu.add(0, RENAME_FOLDER, 0, "Rename")
                    }
                }
                menu.add(0, DELETE, 0, "Delete").setIcon(R.drawable.ic_delete).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, SELECT_ALL, 0, "Select all").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (item.itemId == SELECT_ALL) {
                    selectAll()
                    return true
                }
                val media = chosenMedia()
                val folders = chosenFolders()
                if (source?.trashedOnly == true) {
                    when (item.itemId) {
                        RESTORE -> restoreFromTrash(media)
                        DELETE -> deleteForever(media)
                    }
                    mode.finish()
                    return true
                }
                when (item.itemId) {
                    SHARE -> act(item.itemId, media)
                    MOVE -> if (folders.isNotEmpty()) chooseFolder(emptyList(), folders) else chooseFolder(media)
                    RENAME_FOLDER -> renameFolder(folders[0])
                    DELETE -> delete(media, folders)
                    else -> folderAction(item.itemId, folders[0])
                }
                mode.finish()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                this@Grid.mode = null
                selected.clear()
                updateBack()
                tilesAdapter.notifyDataSetChanged()
            }
        }

        // Scrolls while a drag selection rests near the top or bottom edge.
        private val edgeScroll = object : Runnable {
            override fun run() {
                if (anchor < 0) return
                val edge = dp(72)
                val dy = when {
                    touchY < paddingTop + edge -> -dp(16)
                    touchY > height - paddingBottom - edge -> dp(16)
                    else -> return
                }
                scrollListBy(dy)
                extend()
                postOnAnimation(this)
            }
        }

        init {
            divider = null
            dividerHeight = dp(2)
            clipToPadding = false
            isFastScrollEnabled = true
            adapter = tilesAdapter
            source?.let(::loadMore)
            refresh()
        }

        private fun click(item: Any) {
            when {
                picking && item is Media -> if (pickMulti) togglePick(item) else finishPick(listOf(item))
                mode != null -> toggle(item)
                item is Folder -> open(item)
                item is Media -> view(item)
            }
        }

        private fun toggle(item: Any) {
            val key = key(item) ?: return
            if (!selected.remove(key)) selected.add(key)
            update()
        }

        private fun longClick(view: View, item: Any): Boolean {
            if (picking) {
                if (item is Media) view(item)
                return true
            }
            // Only what was already selected can be moved, so selecting never turns into a move.
            if (!selected.add(key(item) ?: return true)) {
                val media = chosenMedia()
                val folders = chosenFolders()
                if (source?.trashedOnly != true && media.isEmpty() != folders.isEmpty()) {
                    val origin = IntArray(2).also(::getLocationInWindow)
                    Drag(media, folders).start(this, view, origin[0] + touchX, origin[1] + touchY)
                }
                return true
            }
            pressed = true
            update()
            return true
        }

        /** The tiles and headings of the selection that are on the screen. */
        fun selectedViews(): Map<Any, View> = buildMap {
            for (i in 0 until childCount) {
                val view = getChildAt(i)
                if (view is Row) view.cells().forEach { (item, cell) -> key(item)?.let { put(it, cell) } }
                else lines[firstVisiblePosition + i].folder?.let(::key)?.let { put(it, view) }
            }
            keys.retainAll(selected)
        }

        /** The folder at a point while dragging: its path, and the folder itself on its tile or heading. */
        fun folderAt(x: Float, y: Float): Pair<String, Folder?>? {
            val line = if (y < paddingTop) null else lines.getOrNull(pointToPosition(x.toInt(), y.toInt()))
            if (line == null || line.title != null) return line?.folder?.let { it.path to it }
            return when (val item = entries.getOrNull(line.start + column(x)).takeIf { column(x) < line.count }) {
                hiddenEntry -> null
                is Folder -> item.path to item
                else -> groups.find { item in it.media }?.let { it.path to null }
            }
        }

        private fun column(x: Float) = (x * COLUMNS / width).toInt()

        private fun view(media: Media) {
            val shown = source ?: groups.first { media in it.media }.let { group ->
                folderSource(group.path, group.media.map { it.id }).apply {
                    items += group.media
                    more = false
                }
            }
            push(Screen(Viewer(this@MainActivity, shown, shown.items.indexOf(media)), hidden = stack.last().hidden))
        }

        /** Keeps the month at the top of the screen in view until the next one pushes it out. */
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            val top = (childCount - 1 downTo 0).firstOrNull { getChildAt(it).top <= paddingTop } ?: return
            val section = months.lastOrNull { it.line <= firstVisiblePosition + top } ?: return
            if (lines[section.line].title == null) return
            if (sticky.text != section.name || sticky.width != width) {
                sticky.text = section.name
                sticky.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
                sticky.layout(0, 0, width, sticky.measuredHeight)
            }
            val next = (top + 1 until childCount).map(::getChildAt).firstOrNull { it is TextView }
            canvas.save()
            canvas.translate(0f, min(paddingTop, (next?.top ?: height) - sticky.height).toFloat())
            sticky.draw(canvas)
            canvas.restore()
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                touchX = ev.x
                touchY = ev.y
                pressed = false
            }
            return startRange(ev) || super.onInterceptTouchEvent(ev)
        }

        /** Dragging on from a long press selects a range, and so does swiping sideways while selecting. */
        private fun startRange(ev: MotionEvent): Boolean {
            if (mode == null || ev.actionMasked != MotionEvent.ACTION_MOVE) return false
            val dx = abs(ev.x - touchX)
            val dy = abs(ev.y - touchY)
            if (max(dx, dy) <= ViewConfiguration.get(context).scaledTouchSlop || !pressed && dx <= dy) return false
            anchor = positionAt(touchX, touchY)
            if (anchor < 0) return false
            adding = pressed || key(entries[anchor]) !in selected
            base = HashSet(selected)
            return true
        }

        private fun positionAt(x: Float, y: Float): Int {
            val line = lines.getOrNull(pointToPosition(x.toInt(), y.toInt()))
            return if (line == null || line.title != null) -1 else line.start + column(x).coerceIn(0, line.count - 1)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            // Selecting a tile lays the list out again, which takes the touch from the tile and sends the rest of it here.
            if (anchor < 0 && !(pressed && startRange(ev))) return super.onTouchEvent(ev)
            touchX = ev.x
            touchY = ev.y
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    extend()
                    removeCallbacks(edgeScroll)
                    postOnAnimation(edgeScroll)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    anchor = -1
                    removeCallbacks(edgeScroll)
                    // Ends the list's own gesture without a click.
                    super.onTouchEvent(MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL })
                }
            }
            return true
        }

        private fun extend() {
            val position = positionAt(touchX, touchY)
            if (position < 0 || anchor < 0) return
            selected.clear()
            selected.addAll(base)
            for (p in min(anchor, position)..max(anchor, position)) {
                val key = key(item(p)) ?: continue
                if (adding) selected.add(key) else selected.remove(key)
            }
            update()
        }

        private fun update() {
            if (selected.isEmpty()) {
                mode?.finish()
            } else {
                val current = mode ?: startActionMode(actions)?.also {
                    mode = it
                    updateBack()
                }
                current?.title = selected.size.toString()
                current?.invalidate()
            }
            tilesAdapter.notifyDataSetChanged()
        }

        private fun key(item: Any): Any? = when (item) {
            is Media -> item.id
            hiddenEntry -> null
            is Folder -> item.path.lowercase()
            else -> null
        }

        fun selectAll() {
            val src = source
            if (src != null && src.more) {
                val gen = ++src.generation
                src.loading = true
                runIo {
                    val allItems = runCatching { src.fetchAll(contentResolver) }.getOrNull()
                    runOnUiThread {
                        if (gen != src.generation) return@runOnUiThread
                        if (allItems != null) {
                            src.items.clear()
                            src.items += allItems
                            src.loading = false
                            src.more = false
                            refresh()
                        }
                        toggleSelectAllLoaded()
                    }
                }
            } else {
                toggleSelectAllLoaded()
            }
        }

        private fun toggleSelectAllLoaded() {
            val allKeys = ArrayList<Any>()
            // A selected folder already covers the media listed under it.
            for (item in if (own != null && !complete) tiles else entries) key(item)?.let { allKeys += it }
            if (allKeys.isEmpty()) return
            if (selected.size >= allKeys.size && allKeys.all { it in selected }) {
                selected.clear()
            } else {
                selected.addAll(allKeys)
            }
            update()
        }

        private fun chosenMedia() = entries.filterIsInstance<Media>().filter { it.id in selected }

        private fun chosenFolders() = tiles.filter { key(it) in selected }

        fun item(position: Int): Any = entries[position]

        fun refresh() {
            tiles = folderTiles()
            ambiguous = tiles.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys
            layoutLines()
            tilesAdapter.notifyDataSetChanged()
        }

        private fun tileLines(from: Int, to: Int) {
            for (start in from until to step COLUMNS) lines += Line(null, start, min(COLUMNS, to - start))
        }

        private fun layoutLines() {
            lines.clear()
            entries.clear()
            if (own != null) return layoutFolders(own.invoke())
            val found = ArrayList<Section>()
            val items = source?.items.orEmpty()
            entries.addAll(tiles)
            entries.addAll(items)
            if (source?.dated == true) {
                if (tiles.isNotEmpty()) found += Section("Folders", 0)
                tileLines(0, tiles.size)
                val zone = ZoneId.systemDefault()
                var i = 0
                while (i < items.size) {
                    val month = Instant.ofEpochMilli(items[i].date).atZone(zone).toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
                    val from = month.toInstant().toEpochMilli()
                    val first = i
                    while (i < items.size && items[i].date >= from) i++
                    val title = monthFormat.format(month)
                    found += Section(title, lines.size)
                    lines += Line(title)
                    tileLines(tiles.size + first, tiles.size + i)
                }
            } else {
                tileLines(0, tiles.size + items.size)
            }
            months = found.toTypedArray()
        }

        private fun layoutFolders(path: String?) {
            val tile = resources.displayMetrics.widthPixels / COLUMNS + dp(2)
            val room = windowManager.currentWindowMetrics.bounds.height() - bars.top - bars.bottom - dp(8)
            fun tilesHeight(count: Int) = (count + COLUMNS - 1) / COLUMNS * tile
            fun groupHeight(count: Int) = dp(48) + tilesHeight(count)
            val filled = tiles.filter { it.count > 0 && it !== hiddenEntry }.sortedBy { it.count }

            /** The folders that fit open, smallest first, next to the tiles of the others and something [used] high. */
            fun fitting(used: Int): Set<Folder> {
                val fit = HashSet<Folder>()
                var height = used
                for (folder in filled) {
                    height += groupHeight(folder.count)
                    if (height + tilesHeight(tiles.size - fit.size - 1) > room) break
                    fit += folder
                }
                return fit
            }

            val direct = if (path == null) emptyList() else rows.filter { it.path.equals(path, ignoreCase = true) }
            var open = fitting(if (direct.isEmpty()) 0 else groupHeight(direct.size))
            complete = path != null && filled.isNotEmpty() && open.size == filled.size && hiddenEntry !in tiles
            if (!complete) open = fitting(0)

            entries.addAll(tiles.filter { it !in open })
            tileLines(0, entries.size)
            val found = ArrayList<Group>()
            fun group(path: String, folder: Folder?, media: List<Media>) {
                lines += Line(Folder(path).name, folder = folder)
                val start = entries.size
                entries.addAll(media)
                tileLines(start, entries.size)
                found += Group(path, media)
            }
            if (complete && direct.isNotEmpty()) group(path!!, null, direct)
            for (folder in tiles) if (folder in open) group(folder.path, folder, rows.filter { shows(folder.path, it) })
            groups = found
        }
    }

    private val monthFormat by lazy {
        val locale = Locale.getDefault()
        DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "LLLLyyyy"), locale)
    }

    private fun heading() = TextView(this).apply {
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        setBackgroundColor(0xE6000000.toInt())
        setPadding(dp(12), dp(14), dp(12), dp(10))
    }

    private inner class Tile : FrameLayout(this@MainActivity) {
        private val selection = GradientDrawable().apply {
            setColor(0x40FFFFFF)
            setStroke(dp(3), getColor(android.R.color.system_accent1_200))
        }
        private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val label = TextView(context).apply {
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(16), dp(8), dp(6))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB0000000.toInt(), 0))
            maxLines = 3
        }
        private val play = TextView(context).apply {
            text = "▶"
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        private val pinBadge = ImageView(context).apply {
            setImageResource(R.drawable.ic_pin)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = GONE
        }
        private val ripple = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).run { getDrawable(0).also { recycle() } }
        private var media: Media? = null
        private var signal: CancellationSignal? = null

        init {
            setBackgroundColor(0xFF1A1A1A.toInt())
            addView(image, LayoutParams(-1, -1))
            addView(label, LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(play, LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
            addView(pinBadge, LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)

        fun bind(item: Media?, text: CharSequence?, checked: Boolean, pinnedTile: Boolean = false) {
            label.text = text
            label.visibility = if (text == null) GONE else VISIBLE
            play.visibility = if (text == null && item?.video == true) VISIBLE else GONE
            pinBadge.visibility = if (text != null && pinnedTile) VISIBLE else GONE
            foreground = if (checked) selection else ripple
            if (item?.uri == media?.uri && item?.version == media?.version) return
            media = item
            signal?.cancel()
            image.animate().cancel()
            val cached = item?.let { thumbs.get(it.version) }
            image.alpha = 1f
            image.setImageBitmap(cached)
            if (item == null || cached != null) return
            val s = CancellationSignal().also { signal = it }
            if (isDestroyed || thumbIo.isShutdown) return
            try { thumbIo.execute {
                if (s.isCanceled) return@execute
                val bitmap = try {
                    contentResolver.loadThumbnail(item.uri, Size(thumbSize, thumbSize), s)
                } catch (_: Throwable) {
                    null
                } ?: return@execute
                thumbs.put(item.version, bitmap)
                image.post {
                    if (media?.version == item.version) {
                        image.alpha = 0f
                        image.setImageBitmap(bitmap)
                        image.animate().alpha(1f).setDuration(120).start()
                    }
                }
            } } catch (_: RejectedExecutionException) {}
        }
    }
}
