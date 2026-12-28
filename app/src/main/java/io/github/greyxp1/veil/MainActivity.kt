package io.github.greyxp1.veil

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.ContextThemeWrapper
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SectionIndexer
import android.widget.TextView
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.widget.doAfterTextChanged
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.exifinterface.media.ExifInterface
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingtoolbar.FloatingToolbarLayout
import com.google.android.material.listitem.ListItemLayout
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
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
import com.google.android.material.R as M

private const val PAGE = 120
private const val COLUMNS = 4

/** The space around tiles, in dp. */
private const val GAP = 4

/** How long a message offers to undo something. */
private const val UNDO_MS = 5000

/** The height of the app bar, in dp. */
private const val APP_BAR = 64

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
private const val SIMILAR = 27
private const val PHOTO_UNDO = 28
private const val PHOTO_REDO = 29
private const val PHOTO_SAVE = 30
private const val PHOTO_COPY = 31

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

class MainActivity : AppCompatActivity() {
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
    private lateinit var root: FrameLayout
    private lateinit var toolbar: MaterialToolbar
    private var toolbarDark = false
    /** Holds the floating toolbar, and stays in place while that slides in so the snackbar can sit above it. */
    private var actions: FrameLayout? = null
    private var snackbar: Snackbar? = null

    /** The topmost of the controls at the bottom of the screen, which the snackbar sits above. */
    private val bannerAnchor get() = (stack.lastOrNull()?.view as? Viewer)?.playback ?: actions
    private var shownActions: List<Action> = emptyList()

    /** Whether the toolbars show over an open photo or video. */
    var chrome = true
        private set

    /** Colours for views over photos and videos, which stay dark. */
    val dark by lazy { ContextThemeWrapper(this, R.style.Theme_Dark) }

    /** The system bars, with the app bar as part of the top one. */
    private var bars = Insets.NONE
    val bottomInset get() = bars.bottom
    private var thumbSize = 0
    private val backCallback = object : OnBackAnimationCallback {
        private var peeked: View? = null

        override fun onBackStarted(event: BackEvent) {
            val top = stack.last()
            if (stack.size < 2 || (top.view as? Viewer)?.infoOpen == true || activeGrid()?.selecting == true) return
            peeked = top.view
            val below = stack[stack.size - 2].view
            below.alpha = 1f
            holder.addView(below, 0)
            top.view.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp(28).toFloat())
            }
            top.view.clipToOutline = true
            if (top.view.background == null) top.view.setBackgroundColor(color(android.R.attr.colorBackground))
        }

        override fun onBackProgressed(event: BackEvent) {
            val view = peeked ?: return
            val side = if (event.swipeEdge == BackEvent.EDGE_LEFT) 1 else -1
            view.scaleX = 1 - 0.1f * event.progress
            view.scaleY = view.scaleX
            view.translationX = side * dp(16) * event.progress
        }

        override fun onBackCancelled() {
            val view = peeked ?: return
            peeked = null
            view.animate().scaleX(1f).scaleY(1f).translationX(0f).setDuration(150).withEndAction {
                view.clipToOutline = false
                if (stack.lastOrNull()?.view === view) while (holder.childCount > 1) holder.removeViewAt(0)
            }.start()
        }

        override fun onBackInvoked() {
            peeked = null
            back()
        }
    }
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
        super.onCreate(savedInstanceState)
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
        root = FrameLayout(this).apply {
            addView(holder)
            setOnApplyWindowInsetsListener { _, insets ->
                val system = insets.getInsets(WindowInsets.Type.systemBars())
                bars = Insets.of(system.left, system.top + dp(APP_BAR), system.right, system.bottom)
                layoutToolbar()
                pad()
                insets
            }
        }
        showToolbar(dark = false)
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
            layoutInflater.inflate(R.layout.access, holder).findViewById<View>(R.id.allow).setOnClickListener { requestAccess() }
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
        runIo { runCatching { IndexJob.hurry(this) }.onFailure { Log.w("Veil", "Preparing photo search failed", it) } }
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
                if (isDestroyed) return@runOnUiThread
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
                (screen.view as? VideoEditor)?.stop()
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
        push(Screen(Grid({ emptyList() }, src, empty = "Trash is empty"), "Trash"))
    }

    private fun findSimilar(viewer: Viewer) {
        val media = viewer.media ?: return
        runIo {
            val ids = runCatching { PhotoIndex.get(this).similar(media.id) }.onFailure { Log.w("Veil", "Finding similar photos failed", it) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || stack.lastOrNull()?.view !== viewer) return@runOnUiThread
                if (ids == null) return@runOnUiThread toast("Not ready for photo search yet")
                val secret = stack.any { it.hidden }
                val source = Source(if (secret) MEDIA else visibleSelection(), if (secret) null else visibleArgs(), ids)
                viewer.stop()
                push(Screen(Grid({ emptyList() }, source, empty = "Nothing similar"), "Similar", hidden = secret))
            }
        }
    }

    private fun restoreFromTrash(items: List<Media>) {
        val ids = items.mapTo(HashSet()) { it.id }
        preview(trash = true) { m -> m.takeIf { it.id !in ids } }
        Ops.run {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 0) }
            val ok = items.count { m -> runCatching { contentResolver.update(m.uri, values, null, null) > 0 }.getOrDefault(false) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (ok < items.size) toast("Couldn't restore some files")
                reload()
            }
        }
    }

    private fun deleteForever(items: List<Media>) {
        if (items.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setMessage("Permanently delete ${count(items.size)}?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val ids = items.mapTo(HashSet()) { it.id }
                preview(trash = true) { m -> m.takeIf { it.id !in ids } }
                Ops.run {
                    val ok = items.count { m -> runCatching { contentResolver.delete(m.uri, null, null) > 0 }.getOrDefault(false) }
                    sweep(items.map { it.path })
                    for (id in ids) versions.forget(id)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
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
            if (isDestroyed || isFinishing) return@runOnUiThread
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
        val form = form()
        val name = field(form, "Name")
        MaterialAlertDialogBuilder(this)
            .setTitle("New folder")
            .setView(form)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val path = parent + name.value.trim('/') + "/"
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
                runOnUiThread { if (!isDestroyed && generation == indexGeneration) closeRemoved() }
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
                    if (!same) changed() else activeGrid()?.invalidate()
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
        val top = stack.last()
        val source = (top.view as? Viewer)?.source ?: activeGrid()?.source
        if (media.id >= 0 && media.editablePhoto && source?.trashedOnly != true) {
            push(Screen(PhotoEditor(this, media), title = "Edit photo", hidden = top.hidden))
        } else editExternally(media)
    }

    private fun editExternally(media: Media) {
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
        MaterialAlertDialogBuilder(this)
            .setMessage("Undo the last edit to this ${if (media.video) "video" else "photo"}?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Undo") { _, _ ->
                (stack.lastOrNull()?.view as? Viewer)?.stop()
                val file = File(storage, media.path + media.name)
                val busy = BusyProgress("Undoing edit…")
                Ops.run {
                    val result = runCatching { versions.undo(media.id, file) }.onFailure { Log.w("Veil", "Undoing the edit of $file failed", it) }
                    val restored = result.getOrNull()
                    if (restored != null) {
                        scanPaths(listOf(file.path, restored.path))
                        queryMedia(contentResolver, "relative_path = ? AND _display_name = ?", arrayOf(media.path, restored.name))
                            .firstOrNull()?.let { versions.move(media.id, it.id) }
                    }
                    busy.dismiss()
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        toast(if (result.isFailure) "Couldn't undo the edit" else if (restored == null) "Nothing to undo" else "Undid edit")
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

    private fun saveVideo(editor: VideoEditor, replace: Boolean) {
        editor.stop()
        saveEdited(editor, editor.media, replace, "mp4", editor::saveTo)
    }

    private fun savePhoto(editor: PhotoEditor, replace: Boolean) {
        val media = editor.media
        val extension = if (media.writableExif) media.name.substringAfterLast('.', "jpg") else "jpg"
        saveEdited(editor, media, replace, extension) { out, _ -> editor.saveTo(out, File(storage, media.path + media.name)) }
    }

    /** Writes what [editor] did to [media] over the original, or to a copy with [extension] next to it. */
    private fun saveEdited(editor: View, media: Media, replace: Boolean, extension: String, write: (File, (Int) -> Unit) -> Unit) {
        val kind = if (media.video) "video" else "photo"
        val dir = File(storage, media.path.ifEmpty { if (media.video) "Movies/" else "Pictures/" })
        dir.mkdirs()
        val origName = media.name.ifEmpty { "$kind.$extension" }
        val base = origName.substringBeforeLast('.')
        val target = if (replace && media.path.isNotEmpty() && media.name.isNotEmpty()) {
            File(dir, origName)
        } else {
            var candidate = File(dir, "${base}_edited.$extension")
            var n = 2
            while (candidate.exists()) candidate = File(dir, "${base}_edited_${n++}.$extension")
            candidate
        }
        val tmp = File(dir, ".veil_edit_${System.currentTimeMillis()}.$extension")

        val box = layoutInflater.inflate(R.layout.progress, root, false)
        val bar = box.findViewById<LinearProgressIndicator>(R.id.bar).apply { isIndeterminate = !media.video }
        val label = box.findViewById<TextView>(R.id.label).apply { text = "Saving $kind…" }
        val dlg = MaterialAlertDialogBuilder(this).setView(box).setCancelable(false).show()

        Ops.run {
            val err = runCatching {
                write(tmp) { pct ->
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        bar.setProgressCompat(pct, true)
                        label.text = "Saving $kind… $pct%"
                    }
                }
                val replacing = replace && media.id >= 0 && target.exists()
                if (replacing) versions.keep(media.id, target)
                if (replacing || !tmp.renameTo(target)) {
                    tmp.writeInto(target)
                    tmp.delete()
                }
                // MediaStore compares timestamps at second precision, even for consecutive edits.
                if (replacing && target.lastModified() / 1000 == media.modified) target.setLastModified((media.modified - 1) * 1000)
                val latch = CountDownLatch(1)
                MediaScannerConnection.scanFile(applicationContext, arrayOf(target.absolutePath), if (media.video) arrayOf("video/mp4") else null) { _, _ ->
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
                if (isDestroyed) return@runOnUiThread
                if (err != null) {
                    Log.e("Veil", "Saving $kind failed", err)
                    toast("Couldn't save $kind")
                } else {
                    toast(if (replace) "${if (media.video) "Replaced" else "Saved"} $kind" else "Saved ${target.name}")
                    if (stack.lastOrNull()?.view === editor) pop()
                    showEdit()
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
                arrayOf("_display_name", "_size", "width", "height", "duration", "datetaken", "date_added", "mime_type"),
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
                    val dt = c.getLong(5).takeIf { it > 0 } ?: (c.getLong(6) * 1000L)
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
        if (media.path.isNotEmpty()) entries += "Folder" to media.path.trimEnd('/')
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
        val form = form()
        fun field(label: String, value: String) = field(form, label, value)
        val zone = ZoneId.systemDefault()
        var date = Instant.ofEpochMilli(old.date).atZone(zone)
        var dateChanged = false
        val extension = file.extension.let { if (it.isEmpty()) it else ".$it" }
        val name = field("Name", old.name.removeSuffix(extension))
        field("Date", "").apply {
            val input = editText!!
            input.isFocusable = false
            fun update() = input.setText(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date.from(date.toInstant())))
            update()
            input.setOnClickListener {
                // The date picker works in UTC.
                val days = MaterialDatePicker.Builder.datePicker()
                    .setSelection(date.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()).build()
                days.addOnPositiveButtonClickListener { picked ->
                    val time = MaterialTimePicker.Builder()
                        .setTimeFormat(if (android.text.format.DateFormat.is24HourFormat(context)) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H)
                        .setHour(date.hour).setMinute(date.minute).build()
                    time.addOnPositiveButtonClickListener {
                        val day = Instant.ofEpochMilli(picked).atZone(ZoneOffset.UTC).toLocalDate()
                        date = date.toLocalTime().withHour(time.hour).withMinute(time.minute).atDate(day).atZone(zone)
                        dateChanged = true
                        update()
                    }
                    time.show(supportFragmentManager, null)
                }
                days.show(supportFragmentManager, null)
            }
        }
        val coordinates = old.location?.let { (lat, long) -> String.format(Locale.US, "%.6f, %.6f", lat, long) }.orEmpty()
        val exif = media.writableExif
        val location = if (exif) field("Location", coordinates).apply { placeholderText = "Latitude, longitude" } else null
        val make = if (exif) field("Camera make", old.make) else null
        val model = if (exif) field("Camera model", old.model) else null
        val description = if (exif) field("Description", old.description) else null

        /** Reads the form, or marks the first field that can't be saved. */
        fun read(): Metadata? {
            for (input in listOfNotNull(name, location, make, model, description)) input.error = null
            val stem = name.value
            val newName = stem + extension
            if (stem.isEmpty() || stem.startsWith(".") || '/' in stem) {
                name.error = "Enter a file name"
                return null
            }
            if (!newName.equals(old.name, ignoreCase = true) && File(file.parentFile, newName).exists()) {
                name.error = "Already used in this folder"
                return null
            }
            val place = location?.value.orEmpty()
            val parts = place.split(',').mapNotNull { it.trim().toDoubleOrNull() }
            if (place.isNotEmpty() && !(parts.size == 2 && parts[0] in -90.0..90.0 && parts[1] in -180.0..180.0)) {
                location?.error = "Enter a latitude and longitude, such as 45.5, -73.6"
                return null
            }
            for (input in listOfNotNull(make, model, description)) {
                if (input.value.any { it.code > 127 }) {
                    input.error = "EXIF only allows unaccented characters here"
                    return null
                }
            }
            return Metadata(
                newName,
                if (dateChanged) date.toInstant().toEpochMilli() else old.date,
                if (place == coordinates) old.location else if (place.isEmpty()) null else parts[0] to parts[1],
                make?.value.orEmpty(),
                model?.value.orEmpty(),
                description?.value.orEmpty(),
            )
        }

        val dialog = MaterialAlertDialogBuilder(this)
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

    /** Offers to undo what [message] says happened, right away and later from the menu under [label]. */
    private fun recordUndo(label: String, message: String, undo: () -> Unit, redo: () -> Unit) {
        undoStack += UndoEntry(label, undo, redo)
        if (undoStack.size > 20) undoStack.removeAt(0)
        redoStack.clear()
        refreshMenu()
        toast(message, "Undo", ::doUndo)
    }

    private fun doUndo() {
        val entry = undoStack.removeLastOrNull() ?: return
        redoStack += entry
        refreshMenu()
        entry.undo()
        toast("Undid ${entry.label}", "Redo", ::doRedo)
    }

    private fun doRedo() {
        val entry = redoStack.removeLastOrNull() ?: return
        undoStack += entry
        refreshMenu()
        entry.redo()
        toast("Redid ${entry.label}", "Undo", ::doUndo)
    }

    private fun hiddenRootPath() = folders.values
        .firstOrNull { isHidden(it.path) && (it.parent.isEmpty() || !isHidden(it.parent)) }
        ?.path ?: hidden.firstOrNull().orEmpty()

    /** Asks for a folder to move [items] or the [chosen] folders to. */
    private fun chooseFolder(items: List<Media>, chosen: List<Folder> = emptyList(), onDone: (() -> Unit)? = null) {
        var dir = ""
        var pickerUnlocked = false
        val sheet = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.folders, root, false)
        val title = content.findViewById<TextView>(R.id.title)
        val query = content.findViewById<EditText>(R.id.input).apply { hint = "Search folders" }
        val clear = content.findViewById<View>(R.id.clear)
        val moveHere = content.findViewById<View>(R.id.move)
        var rows: List<Triple<String, Int, () -> Unit>> = emptyList()
        val adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int) = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = (convertView ?: layoutInflater.inflate(R.layout.row, parent, false)) as ListItemLayout
                val (text, icon, action) = rows[position]
                view.findViewById<TextView>(R.id.label).apply {
                    this.text = text
                    setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, R.drawable.ic_chevron, 0)
                }
                view.findViewById<View>(R.id.card).setOnClickListener { action() }
                view.updateAppearance(position, count)
                return view
            }
        }
        lateinit var up: OnBackPressedCallback

        fun open(path: String) {
            dir = path
            val unlocked = pickerUnlocked || stack.any { it.hidden }
            val locked = !unlocked && hidden.isNotEmpty()
            val shown = folders.values.filter { f -> (!locked || !isHidden(f.path)) && chosen.none { f.path.isUnder(it.path) } }
            val unlockHidden = {
                if (unlocked) {
                    pickerUnlocked = true
                    open(hiddenRootPath())
                } else {
                    requireUnlock(force = true) {
                        Lock.until = 0
                        saveUnlock()
                        pickerUnlocked = true
                        open(hiddenRootPath())
                    }
                }
            }
            val text = query.text.toString().trim()
            rows = buildList {
                if (text.isEmpty()) {
                    val entries = shown.filter { it.parent.equals(dir, ignoreCase = true) && (dir.isNotEmpty() || !isHidden(it.path)) }
                    for (f in ordered(entries)) add(Triple(f.name, if (isPinned(f.path)) R.drawable.ic_pin else R.drawable.ic_folder) { open(f.path) })
                    if (dir.isEmpty() && hidden.isNotEmpty()) add(Triple("Hidden", R.drawable.ic_lock, unlockHidden))
                } else {
                    val found = shown.filter { it.path.contains(text, ignoreCase = true) }
                        .sortedWith(compareByDescending<Folder> { it.name.startsWith(text, ignoreCase = true) }.thenBy { it.path.lowercase() })
                    for (f in found) {
                        add(Triple(f.path.trimEnd('/'), R.drawable.ic_folder) {
                            query.setText("")
                            open(f.path)
                        })
                    }
                    if (locked) add(Triple("Unlock Hidden…", R.drawable.ic_lock, unlockHidden))
                }
            }
            adapter.notifyDataSetChanged()
            title.text = dir.trimEnd('/').ifEmpty { "Move to folder" }
            moveHere.isEnabled = dir.isNotEmpty() || chosen.isNotEmpty()
            up.isEnabled = dir.isNotEmpty()
        }
        up = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                val parent = dir.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                if (parent.isEmpty()) pickerUnlocked = false
                open(parent)
            }
        }
        moveHere.setOnClickListener {
            sheet.dismiss()
            if (chosen.isNotEmpty()) moveFolders(chosen, dir, onDone) else move(items, dir)
        }
        content.findViewById<View>(R.id.create).setOnClickListener {
            sheet.dismiss()
            newFolder(items, chosen, dir, onDone)
        }
        clear.setOnClickListener { query.setText("") }
        query.doAfterTextChanged {
            clear.visibility = if (it.isNullOrEmpty()) View.GONE else View.VISIBLE
            open(dir)
        }
        content.findViewById<ListView>(R.id.list).adapter = adapter
        open("")
        sheet.setContentView(content)
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.show()
        sheet.onBackPressedDispatcher.addCallback(up)
    }

    private fun newFolder(items: List<Media>, chosen: List<Folder> = emptyList(), parent: String = "", onDone: (() -> Unit)? = null) {
        val form = form()
        val name = field(form, "Name")
        if (parent.isNotEmpty()) name.helperText = "In ${parent.trimEnd('/')}"
        MaterialAlertDialogBuilder(this)
            .setTitle("New folder")
            .setView(form)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Move") { _, _ ->
                val folder = name.value.trim('/')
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
            val row = layoutInflater.inflate(R.layout.busy, root, false)
            label = row.findViewById<TextView>(R.id.label).apply { text = current }
            dialog = MaterialAlertDialogBuilder(this@MainActivity)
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
                        if (pairs.size == 1) "Moved folder" else "Moved ${pairs.size} folders",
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
        val form = form()
        val input = field(form, "Name", folder.name)
        input.editText!!.setSelection(folder.name.length)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename folder")
            .setView(form)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.value.trim('/')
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
                        recordUndo("rename", "Renamed folder", { performFolderMove(newPath, oldPath) }, { performFolderMove(oldPath, newPath) })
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
                if (record && (movedFiles.isNotEmpty() || movedUris.isNotEmpty())) {
                    recordUndo(
                        "move",
                        "Moved ${count(movedFiles.size + movedUris.size)} to ${Folder(path).name}",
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
                if (failed > 0) toast("Couldn't move some files")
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
                    if (isDestroyed) return@runOnUiThread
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
                        recordUndo("delete", "Moved ${count(trashedUris.size)} to the trash", restore, retrash)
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
        val confirmed = {
            animateOut()
            hide()
            run()
        }
        // Undo brings media back, but not the folders.
        if (chosen.isEmpty()) return confirmed()
        val folder = if (chosen.size == 1) "the folder" else "the folders"
        val message = if (items.isEmpty()) "Delete $folder?" else "Move ${count(items.size)} to the trash and delete $folder?"
        MaterialAlertDialogBuilder(this)
            .setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> confirmed() }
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

    fun toast(text: String, action: String? = null, run: () -> Unit = {}) {
        snackbar = Snackbar.make(root, text, if (action == null) Snackbar.LENGTH_SHORT else UNDO_MS).setAction(action) { run() }.apply {
            setAnchorView(bannerAnchor)
            isAnchorViewLayoutListenerEnabled = true
            show()
        }
    }

    private fun count(items: Int) = if (items == 1) "1 item" else "$items items"

    // Screens

    private fun push(screen: Screen) {
        hideKeyboard()
        activeGrid()?.clearSelection()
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
        if (stack.isEmpty()) return finish()
        show(-1)
        (stack.last().view as? Viewer)?.refresh()
        // The closed screen slides out over the one below.
        holder.overlay.add(top.view)
        top.view.animate().alpha(0f).translationX(top.view.translationX + dp(48)).setDuration(150)
            .withEndAction { holder.overlay.remove(top.view) }.start()
    }

    private fun back() {
        val viewer = stack.lastOrNull()?.view as? Viewer
        if (viewer?.dismissInfo() == true) return
        val grid = activeGrid()
        if (grid?.selecting == true) return grid.clearSelection()
        leave {
            pop()
            closeRemoved()
        }
    }

    /** Runs [close] unless that would lose changes to a photo, which has to be confirmed first. */
    private fun leave(close: () -> Unit) {
        val editor = stack.last().view as? PhotoEditor
        if (editor?.changed != true) return close()
        // The back gesture has already shrunk the editor.
        editor.clipToOutline = false
        show()
        MaterialAlertDialogBuilder(this)
            .setMessage("Discard your changes to this photo?")
            .setNegativeButton("Keep editing", null)
            .setPositiveButton("Discard") { _, _ -> if (stack.lastOrNull()?.view === editor) close() }
            .show()
    }

    /** Takes over back only when it should do something other than leave Veil. */
    private fun updateBack() {
        val needed = stack.size > 1 || viewing || activeGrid()?.selecting == true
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
        top.view.alpha = 1f
        top.view.scaleX = 1f
        top.view.scaleY = 1f
        top.view.translationX = 0f
        if (direction > 0) {
            top.view.alpha = 0f
            if (top.view is Viewer) {
                top.view.scaleX = 0.9f
                top.view.scaleY = 0.9f
                top.view.spring(R.id.spring_scale_x, DynamicAnimation.SCALE_X, 1f)
                top.view.spring(R.id.spring_scale_y, DynamicAnimation.SCALE_Y, 1f)
            } else {
                top.view.translationX = dp(96).toFloat()
                top.view.spring(R.id.spring_x, DynamicAnimation.TRANSLATION_X, 0f)
            }
            top.view.animate().alpha(1f).setDuration(150).start()
        }
        chrome = true
        window.insetsController?.show(WindowInsets.Type.systemBars())
        setRecentsScreenshotEnabled(stack.none { it.hidden })
        refreshMenu()
        pad()
        (top.view as? SearchScreen)?.onShown()
    }

    /** Rebuilds the app bar and the floating toolbar for what's on the screen. */
    fun refreshMenu() {
        val top = stack.lastOrNull() ?: return
        val overMedia = top.view is Viewer || top.view is PhotoEditor || top.view is VideoEditor
        showToolbar(overMedia)
        val grid = activeGrid()
        val selecting = grid?.selecting == true
        val custom = if (selecting) null else (top.view as? Home)?.tabs ?: (top.view as? SearchScreen)?.bar
        val old = toolbar.getTag(R.id.title) as View?
        if (old !== custom) {
            old?.let(toolbar::removeView)
            toolbar.setTag(R.id.title, custom)
            if (custom != null) {
                (custom.parent as? ViewGroup)?.removeView(custom)
                toolbar.addView(custom, androidx.appcompat.widget.Toolbar.LayoutParams(if (custom === (top.view as? SearchScreen)?.bar) -1 else -2, -2))
            }
        }
        toolbar.title = when {
            selecting -> "${grid!!.selectedCount} selected"
            custom != null -> null
            !picking -> top.title
            picked.isNotEmpty() -> "${picked.size} selected"
            else -> top.title ?: if (pickMulti) "Select items" else "Select item"
        }
        toolbar.setTitleTextAppearance(toolbar.context, titleStyle)
        toolbar.navigationIcon = when {
            selecting -> toolbar.context.getDrawable(R.drawable.ic_close)
            stack.size > 1 || viewing -> toolbar.context.getDrawable(R.drawable.ic_back)
            else -> null
        }
        toolbar.navigationContentDescription = if (selecting) "Clear selection" else "Back"
        toolbar.setNavigationOnClickListener { if (activeGrid()?.selecting == true) activeGrid()?.clearSelection() else leave(::pop) }
        toolbar.menu.clear()
        if (selecting) grid!!.fillMenu(toolbar.menu) else fillMenu(toolbar.menu)
        toolbar.animate().alpha(if (chrome) 1f else 0f).setDuration(150)
            .withStartAction { if (chrome) toolbar.visibility = View.VISIBLE }
            .withEndAction { if (!chrome) toolbar.visibility = View.INVISIBLE }.start()
        showActions(if (chrome) floatingActions() else emptyList(), overMedia, selecting)
        (top.view as? Viewer)?.showControls(chrome)
        snackbar?.takeIf { it.isShownOrQueued && it.anchorView !== bannerAnchor }?.setAnchorView(bannerAnchor)
        updateBack()
    }

    private val titleStyle by lazy {
        obtainStyledAttributes(intArrayOf(M.attr.textAppearanceTitleLargeEmphasized)).run { getResourceId(0, 0).also { recycle() } }
    }

    private fun showToolbar(dark: Boolean) {
        if (::toolbar.isInitialized) {
            if (toolbarDark == dark) return
            (toolbar.getTag(R.id.title) as View?)?.let(toolbar::removeView)
            root.removeView(toolbar)
        }
        toolbarDark = dark
        val context = if (dark) this.dark else this
        toolbar = LayoutInflater.from(context).inflate(R.layout.toolbar, root, false) as MaterialToolbar
        if (dark) {
            toolbar.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xB0000000.toInt(), 0))
        } else {
            toolbar.setBackgroundColor(MaterialColors.compositeARGBWithAlpha(color(M.attr.colorSurface), 0xE6))
        }
        toolbar.setOnMenuItemClickListener { onMenu(it.itemId) }
        root.addView(toolbar, 1)
        layoutToolbar()
        val light = !dark && MaterialColors.isColorLight(color(M.attr.colorSurface))
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    private fun layoutToolbar() {
        toolbar.setPadding(0, max(0, bars.top - dp(APP_BAR)), 0, 0)
        toolbar.layoutParams.height = max(bars.top, dp(APP_BAR))
        toolbar.requestLayout()
    }

    /** Swaps the floating toolbar for one with [list], sliding it in or out when it appears or goes away. */
    private fun showActions(list: List<Action>, dark: Boolean, vibrant: Boolean) {
        if (list == shownActions) return
        val old = actions
        val replaced = shownActions.isNotEmpty()
        shownActions = list
        actions = null
        if (list.isEmpty()) {
            old?.animate()?.translationY(dp(160).toFloat())?.setDuration(200)?.withEndAction { root.removeView(old) }?.start()
            return
        }
        old?.let(root::removeView)
        val inflater = LayoutInflater.from(if (dark) this.dark else this)
        val slot = FrameLayout(this).apply { clipChildren = false }
        val bar = inflater.inflate(if (vibrant) R.layout.actions_vibrant else R.layout.actions, slot, false) as FloatingToolbarLayout
        val row = bar.findViewById<LinearLayout>(R.id.buttons)
        for (action in list) {
            val layout = if (action.icon == 0) R.layout.button else if (vibrant) R.layout.action_vibrant else R.layout.action
            row.addView((inflater.inflate(layout, row, false) as MaterialButton).apply {
                if (action.icon == 0) {
                    text = action.label
                } else {
                    setIconResource(action.icon)
                    contentDescription = action.label
                    tooltipText = action.label
                }
                setOnClickListener { onMenu(action.id) }
            })
        }
        slot.addView(bar)
        root.addView(slot, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        // It keeps clear of the navigation bar by itself, but only once it gets the insets.
        bar.requestApplyInsets()
        actions = slot
        if (!replaced) {
            bar.translationY = dp(160).toFloat()
            bar.spring(R.id.spring_y, DynamicAnimation.TRANSLATION_Y, 0f)
        }
    }

    private fun floatingActions(): List<Action> {
        val view = stack.last().view
        val grid = activeGrid()
        return buildList {
            when {
                picking -> {
                    val media = (view as? Viewer)?.media
                    if (media != null && !pickMulti) add(Action(PICK_DONE, "Select"))
                    if (media != null && pickMulti) add(Action(PICK_TOGGLE, if (media.id in picked) "Remove" else "Add"))
                    if (pickMulti && picked.isNotEmpty()) add(Action(PICK_DONE, "Done (${picked.size})"))
                }
                grid?.selecting == true -> if (!grid.lifted) addAll(grid.actions())
                view is Viewer && !view.infoOpen -> {
                    add(Action(SHARE, "Share", R.drawable.ic_share))
                    add(Action(EDIT, "Edit", R.drawable.ic_edit))
                    if ((view.media?.id ?: -1) >= 0) {
                        add(Action(MOVE, "Move", R.drawable.ic_move))
                        add(Action(DELETE, "Delete", R.drawable.ic_delete))
                    }
                }
            }
        }
    }

    private fun togglePick(item: Media) {
        if (picked.remove(item.id) == null) {
            if (picked.size >= pickMax) {
                toast("Limit: $pickMax")
                return
            }
            picked[item.id] = item
        }
        refreshMenu()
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
        val padded = (view as? Home)?.pages ?: listOf(view)
        padded.forEach { it.setPadding(0, bars.top, 0, bars.bottom + dp(if (activeGrid(it)?.selecting == true || picked.isNotEmpty()) 96 else 8)) }
    }

    fun toggleChrome() {
        chrome = !chrome
        window.insetsController?.run { if (chrome) show(WindowInsets.Type.statusBars()) else hide(WindowInsets.Type.statusBars()) }
        refreshMenu()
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

    private fun fillMenu(menu: Menu) {
        val top = stack.last()
        if (picking) {
            if (activeGrid() != null && top.view !is SearchScreen) {
                menu.add(0, SEARCH, 0, "Search").setIcon(R.drawable.ic_search).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            return
        }
        when (val view = (top.view as? Home)?.grid ?: top.view) {
            is Viewer -> {
                if (!view.source.trashedOnly && (view.media?.id ?: -1) >= 0) {
                    menu.add(0, SIMILAR, 0, "Find similar").setIcon(R.drawable.ic_similar).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                if (!view.source.trashedOnly && view.media?.let { versions.has(it.id) } == true) {
                    menu.add(0, UNDO_EDIT, 0, "Undo edit").setIcon(R.drawable.ic_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
            }
            is Grid -> {
                if (view.source?.trashedOnly == true) {
                    menu.add(0, EMPTY_TRASH, 0, "Empty trash").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    return
                }
                menu.add(0, SEARCH, 0, "Search").setIcon(R.drawable.ic_search).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                addUndo(menu)
                if (top.parent != null && (top.folder != null || view.source == null)) menu.add(0, NEW_FOLDER, 0, "New folder")
                top.folder?.let { folder ->
                    menu.add(0, PIN, 0, if (isPinned(folder.path)) "Unpin folder" else "Pin folder")
                    if (canHide(folder)) menu.add(0, HIDE, 0, if (isHidden(folder.path)) "Unhide folder" else "Hide folder")
                    menu.add(0, RENAME_FOLDER, 0, "Rename folder")
                    menu.add(0, MOVE_FOLDER, 0, "Move folder")
                    menu.add(0, DELETE_FOLDER, 0, "Delete folder")
                }
                if (stack.size == 1) {
                    menu.add(0, TRASH, 0, "Trash")
                    menu.add(0, SETTINGS, 0, "Settings")
                }
            }
            is PhotoEditor -> {
                fun step(id: Int, title: String, icon: Int, enabled: Boolean) = menu.add(0, id, 0, title).apply {
                    setIcon(toolbar.context.getDrawable(icon)!!.mutate().apply { alpha = if (enabled) 255 else 97 })
                    isEnabled = enabled
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                step(PHOTO_UNDO, "Undo", R.drawable.ic_undo, view.canUndo)
                step(PHOTO_REDO, "Redo", R.drawable.ic_redo, view.canRedo)
                menu.add(0, PHOTO_SAVE, 0, "Save").setEnabled(view.changed).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                if (view.media.writableExif) menu.add(0, PHOTO_COPY, 0, "Save a copy").setEnabled(view.changed)
            }
            is VideoEditor -> {
                menu.add(0, VIDEO_SAVE, 0, "Save").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                if (view.media.path.isNotEmpty()) menu.add(0, VIDEO_REPLACE, 0, "Replace original")
            }
            is SearchScreen -> addUndo(menu)
        }
    }

    private fun addUndo(menu: Menu) {
        undoStack.lastOrNull()?.let { menu.add(0, UNDO, 0, "Undo ${it.label}") }
        redoStack.lastOrNull()?.let { menu.add(0, REDO, 0, "Redo ${it.label}") }
    }

    private fun onMenu(id: Int): Boolean {
        activeGrid()?.takeIf { it.selecting }?.let { return true.also { _ -> it.act(id) } }
        when (id) {
            SEARCH -> openSearch()
            PICK_TOGGLE -> (stack.lastOrNull()?.view as? Viewer)?.media?.let(::togglePick)
            VIDEO_SAVE -> (stack.lastOrNull()?.view as? VideoEditor)?.let { saveVideo(it, replace = false) }
            VIDEO_REPLACE -> (stack.lastOrNull()?.view as? VideoEditor)?.let { saveVideo(it, replace = true) }
            PICK_DONE -> {
                val viewer = stack.lastOrNull()?.view as? Viewer
                if (!pickMulti && viewer?.media != null) finishPick(listOf(viewer.media!!))
                else finishPick(picked.values.toList())
            }
            SETTINGS -> push(Screen(settingsView(), "Settings"))
            UNDO -> doUndo()
            PHOTO_UNDO -> (stack.last().view as? PhotoEditor)?.undo()
            PHOTO_REDO -> (stack.last().view as? PhotoEditor)?.redo()
            PHOTO_SAVE, PHOTO_COPY -> (stack.last().view as? PhotoEditor)?.let { savePhoto(it, replace = id == PHOTO_SAVE && it.media.writableExif) }
            UNDO_EDIT -> (stack.last().view as? Viewer)?.media?.let(::undoEdit)
            REDO -> doRedo()
            SIMILAR -> (stack.last().view as? Viewer)?.let(::findSimilar)
            TRASH -> openTrash()
            EMPTY_TRASH -> activeGrid()?.source?.let(::emptyTrash)
            NEW_FOLDER -> stack.last().parent?.let(::createFolder)
            HIDE -> stack.last().folder?.let { folder ->
                pop()
                folderAction(HIDE, folder)
            }
            PIN -> stack.last().folder?.let { folder ->
                folderAction(PIN, folder)
                refreshMenu()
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
            SHARE, EDIT, MOVE, DELETE -> act(id, listOfNotNull((stack.last().view as? Viewer)?.media))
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
        val bar: View = layoutInflater.inflate(R.layout.search, null)
        private val clearBtn = bar.findViewById<View>(R.id.clear)
        private val input = bar.findViewById<EditText>(R.id.input)
        private val status: TextView

        init {
            orientation = VERTICAL
            input.hint = "Search folders and photos"
            input.setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    removeCallbacks(pending)
                    hideKeyboard()
                    if (query.isNotEmpty()) runRemote(query)
                    true
                } else {
                    false
                }
            }
            clearBtn.setOnClickListener {
                input.setText("")
                focusInput()
            }
            status = TextView(context).apply {
                setTextAppearance(M.style.TextAppearance_Material3_BodyMedium)
                setTextColor(color(M.attr.colorOnSurfaceVariant))
                setPadding(dp(16), dp(8), dp(16), dp(8))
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
                val ids = runCatching { searchPhotos(contentResolver, text, sig) }.onFailure { Log.w("Veil", "Photo search failed", it) }.getOrDefault(emptyList())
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
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        addView(content)
        if (!moduleEnabled) layoutInflater.inflate(R.layout.warning, content)
        content.addView(TextView(context).apply {
            text = "Photo search"
            setTextAppearance(M.style.TextAppearance_Material3_TitleMedium_Emphasized)
            setTextColor(color(M.attr.colorOnSurface))
        })
        content.addView(TextView(context).apply {
            text = "Finds photos by what they show and the text in them, without leaving your phone."
            setTextAppearance(M.style.TextAppearance_Material3_BodyMedium)
            setTextColor(color(M.attr.colorOnSurfaceVariant))
            setPadding(0, dp(4), 0, dp(8))
        })
        val status = TextView(context).apply {
            setTextAppearance(M.style.TextAppearance_Material3_BodyMedium)
            setTextColor(color(M.attr.colorOnSurface))
        }
        content.addView(status)
        val update = object : Runnable {
            override fun run() {
                if (!isAttachedToWindow && status.text.isNotEmpty()) return
                runIo {
                    val ready = Model(context).ready
                    val done = PhotoIndex.get(context).count()
                    val total = queryMedia(contentResolver).size
                    runOnUiThread {
                        status.text = when {
                            !ready -> "Downloads its 820 MB model once on Wi-Fi."
                            done < total -> "%,d of %,d ready. The rest follow while charging, fastest after opening Veil.".format(done, total)
                            else -> "All %,d photos and videos are ready.".format(total)
                        }
                    }
                }
                postDelayed(this, 5000)
            }
        }
        update.run()
    }

    /** Adds a text field to [parent]. */
    private fun field(parent: LinearLayout, label: String, value: String = ""): TextInputLayout {
        val field = layoutInflater.inflate(R.layout.field, parent, false) as TextInputLayout
        field.hint = label
        field.editText!!.setText(value)
        parent.addView(field)
        return field
    }

    private val TextInputLayout.value get() = editText!!.text.toString().trim()

    /** A dialog's content with a text field. */
    private fun form() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(8), dp(24), 0)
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
        val pages = listOf(Grid({ emptyList() }, media(), empty = "No photos or videos"), Grid(folderTiles, null, own, "No folders"))
        private val only get() = if (main) null else if (pages[1].tiles.isEmpty()) 0 else if (pages[1].complete) 1 else null
        private var page = only ?: start
        val grid get() = pages[page]
        val tabs: View = layoutInflater.inflate(R.layout.tabs, null)
        private val group = tabs.findViewById<MaterialButtonToggleGroup>(R.id.group)
        private val name = tabs.findViewById<TextView>(R.id.title)
        private val buttons = listOf(R.id.media, R.id.folders)

        // The page at the left edge, fractional while swiping.
        private var position = page.toFloat()
        private var dragStart = 0f
        private var downX = 0f
        private var downY = 0f
        private val offset = FloatValueHolder(position)
        private val settling = SpringAnimation(offset).apply {
            spring = springForce()
            minimumVisibleChange = 0.001f
            addUpdateListener { _, value, _ ->
                position = value
                place()
            }
        }
        private var velocity: VelocityTracker? = null
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val flingSpeed = dp(300)

        init {
            pages.forEach { addView(it) }
            name.text = title
            group.findViewById<MaterialButton>(R.id.media).text = title
            group.check(buttons[page])
            group.addOnButtonCheckedListener { _, id, checked -> if (checked && buttons[page] != id) settle(buttons.indexOf(id)) }
            showTabs()
        }

        private fun showTabs() {
            group.visibility = if (only != null) GONE else VISIBLE
            name.visibility = if (only != null) VISIBLE else GONE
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
        }

        /** Whether there's a page to the right for 1, or to the left for -1. */
        fun canTurn(direction: Int) = only == null && page + direction in pages.indices

        fun turn(direction: Int) = settle(page + direction)

        private fun settle(target: Int, speed: Float = 0f) {
            if (target != page) {
                grid.clearSelection()
                page = target
                group.check(buttons[page])
                refreshMenu()
                pad()
            }
            offset.value = position
            settling.setStartVelocity(-speed / max(width, 1))
            settling.animateToFinalPosition(target.toFloat())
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
                    if (only != null || grid.selecting || abs(dx) < slop || abs(dx) < abs(ev.y - downY) * 1.5f) return false
                    settling.cancel()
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
                    settle(if (abs(speed) > flingSpeed) (if (speed < 0) 1 else 0) else position.roundToInt(), speed)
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
                        for (screen in stack) activeGrid(screen.view)?.clearSelection()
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
                ((view as? Tile)?.content ?: view).draw(Canvas(bitmap))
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
                    badge.color = color(androidx.appcompat.R.attr.colorPrimary)
                    badge.alpha = (opacity * this.gathered).toInt()
                    canvas.drawCircle(w - dp(6), dp(6).toFloat(), dp(18).toFloat(), badge)
                    badge.color = color(M.attr.colorOnPrimary)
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
     * the media directly in the folder at that path comes first if everything does. [empty] shows when there is nothing.
     */
    private inner class Grid(
        private val folderTiles: () -> List<Folder>,
        source: Source?,
        private val own: (() -> String?)? = null,
        private val empty: String? = null,
    ) : ListView(this@MainActivity) {
        var source = source
            set(value) {
                field = value
                clearSelection()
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
        val selecting get() = selected.isNotEmpty()
        val selectedCount get() = selected.size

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
                refreshMenu()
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
                setSpan(ForegroundColorSpan(color(M.attr.colorOnSurfaceVariant)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (folder != null && isPinned(folder.path)) R.drawable.ic_pin else 0, 0)
            view.setBackgroundColor(if (folder != null && (folder.path == dropPath || key(folder) in selected)) color(M.attr.colorPrimaryContainer) else headingColor)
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
                setPadding(dp(GAP), 0, dp(GAP), 0)
                cells.forEachIndexed { i, cell ->
                    addView(cell, LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = dp(GAP) })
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
                        is Folder -> cell.bind(item.cover, item, label(item, item.name.lowercase() in ambiguous), !picking && key(item) in selected, item.path == dropPath)
                        is Media -> cell.bind(item, null, null, if (picking) item.id in picked else item.id in selected, false)
                    }
                }
            }
        }

        /** The buttons for the selection. */
        fun actions() = buildList {
            if (source?.trashedOnly == true) {
                add(Action(RESTORE, "Restore", R.drawable.ic_restore))
            } else if (chosenFolders().isEmpty()) {
                add(Action(SHARE, "Share", R.drawable.ic_share))
                add(Action(MOVE, "Move", R.drawable.ic_move))
            } else {
                if (chosenMedia().isEmpty()) add(Action(MOVE, "Move", R.drawable.ic_move))
                soleFolder()?.let {
                    if (canHide(it)) add(Action(HIDE, if (isHidden(it.path)) "Unhide" else "Hide", R.drawable.ic_hide))
                    add(Action(PIN, if (isPinned(it.path)) "Unpin" else "Pin", R.drawable.ic_pin))
                }
            }
            add(Action(DELETE, if (source?.trashedOnly == true) "Delete forever" else "Delete", R.drawable.ic_delete))
        }

        fun fillMenu(menu: Menu) {
            soleFolder()?.let { folder ->
                val pin = pinned.indexOfFirst { it.equals(folder.path, ignoreCase = true) }
                if (pin > 0) menu.add(0, UP, 0, "Move up")
                if (pin >= 0 && pin < pinned.size - 1) menu.add(0, DOWN, 0, "Move down")
                menu.add(0, RENAME_FOLDER, 0, "Rename")
            }
            menu.add(0, SELECT_ALL, 0, "Select all").setIcon(R.drawable.ic_select_all).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }

        /** The selected folder, when nothing else is. */
        private fun soleFolder() = chosenFolders().singleOrNull()?.takeIf { selected.size == 1 }

        /** Runs an action on the selection. */
        fun act(action: Int) {
            if (action == SELECT_ALL) return selectAll()
            val media = chosenMedia()
            val folders = chosenFolders()
            when {
                action == RESTORE -> restoreFromTrash(media)
                action == DELETE && source?.trashedOnly == true -> deleteForever(media)
                action == SHARE -> this@MainActivity.act(action, media)
                action == MOVE -> if (folders.isNotEmpty()) chooseFolder(emptyList(), folders) else chooseFolder(media)
                action == RENAME_FOLDER -> renameFolder(folders[0])
                action == DELETE -> delete(media, folders)
                else -> folderAction(action, folders[0])
            }
            clearSelection()
        }

        fun clearSelection() {
            if (!selecting) return
            selected.clear()
            update()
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
            dividerHeight = dp(GAP)
            clipToPadding = false
            isFastScrollEnabled = true
            adapter = tilesAdapter
            source?.let(::loadMore)
            refresh()
        }

        private fun click(item: Any) {
            when {
                picking && item is Media -> if (pickMulti) togglePick(item) else finishPick(listOf(item))
                selecting -> toggle(item)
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

        private fun column(x: Float) = ((x - dp(GAP) / 2f) * COLUMNS / (width - dp(GAP))).toInt().coerceIn(0, COLUMNS - 1)

        private fun view(media: Media) {
            val shown = source ?: groups.first { media in it.media }.let { group ->
                folderSource(group.path, group.media.map { it.id }).apply {
                    items += group.media
                    more = false
                }
            }
            push(Screen(Viewer(this@MainActivity, shown, shown.items.indexOf(media)), hidden = stack.last().hidden))
        }

        private fun drawEmpty(canvas: Canvas, text: String) {
            val message = TextView(context).apply {
                this.text = text
                setTextAppearance(M.style.TextAppearance_Material3_BodyLarge)
                setTextColor(color(M.attr.colorOnSurfaceVariant))
                gravity = Gravity.CENTER
                compoundDrawablePadding = dp(12)
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, R.drawable.ic_photos, 0, 0)
                measure(MeasureSpec.makeMeasureSpec(this@Grid.width, MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
                layout(0, 0, measuredWidth, measuredHeight)
            }
            canvas.save()
            canvas.translate(0f, (height - message.height) / 2f)
            message.draw(canvas)
            canvas.restore()
        }

        /** Keeps the month at the top of the screen in view until the next one pushes it out. */
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (empty != null && lines.isEmpty() && source?.more != true) return drawEmpty(canvas, empty)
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
            if (!selecting || ev.actionMasked != MotionEvent.ACTION_MOVE) return false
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
            refreshMenu()
            pad()
            tilesAdapter.notifyDataSetChanged()
        }

        private fun key(item: Any): Any? = when (item) {
            is Media -> item.id
            hiddenEntry -> null
            is Folder -> item.path.lowercase()
            else -> null
        }

        private fun selectAll() {
            val src = source
            if (src != null && src.more) {
                val gen = ++src.generation
                src.loading = true
                runIo {
                    val allItems = runCatching { src.fetchAll(contentResolver) }.getOrNull()
                    runOnUiThread {
                        if (isDestroyed || gen != src.generation) return@runOnUiThread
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
                selected.clear()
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
            val tile = (resources.displayMetrics.widthPixels - dp(GAP)) / COLUMNS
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

    private val headingColor by lazy { MaterialColors.compositeARGBWithAlpha(color(M.attr.colorSurface), 0xE6) }

    private fun heading() = TextView(this).apply {
        setTextAppearance(M.style.TextAppearance_Material3_TitleMedium_Emphasized)
        setTextColor(color(M.attr.colorOnSurface))
        setBackgroundColor(headingColor)
        setPadding(dp(16), dp(14), dp(12), dp(10))
    }

    private inner class Tile : FrameLayout(this@MainActivity) {
        private val image = ImageView(context)
        private val label = TextView(context).apply {
            setTextAppearance(M.style.TextAppearance_Material3_LabelLarge)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(20), dp(8), dp(8))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB0000000.toInt(), 0))
            maxLines = 3
        }
        private val play = badge(R.drawable.ic_play, 0x80000000.toInt(), Color.WHITE)
        private val pin = badge(R.drawable.ic_pin, color(M.attr.colorPrimaryContainer), color(M.attr.colorOnPrimaryContainer))
        private val check = badge(R.drawable.ic_check, color(androidx.appcompat.R.attr.colorPrimary), color(M.attr.colorOnPrimary))
        private val target = GradientDrawable().apply { setStroke(dp(3), color(androidx.appcompat.R.attr.colorPrimary)) }
        private val ripple = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).run { getDrawable(0).also { recycle() } }
        private var corner = 0f
        private var bound: Any? = null
        private var media: Media? = null
        private var signal: CancellationSignal? = null

        /** Everything but the selection mark, which shrinks when the tile is selected. */
        val content = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, corner)
            }
            setBackgroundColor(color(M.attr.colorSurfaceContainerHigh))
            addView(image, LayoutParams(-1, -1))
            addView(label, LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(play, LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
            addView(pin, LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        }

        init {
            addView(content, LayoutParams(-1, -1))
            addView(check, LayoutParams(dp(24), dp(24)).apply { setMargins(dp(4), dp(4), 0, 0) })
        }

        private fun badge(icon: Int, fill: Int, tint: Int) = ImageView(context).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(tint)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(fill)
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)

        /** Shows [item], or [folder] with it as its cover, [checked] when selected and [aimed] while a drag would drop into it. */
        fun bind(item: Media?, folder: Folder?, text: CharSequence?, checked: Boolean, aimed: Boolean) {
            label.text = text
            label.visibility = if (text == null) GONE else VISIBLE
            play.visibility = if (folder == null && item?.video == true) VISIBLE else GONE
            pin.visibility = if (folder != null && folder !== hiddenEntry && isPinned(folder.path)) VISIBLE else GONE
            corner = dp(if (checked || aimed) 20 else if (folder != null) 16 else 8).toFloat()
            content.invalidateOutline()
            target.cornerRadius = corner
            content.foreground = if (aimed) target else ripple
            val scale = if (checked) 0.84f else if (aimed) 0.94f else 1f
            val mark = if (checked) 1f else 0f
            val key = folder?.path ?: item?.id
            if (key == bound && isAttachedToWindow) {
                content.spring(R.id.spring_scale_x, DynamicAnimation.SCALE_X, scale)
                content.spring(R.id.spring_scale_y, DynamicAnimation.SCALE_Y, scale)
                check.spring(R.id.spring_scale_x, DynamicAnimation.SCALE_X, mark)
                check.spring(R.id.spring_scale_y, DynamicAnimation.SCALE_Y, mark)
            } else {
                for (view in listOf(content, check)) {
                    view.stopSpring(R.id.spring_scale_x)
                    view.stopSpring(R.id.spring_scale_y)
                }
                content.scaleX = scale
                content.scaleY = scale
                check.scaleX = mark
                check.scaleY = mark
            }
            bound = key
            if (item == null) {
                signal?.cancel()
                media = null
                image.animate().cancel()
                image.alpha = 1f
                image.scaleType = ImageView.ScaleType.CENTER
                image.rotation = 0f
                image.imageTintList = ColorStateList.valueOf(color(M.attr.colorOnSurfaceVariant))
                image.setImageResource(if (folder === hiddenEntry) R.drawable.ic_lock else R.drawable.ic_folder)
                return
            }
            if (item.uri == media?.uri && item.version == media?.version) return
            media = item
            signal?.cancel()
            image.animate().cancel()
            image.scaleType = ImageView.ScaleType.CENTER_CROP
            image.rotation = item.pngRotation.toFloat()
            image.imageTintList = null
            val cached = thumbs.get(item.version)
            image.alpha = 1f
            image.setImageBitmap(cached)
            if (cached != null) return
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
