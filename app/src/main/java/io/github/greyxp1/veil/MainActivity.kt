package io.github.greyxp1.veil

import android.Manifest
import android.app.Activity
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private val hidden = LinkedHashSet<String>()
    private val pinned = ArrayList<String>()
    private var folders: Map<String, Folder> = emptyMap()
    private var shown: List<Folder> = emptyList()
    private var filter = ""
    private val adapter = FolderAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        prefs = try {
            @Suppress("DEPRECATION")
            getSharedPreferences(PREFS, MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            root.addView(TextView(this).apply {
                text = "Enable Veil in Vector for MediaProvider, then reopen it."
                setPadding(dp(16), dp(12), dp(16), dp(12))
            })
            getSharedPreferences(PREFS, MODE_PRIVATE)
        }
        hidden += parsePaths(prefs.getString(KEY_HIDDEN, null))
        pinned += parsePaths(prefs.getString(KEY_PINNED, null))

        val immich = immich()
        for ((key, label, variation) in listOf(
            Triple(KEY_SERVER, "Immich server URL", InputType.TYPE_TEXT_VARIATION_URI),
            Triple(KEY_API_KEY, "Immich API key", InputType.TYPE_TEXT_VARIATION_PASSWORD),
        )) {
            root.addView(field(label, InputType.TYPE_CLASS_TEXT or variation) {
                saveImmich(key, it)
            }.apply { setText(immich.getProperty(key)) }, fieldParams())
        }
        root.addView(field("Search folders", InputType.TYPE_CLASS_TEXT) {
            filter = it
            refresh()
        }, fieldParams())
        root.addView(ListView(this).apply { adapter = this@MainActivity.adapter }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        val permissions = arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        if (permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) load()
        else requestPermissions(permissions, 0)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        load()
    }

    private fun load() = thread {
        val loaded = buildFolders(queryMedia(contentResolver))
        runOnUiThread {
            folders = loaded
            refresh()
        }
    }

    private fun refresh() {
        val pins = pinned.map { folders[it.lowercase()] ?: Folder(it) }
        val rest = folders.values
            .filter { f -> pinned.none { it.equals(f.path, ignoreCase = true) } }
            .filter { filter.isEmpty() || it.path.contains(filter, ignoreCase = true) }
            .sortedBy { it.path.lowercase() }
        shown = pins.filter { filter.isEmpty() || it.path.contains(filter, ignoreCase = true) } + rest
        adapter.notifyDataSetChanged()
    }

    private fun save() {
        prefs.edit()
            .putString(KEY_HIDDEN, hidden.joinToString("\n"))
            .putString(KEY_PINNED, pinned.joinToString("\n"))
            .apply()
        refresh()
    }

    private fun movePin(path: String, by: Int) {
        val from = pinned.indexOf(path)
        val to = from + by
        if (from < 0 || to !in pinned.indices) return
        pinned.add(to, pinned.removeAt(from))
        save()
    }

    private fun field(label: String, type: Int, onChange: (String) -> Unit) = EditText(this).apply {
        hint = label
        inputType = type
        addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = onChange(s.toString().trim())
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
        })
    }

    private fun fieldParams() = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(8), dp(12), 0) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private class Row(
        val view: LinearLayout,
        val title: TextView,
        val detail: TextView,
        val hide: CheckBox,
        val pin: CheckBox,
        val up: Button,
        val down: Button,
    )

    private inner class FolderAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.tag as? Row ?: createRow()
            val folder = shown[position]
            val isPinned = folder.path in pinned
            row.title.text = folder.name
            row.detail.text = "${folder.path}  ${folder.count}"
            row.hide.setOnCheckedChangeListener(null)
            row.pin.setOnCheckedChangeListener(null)
            row.hide.isChecked = folder.path in hidden
            row.pin.isChecked = isPinned
            row.hide.setOnCheckedChangeListener { _, checked ->
                if (checked) hidden += folder.path else hidden -= folder.path
                save()
            }
            row.pin.setOnCheckedChangeListener { _, checked ->
                if (checked) pinned += folder.path else pinned -= folder.path
                save()
            }
            row.up.visibility = if (isPinned) View.VISIBLE else View.GONE
            row.down.visibility = row.up.visibility
            row.up.setOnClickListener { movePin(folder.path, -1) }
            row.down.setOnClickListener { movePin(folder.path, 1) }
            return row.view
        }

        private fun createRow(): Row {
            val title = TextView(this@MainActivity).apply { setTypeface(typeface, Typeface.BOLD) }
            val detail = TextView(this@MainActivity).apply { alpha = 0.7f; textSize = 12f }
            val labels = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(detail)
            }
            val hide = CheckBox(this@MainActivity).apply { text = "Hide" }
            val pin = CheckBox(this@MainActivity).apply { text = "Pin" }
            val up = Button(this@MainActivity).apply { text = "↑"; minWidth = 0; minimumWidth = dp(40) }
            val down = Button(this@MainActivity).apply { text = "↓"; minWidth = 0; minimumWidth = dp(40) }
            val view = LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(6), dp(8), dp(6))
                addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                addView(up)
                addView(down)
                addView(hide)
                addView(pin)
            }
            return Row(view, title, detail, hide, pin, up, down).also { view.tag = it }
        }
    }
}
