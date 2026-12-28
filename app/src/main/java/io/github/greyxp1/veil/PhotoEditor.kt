package io.github.greyxp1.veil

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Gainmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.exifinterface.media.ExifInterface
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.io.IOException
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import com.google.android.material.R as M

private const val MAX_ZOOM = 8f
private const val TEXT_SIZE = 100f
private val FULL = RectF(0f, 0f, 1f, 1f)

private enum class Tool(val label: String, val icon: Int) {
    CROP("Crop", R.drawable.ic_crop),
    ADJUST("Adjust", R.drawable.ic_tune),
    DRAW("Draw", R.drawable.ic_draw),
    TEXT("Text", R.drawable.ic_text),
}

private enum class Brush(val label: String, val icon: Int, val widen: Float) {
    PEN("Pen", R.drawable.ic_pen, 1f),
    HIGHLIGHTER("Highlighter", R.drawable.ic_highlighter, 3f),
    ERASER("Eraser", R.drawable.ic_eraser, 3f),
}

/** The long side over the short side, with 0 for the photo's own ratio. */
private enum class Ratio(val label: String, val value: Float?) {
    FREE("Free", null),
    ORIGINAL("Original", 0f),
    SQUARE("Square", 1f),
    FOUR_THREE("4:3", 4 / 3f),
    SIXTEEN_NINE("16:9", 16 / 9f),
}

private val TONES = listOf("Brightness", "Contrast", "Saturation", "Warmth", "Tint")

private val COLORS = listOf(
    "White" to Color.WHITE,
    "Black" to Color.BLACK,
    "Red" to 0xFFF44336.toInt(),
    "Orange" to 0xFFFF9800.toInt(),
    "Yellow" to 0xFFFFEB3B.toInt(),
    "Green" to 0xFF4CAF50.toInt(),
    "Blue" to 0xFF2196F3.toInt(),
    "Purple" to 0xFF9C27B0.toInt(),
)

private class Stroke(val brush: Brush, val color: Int, val width: Float, val path: Path)

/** Text centred on the origin, which [matrix] places in the photo. */
private class Label(val text: String, val color: Int, val matrix: Matrix) {
    private val lines = text.lines()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TEXT_SIZE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        color = this@Label.color
    }
    val bounds = run {
        val x = lines.maxOf(paint::measureText) / 2
        val y = lines.size * paint.fontSpacing / 2
        RectF(-x, -y, x, y)
    }

    fun draw(canvas: Canvas, filter: ColorFilter?) {
        paint.colorFilter = filter
        canvas.save()
        canvas.concat(matrix)
        lines.forEachIndexed { i, line -> canvas.drawText(line, 0f, bounds.top + i * paint.fontSpacing - paint.ascent(), paint) }
        canvas.restore()
    }
}

/**
 * Everything done to a photo. It's flipped before it's turned, [crop] is in fractions of the result, and drawings use the
 * pixels of the unedited photo, so they stay on what they were drawn over.
 */
private data class Edit(
    val turns: Int = 0,
    val flipped: Boolean = false,
    val crop: RectF = FULL,
    val ratio: Ratio = Ratio.FREE,
    val tones: List<Float> = TONES.map { 0f },
    val strokes: List<Stroke> = emptyList(),
    val labels: List<Label> = emptyList(),
) {
    fun turnedWidth(w: Int, h: Int) = if (turns % 2 == 0) w else h
    fun turnedHeight(w: Int, h: Int) = if (turns % 2 == 0) h else w

    /** Maps the photo's pixels to those of the flipped and turned one. */
    fun turn(w: Int, h: Int) = Matrix().apply {
        setTranslate(-w / 2f, -h / 2f)
        if (flipped) postScale(-1f, 1f)
        postRotate(90f * turns)
        postTranslate(turnedWidth(w, h) / 2f, turnedHeight(w, h) / 2f)
    }

    /** The pixels of the turned photo that [crop] keeps. */
    fun kept(w: Int, h: Int): Rect {
        val tw = turnedWidth(w, h)
        val th = turnedHeight(w, h)
        val left = (crop.left * tw).roundToInt().coerceIn(0, tw - 1)
        val top = (crop.top * th).roundToInt().coerceIn(0, th - 1)
        return Rect(left, top, (crop.right * tw).roundToInt().coerceIn(left + 1, tw), (crop.bottom * th).roundToInt().coerceIn(top + 1, th))
    }

    fun aspect(w: Int, h: Int): Float? {
        val tw = turnedWidth(w, h).toFloat()
        val th = turnedHeight(w, h).toFloat()
        val long = ratio.value ?: return null
        return if (long == 0f) tw / th else if (tw >= th) long else 1 / long
    }

    fun toneFilter(): ColorFilter? {
        if (tones.all { it == 0f }) return null
        val (brightness, contrast, saturation, warmth, tint) = tones
        val light = 2f.pow(brightness)
        val k = if (contrast < 0) 1 + contrast * 0.7f else 1 + contrast
        val lift = 127.5f * (1 - k)
        return ColorMatrixColorFilter(ColorMatrix().apply {
            setScale(light * (1 + 0.25f * warmth), light * (1 - 0.2f * tint), light * (1 - 0.25f * warmth), 1f)
            postConcat(ColorMatrix(floatArrayOf(k, 0f, 0f, 0f, lift, 0f, k, 0f, 0f, lift, 0f, 0f, k, 0f, lift, 0f, 0f, 0f, 1f, 0f)))
            postConcat(ColorMatrix().apply { setSaturation(1 + saturation) })
        })
    }

    /** Draws the photo of [w] by [h] pixels and what was added to it. [gain] draws its HDR gain map, where added things get no gain. */
    fun draw(canvas: Canvas, photo: Bitmap, w: Int, h: Int, extra: Stroke? = null, gain: Boolean = false) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // Only a gain map with a single alpha channel uses this.
        paint.color = Color.WHITE
        if (!gain) paint.colorFilter = toneFilter()
        canvas.drawBitmap(photo, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), paint)

        val drawn = if (extra == null) strokes else strokes + extra
        val erases = drawn.any { it.brush == Brush.ERASER }
        if (erases) canvas.saveLayer(null, null)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (stroke in drawn) {
            ink.color = if (gain) Color.BLACK else stroke.color
            ink.alpha = if (stroke.brush == Brush.HIGHLIGHTER) 0x66 else 0xFF
            ink.strokeWidth = stroke.width
            ink.xfermode = if (stroke.brush == Brush.ERASER) PorterDuffXfermode(PorterDuff.Mode.CLEAR) else null
            canvas.drawPath(stroke.path, ink)
        }
        if (erases) canvas.restore()
        val filter = if (gain) PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN) else null
        for (label in labels) label.draw(canvas, filter)
    }

    fun render(photo: Bitmap): Bitmap {
        val w = photo.width
        val h = photo.height
        val kept = kept(w, h)
        fun canvas(out: Bitmap) = Canvas(out).apply {
            scale(out.width / kept.width().toFloat(), out.height / kept.height().toFloat())
            translate(-kept.left.toFloat(), -kept.top.toFloat())
            concat(turn(w, h))
        }
        val out = Bitmap.createBitmap(kept.width(), kept.height(), Bitmap.Config.ARGB_8888, photo.hasAlpha(), photo.colorSpace!!)
        draw(canvas(out), photo, w, h)
        val gain = photo.gainmap ?: return out
        val scale = max(gain.gainmapContents.width, gain.gainmapContents.height) / max(w, h).toFloat()
        val contents = Bitmap.createBitmap(
            (kept.width() * scale).roundToInt().coerceAtLeast(1), (kept.height() * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
        )
        contents.eraseColor(Color.BLACK)
        draw(canvas(contents), gain.gainmapContents, w, h, gain = true)
        out.gainmap = Gainmap(contents).apply {
            gain.ratioMin.let { setRatioMin(it[0], it[1], it[2]) }
            gain.ratioMax.let { setRatioMax(it[0], it[1], it[2]) }
            gain.gamma.let { setGamma(it[0], it[1], it[2]) }
            gain.epsilonSdr.let { setEpsilonSdr(it[0], it[1], it[2]) }
            gain.epsilonHdr.let { setEpsilonHdr(it[0], it[1], it[2]) }
            displayRatioForFullHdr = gain.displayRatioForFullHdr
            minDisplayRatioForHdrTransition = gain.minDisplayRatioForHdrTransition
        }
        return out
    }
}

/** Whether [PhotoEditor] can edit this. Formats Android can't write are saved as JPEG copies. */
val Media.editablePhoto get() = writableExif || mime == "image/heic" || mime == "image/heif" || mime == "image/avif"

/** Built-in photo editor supporting crop, rotation, colour adjustments, drawing and text. */
@SuppressLint("ViewConstructor")
class PhotoEditor(private val activity: MainActivity, val media: Media) : LinearLayout(activity.dark) {
    private val dp = resources.displayMetrics.density
    private var photo: Bitmap? = null

    // The size of the photo itself, which the preview may have less of.
    private var photoWidth = 0
    private var photoHeight = 0

    private val start = Edit(turns = media.pngRotation / 90)
    private val history = arrayListOf(start)
    private var at = 0
    private var edit = start
    private var tool = Tool.CROP
    private var brush = Brush.PEN
    private var brushSize = 6f
    private var color = COLORS[2].second
    private var tone = 0
    private var selected: Label? = null

    private val stage = Stage()
    private val cropFrame = CropFrame(context, stage::pictureRect)
    private val refreshers = ArrayList<() -> Unit>()

    val changed get() = edit != start
    val canUndo get() = at > 0
    val canRedo get() = at < history.lastIndex

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)
        addView(FrameLayout(context).apply {
            addView(stage)
            addView(cropFrame)
        }, LayoutParams(-1, 0, 1f))

        val panel = editorPanel(context)
        for ((owner, options) in listOf(
            Tool.CROP to cropOptions(), Tool.ADJUST to adjustOptions(), Tool.DRAW to drawOptions(), Tool.TEXT to textOptions(),
        )) {
            panel.addView(options)
            refreshers += { options.visibility = if (tool == owner) VISIBLE else GONE }
        }
        panel.addView(row().apply {
            for (t in Tool.entries) {
                addView(tab(t), LayoutParams(0, -1, 1f))
            }
        }, LayoutParams(-1, (60 * dp).toInt()).apply { topMargin = (6 * dp).toInt() })
        addView(panel, LayoutParams(-1, -2))

        cropFrame.onRelease = {
            edit = edit.copy(crop = RectF(cropFrame.rect))
            commit()
        }
        refresh()
        load()
    }

    private fun load() {
        val limit = min(max(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 2, 4096)
        activity.io.execute {
            var w = 0
            var h = 0
            val loaded = runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(activity.contentResolver, media.uri)) { decoder, info, _ ->
                    w = info.size.width
                    h = info.size.height
                    val k = min(1f, limit.toFloat() / max(w, h))
                    decoder.setTargetSize((w * k).toInt().coerceAtLeast(1), (h * k).toInt().coerceAtLeast(1))
                }
            }.onFailure { Log.w("Veil", "Opening ${media.uri} for editing failed", it) }.getOrNull()
            post {
                if (loaded == null) return@post activity.toast("Couldn't open the photo")
                loaded.setHasMipMap(true)
                photo = loaded
                photoWidth = w
                photoHeight = h
                refresh()
            }
        }
    }

    // State

    private fun commit() {
        if (edit != history[at]) {
            while (canRedo) history.removeLast()
            history += edit
            at++
        }
        refresh()
        activity.refreshMenu()
    }

    fun undo() = step(-1)

    fun redo() = step(1)

    private fun step(by: Int) {
        if (at + by !in history.indices) return
        at += by
        edit = history[at]
        selected = null
        stage.resetZoom()
        refresh()
        activity.refreshMenu()
    }

    private fun refresh() {
        refreshers.forEach { it() }
        cropFrame.visibility = if (tool == Tool.CROP && photo != null) VISIBLE else GONE
        cropFrame.rect = RectF(edit.crop)
        cropFrame.aspect = if (photo == null) null else edit.aspect(photoWidth, photoHeight)
        stage.invalidate()
    }

    private fun choose(next: Tool) {
        tool = next
        selected = null
        stage.resetZoom()
        refresh()
    }

    // Controls

    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER }

    private fun options(vararg rows: View) = LinearLayout(context).apply {
        orientation = VERTICAL
        // The same height for every tool keeps the photo in place while switching between them.
        for (row in rows) addView(row, LayoutParams(-1, (56 * dp).toInt()))
    }

    private fun LinearLayout.place(view: View) =
        addView(view, LayoutParams(-2, -2).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })

    private fun scrolling(content: LinearLayout) = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength((24 * dp).toInt())
        isFillViewport = true
        addView(content, FrameLayout.LayoutParams(-2, -1))
    }

    private fun toggle(button: MaterialButton, checked: () -> Boolean) = button.apply {
        isCheckable = true
        isToggleCheckedStateOnClick = false
        refreshers += { isChecked = checked() }
    }

    private fun tab(owner: Tool) = TextView(context).apply {
        val content = choiceColors(M.attr.colorOnSecondaryContainer, context.color(M.attr.colorOnSurfaceVariant))
        text = owner.label
        gravity = Gravity.CENTER_HORIZONTAL
        setTextAppearance(M.style.TextAppearance_Material3_LabelMedium)
        setTextColor(content)
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, owner.icon, 0, 0)
        compoundDrawableTintList = content
        compoundDrawablePadding = (2 * dp).toInt()
        setPadding(0, (8 * dp).toInt(), 0, 0)
        background = choiceBackground()
        setOnClickListener { choose(owner) }
        refreshers += { isSelected = tool == owner }
    }

    private fun choiceBackground() = GradientDrawable().apply {
        cornerRadius = 20 * dp
        color = choiceColors(M.attr.colorSecondaryContainer, Color.TRANSPARENT)
    }

    /** Colours for a tab or button whether it's the chosen one or not. */
    private fun choiceColors(chosen: Int, other: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(context.color(chosen), context.color(chosen), other),
    )

    /** A button for one of several choices, filled only while it's the chosen one. */
    private fun ViewGroup.choice(label: String, checked: () -> Boolean, onClick: () -> Unit) = toggle(pill(label, onClick = onClick), checked).apply {
        backgroundTintList = choiceColors(M.attr.colorSecondaryContainer, Color.TRANSPARENT)
        setTextColor(choiceColors(M.attr.colorOnSecondaryContainer, context.color(M.attr.colorOnSurfaceVariant)))
        minWidth = 0
        minimumWidth = 0
        setPadding((14 * dp).toInt(), paddingTop, (14 * dp).toInt(), paddingBottom)
    }

    private fun cropOptions(): View {
        val actions = row().apply {
            place(pill("Rotate", R.drawable.ic_rotate) {
                edit = edit.copy(turns = (edit.turns + 1) % 4, crop = edit.crop.turned())
                commit()
            })
            place(pill("Flip", R.drawable.ic_flip) {
                // Flipping what's on screen turns the other way underneath.
                val crop = edit.crop
                edit = edit.copy(turns = (4 - edit.turns) % 4, flipped = !edit.flipped, crop = RectF(1 - crop.right, crop.top, 1 - crop.left, crop.bottom))
                commit()
            })
            place(pill("Reset") {
                edit = edit.copy(turns = start.turns, flipped = false, crop = FULL, ratio = Ratio.FREE)
                commit()
            }.also { button ->
                refreshers += { button.isEnabled = edit.copy(tones = start.tones, strokes = start.strokes, labels = start.labels) != start }
            })
        }
        val ratios = row().apply {
            for (ratio in Ratio.entries) addView(choice(ratio.label, { edit.ratio == ratio }) { choose(ratio) })
        }
        return options(actions, scrolling(ratios))
    }

    private fun choose(ratio: Ratio) {
        if (photo == null) return
        edit = edit.copy(ratio = ratio)
        edit.aspect(photoWidth, photoHeight)?.let {
            val relative = it * edit.turnedHeight(photoWidth, photoHeight) / edit.turnedWidth(photoWidth, photoHeight)
            val x = min(1f, relative) / 2
            val y = min(1f, 1 / relative) / 2
            edit = edit.copy(crop = RectF(0.5f - x, 0.5f - y, 0.5f + x, 0.5f + y))
        }
        commit()
    }

    private fun adjustOptions(): View {
        val slider = Slider(context).apply {
            valueFrom = -100f
            valueTo = 100f
            stepSize = 1f
            isTickVisible = false
            isCentered = true
            addOnChangeListener { _, value, fromUser ->
                if (!fromUser) return@addOnChangeListener
                edit = edit.copy(tones = edit.tones.toMutableList().also { it[tone] = value / 100 })
                stage.invalidate()
            }
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) {}
                override fun onStopTrackingTouch(slider: Slider) = commit()
            })
        }
        refreshers += {
            slider.value = (edit.tones[tone] * 100).roundToInt().toFloat()
            slider.contentDescription = TONES[tone]
        }
        val tones = row().apply {
            TONES.forEachIndexed { i, label ->
                addView(choice(label, { tone == i }) {
                    tone = i
                    refresh()
                })
            }
        }
        // The slider picks its own height, so it can't be a row itself.
        return options(scrolling(tones), FrameLayout(context).apply { addView(slider, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)) })
    }

    private fun drawOptions(): View {
        val brushes = row().apply {
            for (b in Brush.entries) {
                addView(ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    setImageResource(b.icon)
                    imageTintList = choiceColors(M.attr.colorOnSecondaryContainer, context.color(M.attr.colorOnSurfaceVariant))
                    background = choiceBackground()
                    contentDescription = b.label
                    tooltipText = b.label
                    setOnClickListener {
                        brush = b
                        refresh()
                    }
                    refreshers += { isSelected = brush == b }
                }, LayoutParams((52 * dp).toInt(), (44 * dp).toInt()))
            }
            addView(Slider(context).apply {
                valueFrom = 2f
                valueTo = 30f
                stepSize = 1f
                isTickVisible = false
                value = brushSize
                contentDescription = "Size"
                addOnChangeListener { _, value, _ -> brushSize = value }
            }, LayoutParams(0, -2, 1f))
        }
        return options(brushes, swatches())
    }

    private fun textOptions(): View {
        val actions = row().apply {
            place(pill("Add text", R.drawable.ic_text) { ask(null, stage.width / 2f, stage.height / 2f) })
            place(whenSelected(pill("Edit", R.drawable.ic_edit) { selected?.let { ask(it) } }))
            place(whenSelected(pill("Delete", R.drawable.ic_delete) { selected?.let { replace(it, null) } }))
        }
        return options(actions, swatches())
    }

    private fun whenSelected(button: View) = button.also { refreshers += { it.visibility = if (selected != null) VISIBLE else GONE } }

    private fun swatches() = row().apply {
        for ((name, value) in COLORS) {
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(value)
            }
            addView(FrameLayout(context).apply {
                contentDescription = name
                addView(View(context).apply { background = circle }, FrameLayout.LayoutParams((32 * dp).toInt(), (32 * dp).toInt(), Gravity.CENTER))
                setOnClickListener {
                    color = value
                    val label = selected
                    if (label != null) replace(label, Label(label.text, value, label.matrix)) else refresh()
                }
            }, LayoutParams(0, -1, 1f))
            refreshers += {
                val chosen = color == value
                circle.setStroke(((if (chosen) 4 else 1) * dp).toInt(), context.color(if (chosen) androidx.appcompat.R.attr.colorPrimary else M.attr.colorOutline))
            }
        }
    }

    // Text

    /** Swaps [old] for [new], which stays selected, or removes it. */
    private fun replace(old: Label, new: Label?) {
        edit = edit.copy(labels = edit.labels.mapNotNull { if (it === old) new else it })
        selected = new
        commit()
    }

    private fun ask(label: Label?, x: Float = 0f, y: Float = 0f) {
        if (photo == null) return
        val field = LayoutInflater.from(context).inflate(R.layout.field, FrameLayout(context), false) as TextInputLayout
        val input = field.editText!!
        field.hint = "Text"
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        input.setText(label?.text)
        input.setSelection(input.length())
        val content = FrameLayout(context).apply {
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(field)
        }
        MaterialAlertDialogBuilder(context).setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(if (label == null) "Add" else "Done") { _, _ ->
                val text = input.text.toString().trim()
                when {
                    label != null -> replace(label, if (text.isEmpty()) null else Label(text, label.color, label.matrix))
                    text.isNotEmpty() -> {
                        val new = stage.place(text, x, y)
                        edit = edit.copy(labels = edit.labels + new)
                        selected = new
                        commit()
                    }
                }
            }
            .show().window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        input.requestFocus()
    }

    /** Writes the edited photo to [out]. A photo that was only turned keeps its pixels as they are. */
    fun saveTo(out: File, original: File) {
        val edit = edit
        if (media.writableExif && edit.copy(turns = start.turns) == start) {
            original.copyTo(out, overwrite = true)
            rewriteExif(out, activity.cacheDir) {
                if (getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == ExifInterface.ORIENTATION_UNDEFINED) resetOrientation()
                rotate((edit.turns - start.turns + 4) % 4 * 90)
            }
            return
        }
        val photo = ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, _, _ -> decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
        val format = when (media.mime) {
            "image/png" -> Bitmap.CompressFormat.PNG
            "image/webp" -> Bitmap.CompressFormat.WEBP_LOSSLESS
            else -> Bitmap.CompressFormat.JPEG
        }
        val written = out.outputStream().use { edit.render(photo).compress(format, 95, it) }
        if (!written) throw IOException("Couldn't encode $out")
        copyExif(original, out)
    }

    /** The photo under the crop frame, with zooming, drawing and text for the other tools. */
    private inner class Stage : View(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val zoom = Matrix()
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * dp
            pathEffect = DashPathEffect(floatArrayOf(6 * dp, 4 * dp), 0f)
            setShadowLayer(2 * dp, 0f, 0f, Color.BLACK)
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = context.color(androidx.appcompat.R.attr.colorPrimary)
            setShadowLayer(2 * dp, 0f, 0f, Color.BLACK)
        }
        private var stroke: Stroke? = null
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var moved = false
        private var resizing = false
        private var hadSelection = false
        private var fingers: FloatArray? = null
        private var pinched = false

        private fun area() = if (tool == Tool.CROP) {
            Rect(0, 0, edit.turnedWidth(photoWidth, photoHeight), edit.turnedHeight(photoWidth, photoHeight))
        } else edit.kept(photoWidth, photoHeight)

        fun pictureRect(): RectF = if (photo == null) RectF() else area().let { fitPicture(it.width().toFloat(), it.height().toFloat()) }

        /** Maps the photo's pixels to this view. */
        private fun placement() = edit.turn(photoWidth, photoHeight).apply {
            postConcat(Matrix().apply { setRectToRect(RectF(area()), pictureRect(), Matrix.ScaleToFit.FILL) })
            postConcat(zoom)
        }

        private fun Matrix.inverse() = Matrix().also(::invert)

        fun resetZoom() = zoom.reset()

        override fun onDraw(canvas: Canvas) {
            val photo = photo ?: return
            val placement = placement()
            canvas.save()
            canvas.clipRect(pictureRect().also(zoom::mapRect))
            canvas.concat(placement)
            edit.draw(canvas, photo, photoWidth, photoHeight, stroke)
            canvas.restore()
            selected?.let { label ->
                val c = corners(label, placement)
                canvas.drawPath(Path().apply {
                    moveTo(c[0], c[1])
                    for (i in 1..3) lineTo(c[i * 2], c[i * 2 + 1])
                    close()
                }, boxPaint)
                canvas.drawCircle(c[4], c[5], 9 * dp, knobPaint)
            }
        }

        /** The corners of a label's box in this view, clockwise from the top left, with the resizing knob on the third. */
        private fun corners(label: Label, placement: Matrix): FloatArray {
            val m = Matrix(label.matrix).apply { postConcat(placement) }
            val b = RectF(label.bounds).apply { inset(-TEXT_SIZE / 5, -TEXT_SIZE / 10) }
            return floatArrayOf(b.left, b.top, b.right, b.top, b.right, b.bottom, b.left, b.bottom).also(m::mapPoints)
        }

        private fun labelAt(x: Float, y: Float): Label? {
            val placement = placement()
            return edit.labels.lastOrNull { label ->
                val m = Matrix(label.matrix).apply { postConcat(placement) }
                val reach = 12 * dp / m.mapRadius(1f)
                val p = floatArrayOf(x, y).also(m.inverse()::mapPoints)
                RectF(label.bounds).apply { inset(-reach, -reach) }.contains(p[0], p[1])
            }
        }

        /** Creates upright text centred on a point of this view, however the photo is turned. */
        fun place(text: String, x: Float, y: Float): Label {
            val size = Label(text, color, Matrix()).bounds
            val scale = min(36 * dp / TEXT_SIZE, pictureRect().width() * 0.9f / size.width())
            return Label(text, color, Matrix().apply {
                setScale(scale, scale)
                postTranslate(x, y)
                postConcat(placement().inverse())
            })
        }

        /** Applies [change], given in this view's coordinates, to the selected text. */
        private fun transform(change: Matrix) {
            val old = selected ?: return
            val placement = placement()
            val m = Matrix(old.matrix).apply {
                postConcat(placement)
                postConcat(change)
            }
            if (m.mapRadius(TEXT_SIZE) < 8 * dp) return
            m.postConcat(placement.inverse())
            val new = Label(old.text, old.color, m)
            edit = edit.copy(labels = edit.labels.map { if (it === old) new else it })
            selected = new
        }

        private fun twoFingers(ev: MotionEvent) = floatArrayOf(ev.getX(0), ev.getY(0), ev.getX(1), ev.getY(1))

        private fun pinch(from: FloatArray, to: FloatArray) {
            if (selected != null) return transform(Matrix().apply { setPolyToPoly(from, 0, to, 0, 2) })
            val spread = hypot(to[2] - to[0], to[3] - to[1]) / hypot(from[2] - from[0], from[3] - from[1]).coerceAtLeast(1f)
            val now = zoom.mapRadius(1f)
            val k = (now * spread).coerceIn(1f, MAX_ZOOM) / now
            zoom.postTranslate(-(from[0] + from[2]) / 2, -(from[1] + from[3]) / 2)
            zoom.postScale(k, k)
            zoom.postTranslate((to[0] + to[2]) / 2, (to[1] + to[3]) / 2)
            // The photo never leaves a gap where it was before zooming.
            val rest = pictureRect()
            val r = RectF(rest).also(zoom::mapRect)
            zoom.postTranslate(
                (rest.left - r.left).coerceAtMost(0f) + (rest.right - r.right).coerceAtLeast(0f),
                (rest.top - r.top).coerceAtMost(0f) + (rest.bottom - r.bottom).coerceAtLeast(0f),
            )
        }

        private fun point(x: Float, y: Float) = floatArrayOf(x, y).also(placement().inverse()::mapPoints)

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (photo == null) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> down(ev.x, ev.y)
                MotionEvent.ACTION_POINTER_DOWN -> if (ev.pointerCount == 2) {
                    pinched = true
                    stroke = null
                    fingers = twoFingers(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    val from = fingers
                    if (from != null) fingers = twoFingers(ev).also { pinch(from, it) } else if (!pinched) drag(ev)
                }
                MotionEvent.ACTION_POINTER_UP -> fingers = null
                MotionEvent.ACTION_UP -> {
                    fingers = null
                    stroke?.let { edit = edit.copy(strokes = edit.strokes + it) }
                    stroke = null
                    if (tool == Tool.TEXT && !moved && !pinched) tapText(ev.x, ev.y)
                    commit()
                }
                MotionEvent.ACTION_CANCEL -> {
                    fingers = null
                    stroke = null
                    commit()
                }
            }
            invalidate()
            return true
        }

        private fun down(x: Float, y: Float) {
            downX = x
            downY = y
            lastX = x
            lastY = y
            moved = false
            pinched = false
            resizing = false
            if (tool == Tool.DRAW) {
                val p = point(x, y)
                // A line this short still leaves a dot.
                val path = Path().apply {
                    moveTo(p[0], p[1])
                    lineTo(p[0] + 0.01f, p[1])
                }
                stroke = Stroke(brush, color, brushSize * brush.widen * dp / placement().mapRadius(1f), path)
            } else if (tool == Tool.TEXT) {
                hadSelection = selected != null
                val knob = selected?.let { corners(it, placement()) }
                if (knob != null && hypot(x - knob[4], y - knob[5]) < 24 * dp) {
                    resizing = true
                    return
                }
                val hit = labelAt(x, y)
                // Tapping selected text again edits it.
                hadSelection = if (hit == null) hadSelection else hit === selected
                selected = hit
                hit?.let { color = it.color }
                refresh()
            }
        }

        private fun drag(ev: MotionEvent) {
            if (!moved && hypot(ev.x - downX, ev.y - downY) > slop) moved = true
            stroke?.let { stroke ->
                val inverse = placement().inverse()
                fun extend(x: Float, y: Float) {
                    val p = floatArrayOf(lastX, lastY, (lastX + x) / 2, (lastY + y) / 2).also(inverse::mapPoints)
                    stroke.path.quadTo(p[0], p[1], p[2], p[3])
                    lastX = x
                    lastY = y
                }
                for (i in 0 until ev.historySize) extend(ev.getHistoricalX(i), ev.getHistoricalY(i))
                extend(ev.x, ev.y)
                return
            }
            val label = selected
            if (label == null || !moved) return
            transform(Matrix().apply {
                if (resizing) {
                    val c = floatArrayOf(0f, 0f).also(Matrix(label.matrix).apply { postConcat(placement()) }::mapPoints)
                    setPolyToPoly(floatArrayOf(c[0], c[1], lastX, lastY), 0, floatArrayOf(c[0], c[1], ev.x, ev.y), 0, 2)
                } else setTranslate(ev.x - lastX, ev.y - lastY)
            })
            lastX = ev.x
            lastY = ev.y
        }

        private fun tapText(x: Float, y: Float) {
            val label = selected
            when {
                resizing -> {}
                label != null -> if (hadSelection) ask(label)
                !hadSelection && pictureRect().contains(x, y) -> ask(null, x, y)
            }
        }
    }
}
