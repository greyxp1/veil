package io.github.greyxp1.veil

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SearchView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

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
private const val LOCK = 12

/** Media rows matching a selection, loaded a page at a time, or the rows for fixed [ids] in their order. */
class Source(private val selection: String, private val args: Array<String>? = null, private val ids: List<Long>? = null) {
    val items = ArrayList<Media>()
    var more = true
    var loading = false
    var generation = 0

    fun fetch(resolver: ContentResolver, offset: Int, limit: Int): List<Media> {
        if (ids == null) return queryMedia(resolver, selection, args, offset, limit)
        if (ids.isEmpty()) return emptyList()
        val order = ids.withIndex().associate { it.value to it.index }
        return queryMedia(resolver, "$selection AND _id IN (${ids.joinToString(",")})", args).sortedBy { order[it.id] }
    }

    fun finished(page: List<Media>, limit: Int) {
        loading = false
        more = ids == null && page.size == limit
    }
}

/**
 * A screen on the back stack. [parent] is where New folder creates folders, if the screen offers it, and [hidden]
 * screens close when hidden folders lock.
 */
private class Screen(val view: View, val title: CharSequence? = null, val parent: String? = null, val hidden: Boolean = false)

/** Hidden folders stay unlocked while Veil is in the foreground and [until] afterwards, or until the screen turns off. */
private object Lock {
    var until = 0L
    var foreground = false
    var watching = false
    val activities = HashSet<MainActivity>()
    val open get() = until > 0 && (foreground || System.currentTimeMillis() < until)
}

class MainActivity : Activity() {
    val io = Executors.newCachedThreadPool()

    // Newest requests first, so thumbnails for the tiles on screen load before ones scrolled past.
    private val thumbIo = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable) = offerFirst(e)
    })
    val thumbs = object : LruCache<Long, Bitmap>((Runtime.getRuntime().maxMemory() / 4).toInt()) {
        override fun sizeOf(key: Long, value: Bitmap) = value.allocationByteCount
    }

    private val storage = Environment.getExternalStorageDirectory()
    private lateinit var prefs: SharedPreferences
    private var moduleEnabled = false
    private val hidden = ArrayList<String>()
    private val pinned = ArrayList<String>()
    private var rows: List<Media> = emptyList()
    private var folders: MutableMap<String, Folder> = LinkedHashMap()
    private val allEntry = Folder("")
    private val hiddenEntry = Folder("")

    private val stack = ArrayList<Screen>()
    private var all: Grid? = null
    private var search: Grid? = null
    private var searchText = ""
    private var viewing = false
    private var asked = false

    private lateinit var holder: FrameLayout
    private lateinit var scrim: View
    private var bars = Insets.NONE
    private var thumbSize = 0
    private val backCallback = OnBackInvokedCallback { back() }
    private var backRegistered = false
    private var menuKind = -1
    private var searchItem: MenuItem? = null
    private var expanding = false

    override fun onCreate(savedInstanceState: Bundle?) {
        window.requestFeature(android.view.Window.FEATURE_ACTION_BAR_OVERLAY)
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        actionBar!!.setBackgroundDrawable(ColorDrawable(0xE6000000.toInt()))
        thumbSize = resources.displayMetrics.widthPixels / COLUMNS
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
        window.insetsController?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (intent.action == Intent.ACTION_VIEW) {
            viewing = true
            openExternal(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!Lock.open) lock()
        Lock.foreground = true
        extendUnlock()
        if (viewing || stack.isNotEmpty()) return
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
        push(Screen(Grid({ mainFolders() }, null), parent = ""))
        reindex()
    }

    override fun onPause() {
        super.onPause()
        Lock.foreground = false
        extendUnlock()
    }

    override fun onDestroy() {
        super.onDestroy()
        Lock.activities -= this
        (stack.lastOrNull()?.view as? Viewer)?.stop()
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
            val items = source?.let { runCatching { it.fetch(contentResolver, 0, 1) }.getOrNull() }.orEmpty()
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
                if (secret) requireUnlock(::finish, view) else view()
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
                if (screen.view === all) all = null
            }
            if (stack.isEmpty()) return finish()
            show()
        }
        changed()
        refreshMenu()
    }

    private fun requireUnlock(cancel: () -> Unit = {}, action: () -> Unit) {
        if (Lock.open) return action()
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

    private fun refreshMenu() {
        if (stack.lastOrNull()?.view !== search) invalidateOptionsMenu()
    }

    // Folders

    private fun isHidden(path: String) = hidden.any { path.isUnder(it) }

    private fun isPinned(path: String) = pinned.any { it.equals(path, ignoreCase = true) }

    /** Pinned folders first in pin order, then the rest by their newest item, with empty folders last. */
    private fun ordered(list: Collection<Folder>): List<Folder> {
        val pins = pinned.mapNotNull { p -> list.find { it.path.equals(p, ignoreCase = true) } }
        return pins + (list - pins.toSet()).sortedByDescending { it.cover?.date }
    }

    /** Lists are flat, so they hold folders with media of their own, empty folders and pins, but no bare parents. */
    private fun listed(folder: Folder) = folder.bucket != null || folder.count == 0 || isPinned(folder.path)

    private fun mainFolders(): List<Folder> {
        val (hiddenOnes, shown) = folders.values.filter(::listed).partition { isHidden(it.path) }
        val visible = rows.filter { !isHidden(it.path) }
        allEntry.count = visible.size
        allEntry.cover = visible.firstOrNull()
        return listOf(allEntry) + ordered(shown) + listOfNotNull(hiddenEntry.takeIf { hiddenOnes.isNotEmpty() })
    }

    private fun hiddenFolders() = ordered(folders.values.filter { listed(it) && isHidden(it.path) })

    /** Subfolders, leaving hidden ones of a visible folder to the Hidden list. */
    private fun children(folder: Folder) = ordered(
        folders.values.filter { it.parent.equals(folder.path, ignoreCase = true) && (!isHidden(it.path) || isHidden(folder.path)) },
    )

    private fun matches(text: String) = if (text.isEmpty()) emptyList() else folders.values
        .filter { it.name.contains(text, ignoreCase = true) && (Lock.open || !isHidden(it.path)) }
        .sortedWith(
            compareByDescending<Folder> { isPinned(it.path) }
                .thenByDescending { it.name.startsWith(text, ignoreCase = true) }
                .thenByDescending { it.count },
        )

    private fun visibleSelection() = MEDIA + hidden.joinToString("") { " AND relative_path NOT LIKE ? ESCAPE '\\'" }

    private fun visibleArgs() = hidden.map { escapeLike(it) + "%" }.toTypedArray()

    private fun visibleSource() = Source(visibleSelection(), visibleArgs())

    private fun open(folder: Folder) {
        when {
            folder === allEntry -> push(Screen(Grid({ emptyList() }, visibleSource()).also { all = it }, "All"))
            folder === hiddenEntry -> requireUnlock { push(Screen(Grid({ hiddenFolders() }, null), "Hidden", hidden = true)) }
            else -> {
                val secret = isHidden(folder.path)
                val grid = { Grid({ children(folder) }, Source("$MEDIA AND relative_path LIKE ? ESCAPE '\\'", arrayOf(escapeLike(folder.path)))) }
                val view = { push(Screen(grid(), folder.name, folder.path, secret)) }
                if (secret) requireUnlock(action = view) else view()
            }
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
        prefs.edit()
            .putString(KEY_HIDDEN, hidden.joinToString("\n"))
            .putString(KEY_PINNED, pinned.joinToString("\n"))
            .apply()
        all?.source = visibleSource()
        changed()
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

    /** Shows MediaStore's folders first, then adds empty ones once the slower walk over storage finishes. */
    private fun reindex() = io.execute {
        val loaded = runCatching { queryMedia(contentResolver) }.getOrNull() ?: return@execute
        val index = buildFolders(loaded)
        val show = { found: MutableMap<String, Folder> ->
            runOnUiThread {
                rows = loaded
                folders = found
                changed()
            }
        }
        show(LinkedHashMap(index))
        runCatching { index.addEmptyFolders(storage, loaded) }.onFailure { Log.w("Veil", "Listing folders failed", it) }
        show(index)
    }

    fun loadMore(source: Source) {
        if (source.loading || !source.more) return
        source.loading = true
        val generation = source.generation
        val offset = source.items.size
        io.execute {
            val page = runCatching { source.fetch(contentResolver, offset, PAGE) }.getOrDefault(emptyList())
            runOnUiThread {
                if (generation != source.generation) return@runOnUiThread
                source.items += page
                source.finished(page, PAGE)
                changed()
            }
        }
    }

    /** Reloads every open list after files moved or went to the trash. */
    private fun reload() {
        reindex()
        for (source in stack.mapNotNull { (it.view as? Grid)?.source ?: (it.view as? Viewer)?.source }.distinct()) {
            val generation = ++source.generation
            val limit = max(source.items.size, PAGE)
            source.loading = true
            io.execute {
                val fresh = runCatching { source.fetch(contentResolver, 0, limit) }.getOrNull()
                runOnUiThread {
                    if (generation != source.generation) return@runOnUiThread
                    if (fresh != null) {
                        source.items.clear()
                        source.items += fresh
                    }
                    source.finished(fresh ?: source.items, limit)
                    changed()
                }
            }
        }
    }

    private fun changed() {
        for (screen in stack.toList()) {
            (screen.view as? Grid)?.refresh()
            (screen.view as? Viewer)?.let { if (it.source.items.isEmpty()) pop() else it.refresh() }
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

    private fun edit(media: Media) = try {
        startActivity(
            Intent(Intent.ACTION_EDIT).setDataAndType(media.uri, media.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        )
    } catch (_: ActivityNotFoundException) {
        toast("No app can edit this file")
    }

    private fun chooseFolder(items: List<Media>) {
        // While locked, hidden folders wait behind a Hidden entry that unlocks them.
        val locked = !Lock.open && hidden.isNotEmpty()
        val shown = folders.values.filter { !locked || !isHidden(it.path) }
        val pins = pinned.mapNotNull { folders[it.lowercase()] }.filter { it in shown }
        val list = pins + (shown - pins.toSet()).sortedBy { it.path.lowercase() }
        val labels = listOf("New folder") + list.map { it.path.trimEnd('/') } + listOfNotNull("Hidden".takeIf { locked })
        AlertDialog.Builder(this)
            .setTitle("Move to folder")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which == 0 -> newFolder(items)
                    which <= list.size -> move(items, list[which - 1].path)
                    else -> requireUnlock { chooseFolder(items) }
                }
            }
            .show()
    }

    private fun newFolder(items: List<Media>) {
        val parents = listOf("") + folders.values.map { it.path }.filter { Lock.open || !isHidden(it) }.sortedBy { it.lowercase() }
        val parent = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, parents.map { it.trimEnd('/').ifEmpty { "Storage" } })
        }
        val name = EditText(this).apply {
            hint = "Name"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(parent)
            addView(name)
        }
        AlertDialog.Builder(this)
            .setTitle("New folder")
            .setView(form)
            .setPositiveButton("Move") { _, _ ->
                val folder = name.text.toString().trim().trim('/')
                if (folder.isNotEmpty()) move(items, parents[parent.selectedItemPosition] + folder + "/")
            }
            .show()
    }

    private fun move(items: List<Media>, path: String) = io.execute {
        val failed = items.count { media ->
            runCatching {
                contentResolver.update(media.uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, path) }, null, null) > 0
            }.onFailure { Log.w("Veil", "Moving ${media.uri} failed", it) }.getOrDefault(false).not()
        }
        runOnUiThread {
            if (failed > 0) toast("Couldn't move some files")
            reload()
        }
    }

    /**
     * Moves media and everything inside folders to the trash, then removes the folders once empty. Trashed files
     * stay in their folder until restored or expired, so a folder holding only those stays on disk out of view.
     */
    private fun delete(media: List<Media>, chosen: List<Folder>) {
        val ids = media.mapTo(HashSet()) { it.id }
        val items = if (chosen.isEmpty()) media else rows.filter { m -> m.id in ids || chosen.any { m.path.isUnder(it.path) } }
        val run = {
            io.execute {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
                // MediaProvider only trashes items one URI at a time.
                val trashed = items.count { media ->
                    runCatching { contentResolver.update(media.uri, values, null, null) > 0 }
                        .onFailure { Log.w("Veil", "Trashing ${media.uri} failed", it) }.getOrDefault(false)
                }
                val kept = chosen.filter { prune(File(storage, it.path)) }
                runOnUiThread {
                    when {
                        trashed < items.size -> toast("Couldn't delete some files")
                        kept.isNotEmpty() -> toast("Kept ${kept.joinToString { it.name }} because of other files in it")
                    }
                    reload()
                }
            }
        }
        if (chosen.isEmpty()) return run()
        val folder = if (chosen.size == 1) "the folder" else "the folders"
        AlertDialog.Builder(this)
            .setMessage(
                when (items.size) {
                    0 -> "Delete ${if (chosen.size == 1) "the empty folder" else "the empty folders"}?"
                    1 -> "Move 1 item to the trash and delete $folder?"
                    else -> "Move ${items.size} items to the trash and delete $folder?"
                },
            )
            .setPositiveButton("Delete") { _, _ -> run() }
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
        (stack.lastOrNull()?.view as? Grid)?.mode?.finish()
        stack += screen
        show()
    }

    private fun pop() {
        val top = stack.removeLastOrNull() ?: return finish()
        (top.view as? Viewer)?.stop()
        if (top.view === all) all = null
        if (stack.isEmpty()) finish() else show()
    }

    private fun back() {
        val grid = stack.lastOrNull()?.view as? Grid
        if (grid?.mode != null) grid.mode?.finish() else pop()
    }

    /** Takes over back only when it should do something other than leave Veil. */
    private fun updateBack() {
        val needed = stack.size > 1 || viewing || (stack.lastOrNull()?.view as? Grid)?.mode != null
        if (needed == backRegistered) return
        if (needed) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback)
        backRegistered = needed
    }

    private fun show() {
        val top = stack.last()
        holder.removeAllViews()
        holder.addView(top.view)
        actionBar!!.apply {
            title = top.title
            setDisplayShowTitleEnabled(top.title != null)
            setDisplayHomeAsUpEnabled(stack.size > 1)
            show()
        }
        window.insetsController?.show(WindowInsets.Type.systemBars())
        scrim.visibility = if (top.view is Viewer) View.GONE else View.VISIBLE
        setRecentsScreenshotEnabled(stack.none { it.hidden })
        updateBack()
        pad()
        // Grids share one menu kind, since rebuilding the menu would drop an expanded search field.
        val kind = when (val view = top.view) {
            is Viewer -> if ((view.media?.id ?: -1) < 0) 1 else 2
            is Grid -> if (top.parent != null) 3 else 4
            else -> 0
        }
        if (kind != menuKind) {
            menuKind = kind
            invalidateOptionsMenu()
        } else {
            syncSearch()
        }
    }

    private fun syncSearch() {
        val item = searchItem ?: return
        if (stack.last().view !== search) {
            item.collapseActionView()
            return
        }
        if (expanding || item.isActionViewExpanded) return
        item.expandActionView()
        (item.actionView as SearchView).apply {
            setQuery(searchText, false)
            if (searchText.isNotEmpty()) clearFocus()
        }
    }

    private fun pad() {
        val view = stack.lastOrNull()?.view ?: return
        if (view is Viewer) return
        // In overlay mode the top inset already includes the action bar.
        view.setPadding(0, bars.top, 0, bars.bottom + dp(8))
    }

    fun toggleChrome() {
        val bar = actionBar!!
        if (bar.isShowing) {
            bar.hide()
            window.insetsController?.hide(WindowInsets.Type.systemBars())
        } else {
            bar.show()
            window.insetsController?.show(WindowInsets.Type.systemBars())
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        searchItem = null
        val top = stack.lastOrNull() ?: return true
        when (val view = top.view) {
            is Viewer -> {
                menu.add(0, SHARE, 0, "Share").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, EDIT, 0, "Edit").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                if ((view.media?.id ?: -1) >= 0) {
                    menu.add(0, MOVE, 0, "Move to folder")
                    menu.add(0, DELETE, 0, "Delete")
                }
            }
            is Grid -> {
                val field = SearchView(this).apply {
                    queryHint = "Search"
                    setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                        override fun onQueryTextChange(text: String): Boolean {
                            // Collapsing the field clears it, which must not drop the query while a result is open.
                            if (text.trim() == searchText || stack.lastOrNull()?.view !== search) return true
                            searchText = text.trim()
                            search?.source = null
                            return true
                        }

                        override fun onQueryTextSubmit(text: String): Boolean {
                            clearFocus()
                            runSearch(text.trim())
                            return true
                        }
                    })
                }
                searchItem = menu.add(0, SEARCH, 0, "Search").setIcon(android.R.drawable.ic_menu_search).setActionView(field).apply {
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS or MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW)
                    setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
                        override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                            if (stack.last().view !== search) {
                                searchText = ""
                                search = Grid({ matches(searchText) }, null)
                                expanding = true
                                push(Screen(search!!))
                                expanding = false
                            }
                            return true
                        }

                        override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                            if (stack.lastOrNull()?.view === search) pop()
                            return true
                        }
                    })
                }
                if (Lock.open) menu.add(0, LOCK, 0, "Lock").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                if (top.parent != null) menu.add(0, NEW_FOLDER, 0, "New folder")
                menu.add(0, SETTINGS, 0, "Settings")
                if (view === search) field.post(::syncSearch)
            }
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> pop()
            SETTINGS -> push(Screen(settingsView(), "Settings"))
            NEW_FOLDER -> stack.last().parent?.let(::createFolder)
            LOCK -> lock()
            SHARE, EDIT, MOVE, DELETE -> act(item.itemId, listOfNotNull((stack.last().view as? Viewer)?.media))
            else -> return false
        }
        return true
    }

    private fun runSearch(text: String) {
        val grid = search ?: return
        io.execute {
            val byFile = rows.byFile()
            val ids = runCatching { immichPaths(contentResolver, text) }.getOrDefault(emptyList())
                .mapNotNull { byFile.match(it)?.id }.distinct()
            runOnUiThread { if (searchText == text && search === grid) grid.source = Source(visibleSelection(), visibleArgs(), ids) }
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
                folder === allEntry -> "All"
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
     * Folder tiles followed by the media of a [Source]. Long press selects a tile, and dragging on extends the
     * selection over the range from it, scrolling near the edges.
     */
    private inner class Grid(private val folderTiles: () -> List<Folder>, source: Source?) : GridView(this@MainActivity) {
        var source = source
            set(value) {
                field = value
                mode?.finish()
                value?.let(::loadMore)
                refresh()
            }
        private var tiles: List<Folder> = emptyList()
        private var ambiguous: Set<String> = emptySet()
        private val selected = LinkedHashSet<Any>()
        var mode: ActionMode? = null
        private var anchor = -1
        private var adding = true
        private var base: Set<Any> = emptySet()
        private var touchX = 0f
        private var touchY = 0f

        private val tilesAdapter = object : BaseAdapter() {
            override fun getCount() = tiles.size + (this@Grid.source?.items?.size ?: 0)
            override fun getItem(position: Int) = item(position)
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tile = convertView as? Tile ?: Tile()
                when (val item = item(position)) {
                    is Folder -> tile.bind(item.cover, label(item, item.name.lowercase() in ambiguous), key(item) in selected)
                    is Media -> tile.bind(item, null, item.id in selected)
                }
                return tile
            }
        }

        private val actions = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu) = true

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.clear()
                val folders = chosenFolders()
                if (folders.isEmpty()) {
                    menu.add(0, SHARE, 0, "Share")
                    menu.add(0, MOVE, 0, "Move to folder")
                } else if (folders.size == 1 && selected.size == 1) {
                    val folder = folders[0]
                    val pin = pinned.indexOfFirst { it.equals(folder.path, ignoreCase = true) }
                    if (hidden.none { folder.path.isUnder(it) && !it.equals(folder.path, ignoreCase = true) }) {
                        menu.add(0, HIDE, 0, if (isHidden(folder.path)) "Unhide" else "Hide")
                    }
                    menu.add(0, PIN, 0, if (pin >= 0) "Unpin" else "Pin")
                    if (pin > 0) menu.add(0, UP, 0, "Move up")
                    if (pin >= 0 && pin < pinned.size - 1) menu.add(0, DOWN, 0, "Move down")
                }
                menu.add(0, DELETE, 0, "Delete")
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val media = chosenMedia()
                val folders = chosenFolders()
                when (item.itemId) {
                    SHARE, MOVE -> act(item.itemId, media)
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
            numColumns = COLUMNS
            stretchMode = STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(2)
            verticalSpacing = dp(2)
            clipToPadding = false
            adapter = tilesAdapter
            setOnItemClickListener { _, _, position, _ ->
                val item = item(position)
                when {
                    mode != null -> key(item)?.let {
                        if (!selected.remove(it)) selected.add(it)
                        update()
                    }
                    item is Folder -> open(item)
                    item is Media -> push(Screen(Viewer(this@MainActivity, this.source!!, position - tiles.size), hidden = stack.last().hidden))
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val key = key(item(position)) ?: return@setOnItemLongClickListener true
                if (!selected.remove(key)) selected.add(key)
                anchor = position
                adding = key in selected
                base = HashSet(selected)
                update()
                true
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, state: Int) {}
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    if (first + visible >= total - COLUMNS * 8) this@Grid.source?.let(::loadMore)
                }
            })
            source?.let(::loadMore)
            refresh()
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (anchor < 0) return super.onTouchEvent(ev)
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
            val position = pointToPosition(touchX.toInt(), touchY.toInt())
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
            allEntry, hiddenEntry -> null
            is Folder -> item.path.lowercase()
            else -> null
        }

        private fun chosenMedia() = source?.items.orEmpty().filter { it.id in selected }

        private fun chosenFolders() = tiles.filter { key(it) in selected }

        fun item(position: Int): Any = tiles.getOrNull(position) ?: source!!.items[position - tiles.size]

        fun refresh() {
            tiles = folderTiles()
            ambiguous = tiles.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys
            tilesAdapter.notifyDataSetChanged()
        }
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
        private var media: Media? = null
        private var signal: CancellationSignal? = null

        init {
            setBackgroundColor(0xFF1A1A1A.toInt())
            addView(image, LayoutParams(-1, -1))
            addView(label, LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(play, LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)

        fun bind(item: Media?, text: CharSequence?, checked: Boolean) {
            label.text = text
            label.visibility = if (text == null) GONE else VISIBLE
            play.visibility = if (text == null && item?.video == true) VISIBLE else GONE
            foreground = if (checked) selection else null
            if (item?.uri == media?.uri) return
            media = item
            signal?.cancel()
            val cached = item?.let { thumbs.get(it.id) }
            image.setImageBitmap(cached)
            if (item == null || cached != null) return
            val s = CancellationSignal().also { signal = it }
            thumbIo.execute {
                if (s.isCanceled) return@execute
                val bitmap = runCatching { contentResolver.loadThumbnail(item.uri, Size(thumbSize, thumbSize), s) }.getOrNull()
                    ?: return@execute
                thumbs.put(item.id, bitmap)
                image.post { if (media?.uri == item.uri) image.setImageBitmap(bitmap) }
            }
        }
    }
}
