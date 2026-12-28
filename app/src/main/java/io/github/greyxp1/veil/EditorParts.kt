package io.github.greyxp1.veil

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.google.android.material.R as M

private const val MIN_SPAN = 0.12f
private const val LEFT = 1
private const val TOP = 2
private const val RIGHT = 4
private const val BOTTOM = 8
private const val MOVE = 16

/** The rounded panel holding an editor's controls. */
fun editorPanel(context: Context) = LinearLayout(context).apply {
    val dp = resources.displayMetrics.density
    orientation = LinearLayout.VERTICAL
    background = GradientDrawable().apply {
        setColor(context.color(M.attr.colorSurfaceContainer))
        cornerRadius = 28 * dp
    }
    setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
}

/** A tonal button for a row of editor controls, which the caller adds. */
fun ViewGroup.pill(label: String, icon: Int = 0, onClick: () -> Unit) =
    (LayoutInflater.from(context).inflate(R.layout.button_tonal, this, false) as MaterialButton).apply {
        text = label
        if (icon != 0) setIconResource(icon)
        setOnClickListener { onClick() }
    }

/** Where a picture of this size goes in an editor's preview. */
fun View.fitPicture(w: Float, h: Float): RectF {
    if (width <= 0 || height <= 0 || w <= 0 || h <= 0) return RectF()
    val pad = 12 * resources.displayMetrics.density
    // Keeps the crop handles out of reach of the back gesture, which apps can only turn off for a short stretch of each edge.
    val gestures = rootWindowInsets?.getInsets(WindowInsets.Type.systemGestures())
    val side = pad + max(gestures?.left ?: 0, gestures?.right ?: 0)
    val scale = min((width - side * 2).coerceAtLeast(1f) / w, (height - pad * 2).coerceAtLeast(1f) / h)
    val x = w * scale / 2
    val y = h * scale / 2
    return RectF(width / 2f - x, height / 2f - y, width / 2f + x, height / 2f + y)
}

val RectF.cropped get() = left > 0.005f || top > 0.005f || right < 0.995f || bottom < 0.995f

/** This crop after turning the picture 90 degrees clockwise. */
fun RectF.turned() = RectF(1 - bottom, left, 1 - top, right)

/** Draggable crop frame over a preview that shows its uncropped picture at [picture]. */
class CropFrame(context: Context, private val picture: () -> RectF) : View(context) {
    /** The crop in fractions of the displayed picture. */
    var rect = RectF(0f, 0f, 1f, 1f)
        set(value) {
            field = value
            invalidate()
        }

    /** The width to height ratio that dragging keeps, if any. */
    var aspect: Float? = null
    var onChange = {}
    var onRelease = {}
    var onTap = {}

    private val dp = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val borderPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
    }
    private val handlePaint = Paint(borderPaint).apply {
        strokeWidth = 4 * dp
        strokeCap = Paint.Cap.ROUND
    }
    private var grip = 0
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false

    private fun frame(p: RectF) = RectF(
        p.left + rect.left * p.width(), p.top + rect.top * p.height(),
        p.left + rect.right * p.width(), p.top + rect.bottom * p.height(),
    )

    override fun onDraw(canvas: Canvas) {
        val p = picture()
        if (p.isEmpty) return
        val f = frame(p)
        if (rect.cropped) {
            canvas.drawRect(p.left, p.top, p.right, f.top, dimPaint)
            canvas.drawRect(p.left, f.bottom, p.right, p.bottom, dimPaint)
            canvas.drawRect(p.left, f.top, f.left, f.bottom, dimPaint)
            canvas.drawRect(f.right, f.top, p.right, f.bottom, dimPaint)
        }
        canvas.drawRect(f, borderPaint)
        val arm = 18 * dp
        for ((x, dx) in listOf(f.left to arm, f.right to -arm)) for ((y, dy) in listOf(f.top to arm, f.bottom to -arm)) {
            canvas.drawLine(x, y, x + dx, y, handlePaint)
            canvas.drawLine(x, y, x, y + dy, handlePaint)
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val p = picture()
        if (p.isEmpty) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                moved = false
                grip = gripAt(frame(p), ev.x, ev.y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop) moved = true
                if (grip != 0) {
                    drag((ev.x - lastX) / p.width(), (ev.y - lastY) / p.height(), p)
                    onChange()
                    invalidate()
                }
                lastX = ev.x
                lastY = ev.y
            }
            MotionEvent.ACTION_UP -> if (grip != 0) onRelease() else if (!moved) onTap()
            MotionEvent.ACTION_CANCEL -> if (grip != 0) onRelease()
        }
        return true
    }

    private fun gripAt(f: RectF, x: Float, y: Float): Int {
        val hit = 28 * dp
        if (x < f.left - hit || x > f.right + hit || y < f.top - hit || y > f.bottom + hit) return 0
        var grip = 0
        if (min(abs(x - f.left), abs(x - f.right)) < hit) grip = if (abs(x - f.left) < abs(x - f.right)) LEFT else RIGHT
        if (min(abs(y - f.top), abs(y - f.bottom)) < hit) grip = grip or if (abs(y - f.top) < abs(y - f.bottom)) TOP else BOTTOM
        return if (grip == 0 && rect.cropped) MOVE else grip
    }

    private fun drag(dx: Float, dy: Float, p: RectF) {
        val r = rect
        if (grip == MOVE) {
            r.offset(dx.coerceIn(-r.left, 1 - r.right), dy.coerceIn(-r.top, 1 - r.bottom))
            return
        }
        val ratio = aspect?.let { it * p.height() / p.width() }
        if (ratio == null) {
            if (grip and LEFT != 0) r.left = (r.left + dx).coerceIn(0f, r.right - MIN_SPAN)
            if (grip and RIGHT != 0) r.right = (r.right + dx).coerceIn(r.left + MIN_SPAN, 1f)
            if (grip and TOP != 0) r.top = (r.top + dy).coerceIn(0f, r.bottom - MIN_SPAN)
            if (grip and BOTTOM != 0) r.bottom = (r.bottom + dy).coerceIn(r.top + MIN_SPAN, 1f)
            return
        }
        // The dragged sides move, the opposite ones stay, and an axis without a dragged side grows from its centre.
        val across = grip and (LEFT or RIGHT) != 0
        val down = grip and (TOP or BOTTOM) != 0
        val wide = r.width() + if (grip and LEFT != 0) -dx else dx
        val tall = (r.height() + if (grip and TOP != 0) -dy else dy) * ratio
        val room = min(
            if (grip and LEFT != 0) r.right else if (across) 1 - r.left else 2 * min(r.centerX(), 1 - r.centerX()),
            ratio * if (grip and TOP != 0) r.bottom else if (down) 1 - r.top else 2 * min(r.centerY(), 1 - r.centerY()),
        )
        val w = (if (across && down) (wide + tall) / 2 else if (across) wide else tall)
            .coerceAtLeast(MIN_SPAN * max(1f, ratio)).coerceAtMost(room)
        val h = w / ratio
        val left = if (grip and LEFT != 0) r.right - w else if (across) r.left else r.centerX() - w / 2
        val top = if (grip and TOP != 0) r.bottom - h else if (down) r.top else r.centerY() - h / 2
        r.set(left, top, left + w, top + h)
    }
}
