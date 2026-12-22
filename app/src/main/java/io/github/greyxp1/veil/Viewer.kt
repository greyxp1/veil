package io.github.greyxp1.veil

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.CancellationSignal
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val MAX_ZOOM = 8f

/** Full screen pager over a [Source] with pinch zoom for images and playback for videos. */
class Viewer(private val activity: MainActivity, val source: Source, private var index: Int) : FrameLayout(activity) {
    private val stage = FrameLayout(activity)
    private val pages = MutableList(3) { Page() }
    private var offset = 0f
    private var dragging = false
    private var verticalDrag = false
    private var panelOffset = 0f
    private var panelAnim: ValueAnimator? = null
    private var loadedInfoId: Long? = null
    private var downY = 0f
    private var downInPanel = false
    private var panelDragging = false
    private var pinched = false
    private var settling: ValueAnimator? = null
    private val current get() = pages[1]
    var leaving = false
        private set
    val media get() = source.items.getOrNull(index)

    private val dp get() = resources.displayMetrics.density
    private val panelHeight get() = (height * 0.54f).coerceAtLeast(1f)
    private val infoOpen get() = panelOffset > 0.5f

    private val infoContent = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding((22 * dp).toInt(), (4 * dp).toInt(), (22 * dp).toInt(), (24 * dp).toInt())
    }
    private val infoScroll = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        addView(infoContent)
    }
    private val infoPanel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(0xFF141414.toInt())
            val r = 20f * dp
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(0x55FFFFFF)
                cornerRadius = 2f * dp
            }
        }
        addView(handle, LinearLayout.LayoutParams((36 * dp).toInt(), (4 * dp).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = (10 * dp).toInt()
            bottomMargin = (8 * dp).toInt()
        })
        addView(infoScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        visibility = GONE
    }

    private val scaler = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            pinched = true
            cancelDrag()
            return true
        }

        override fun onScale(d: ScaleGestureDetector) = true.also { current.zoom(d.scaleFactor, d.focusX, d.focusY) }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaler.isInProgress || pinched || current.zoomed) {
                if (current.zoomed) current.pan(dx, dy)
            } else {
                if (!dragging && !verticalDrag) {
                    if (abs(dy) > abs(dx) || infoOpen) {
                        verticalDrag = true
                        ensureInfoLoaded()
                    } else {
                        dragging = true
                    }
                }
                if (verticalDrag) {
                    setPanelOffset((panelOffset + dy).coerceIn(0f, panelHeight))
                } else {
                    offset -= dx
                    place()
                }
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (pinched || current.zoomed) return true
            if (dragging && abs(vx) > abs(vy)) {
                settle(if (vx < 0) 1 else -1)
            } else if (verticalDrag && abs(vy) > abs(vx)) {
                if (vy < -500f) animatePanel(true) else if (vy > 500f) animatePanel(false)
            }
            return true
        }

        override fun onSingleTapUp(e: MotionEvent) = true.also {
            if (infoOpen) {
                animatePanel(false)
            } else {
                activity.toggleChrome()
                current.controller?.show()
            }
        }
    })

    private fun ensureInfoLoaded() {
        val item = media ?: return
        if (loadedInfoId == item.id) return
        loadedInfoId = item.id
        infoContent.removeAllViews()
        infoScroll.scrollTo(0, 0)
        activity.loadInfo(item) { entries ->
            if (media?.id != item.id) return@loadInfo
            infoContent.removeAllViews()
            infoContent.setPadding(
                (22 * dp).toInt(), (4 * dp).toInt(),
                (22 * dp).toInt(), activity.bottomInset + (24 * dp).toInt(),
            )
            if (!source.trashedOnly && activity.canEditInfo(item)) {
                infoContent.addView(TextView(activity).apply {
                    text = "Edit metadata"
                    textSize = 15f
                    setTextColor(activity.getColor(android.R.color.system_accent1_200))
                    setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
                    setOnClickListener { media?.let(activity::editInfo) }
                })
            }
            for ((k, v) in entries) {
                infoContent.addView(TextView(activity).apply {
                    text = k
                    textSize = 12f
                    setTextColor(0x99FFFFFF.toInt())
                    setPadding(0, (10 * dp).toInt(), 0, (2 * dp).toInt())
                })
                infoContent.addView(TextView(activity).apply {
                    text = v
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    setTextIsSelectable(true)
                })
            }
        }
    }

    fun reloadInfo() {
        loadedInfoId = null
        if (infoOpen) ensureInfoLoaded()
    }

    private fun setPanelOffset(value: Float) {
        panelOffset = value.coerceIn(0f, panelHeight)
        val fraction = (panelOffset / panelHeight).coerceIn(0f, 1f)
        stage.translationY = -panelOffset * 0.5f
        val scale = 1f - 0.08f * fraction
        stage.scaleX = scale
        stage.scaleY = scale
        if (panelOffset > 0.5f) {
            if (infoPanel.visibility != VISIBLE) infoPanel.visibility = VISIBLE
            infoPanel.translationY = height - panelOffset
        } else {
            infoPanel.visibility = GONE
            infoPanel.translationY = height.toFloat()
        }
    }

    private fun animatePanel(open: Boolean) {
        verticalDrag = false
        panelDragging = false
        if (open) ensureInfoLoaded()
        panelAnim?.cancel()
        val target = if (open) panelHeight else 0f
        panelAnim = ValueAnimator.ofFloat(panelOffset, target).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { setPanelOffset(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { panelAnim = null }
            })
            start()
        }
    }

    fun dismissInfo(): Boolean {
        if (!infoOpen) return false
        animatePanel(false)
        return true
    }

    private fun cancelDrag() {
        if (dragging) {
            dragging = false
            offset = 0f
            place()
        }
        if (verticalDrag) {
            animatePanel(panelOffset > panelHeight * 0.35f)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(stage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        pages.forEach { stage.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        addView(infoPanel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refresh()
    }

    /** Rebinds the pages after the source changed. */
    fun refresh() {
        if (source.items.isEmpty()) return
        val prevId = current.media?.id
        val prevIndex = index
        if (prevId != null && settling == null && !dragging) {
            val kept = source.items.indexOfFirst { it.id == prevId }
            if (kept >= 0) index = kept
        }
        index = index.coerceIn(source.items.indices)
        val newItem = source.items[index]
        val replaced = prevId != null && prevId != newItem.id && settling == null && !dragging
        pages.forEachIndexed { i, page -> page.bind(source.items.getOrNull(index + i - 1), i == 1) }
        if (infoOpen) ensureInfoLoaded()
        activity.invalidateOptionsMenu()
        place()
        if (replaced && width > 0) {
            val fromRight = index == prevIndex
            current.animate().cancel()
            current.scaleX = 1f
            current.scaleY = 1f
            current.alpha = 0f
            current.translationX = if (fromRight) width * 0.25f else -width * 0.25f
            current.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(220)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            current.alpha = 1f
            current.scaleX = 1f
            current.scaleY = 1f
        }
    }

    /** Plays a quick shrink-and-fade on the current item when deleting or moving it out of the viewer, then calls [end]. */
    fun animateOut(end: () -> Unit) {
        leaving = true
        postDelayed({
            leaving = false
            end()
        }, 160)
        current.animate().cancel()
        current.animate()
            .alpha(0f)
            .scaleX(0.9f)
            .scaleY(0.9f)
            .setDuration(160)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun stop() = pages.forEach { it.stop() }

    private fun place() = pages.forEachIndexed { i, page -> page.translationX = (i - 1) * width + offset }

    private fun settle(direction: Int) {
        dragging = false
        val dir = if (index + direction in source.items.indices) direction else 0
        settling = ValueAnimator.ofFloat(offset, -dir * width.toFloat()).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                offset = it.animatedValue as Float
                place()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    settling = null
                    offset = 0f
                    index += dir
                    if (dir > 0) pages.add(pages.removeAt(0)) else if (dir < 0) pages.add(0, pages.removeAt(2))
                    if (dir != 0) pages.forEach { it.fit() }
                    refresh()
                }
            })
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        place()
        infoPanel.layoutParams = (infoPanel.layoutParams as LayoutParams).apply { height = panelHeight.toInt() }
        setPanelOffset(if (infoOpen) panelHeight else 0f)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (infoOpen && ev.y >= height - panelOffset) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downInPanel = true
                    panelDragging = false
                    downY = ev.y
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.y - downY
                    if (dy > 12 * dp && infoScroll.scrollY == 0) {
                        panelDragging = true
                        downY = ev.y
                        panelAnim?.cancel()
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    downInPanel = false
                    panelDragging = false
                    return false
                }
            }
            return false
        }
        downInPanel = false
        panelDragging = false
        return true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (panelDragging) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dy = downY - ev.y
                    downY = ev.y
                    setPanelOffset((panelOffset + dy).coerceIn(0f, panelHeight))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animatePanel(panelOffset > panelHeight * 0.65f)
                }
            }
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            settling?.end()
            panelAnim?.cancel()
            pinched = false
        }
        if (ev.pointerCount > 1) {
            pinched = true
            cancelDrag()
        }
        scaler.onTouchEvent(ev)
        gestures.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (dragging && !pinched) {
                settle(if (offset < -width / 4f) 1 else if (offset > width / 4f) -1 else 0)
            } else if (verticalDrag && !pinched) {
                animatePanel(panelOffset > panelHeight * 0.25f)
            } else {
                cancelDrag()
            }
            pinched = false
        }
        return true
    }

    private inner class Page : FrameLayout(activity) {
        private val image = ImageView(activity).apply { scaleType = ImageView.ScaleType.MATRIX }
        private val transform = Matrix()
        private var base = 1f
        var media: Media? = null
        private var signal: CancellationSignal? = null
        private var video: VideoView? = null
        var controller: MediaController? = null

        init {
            addView(image, LayoutParams(-1, -1))
        }

        val zoomed get() = scale() > base * 1.01f

        private fun scale() = FloatArray(9).also(transform::getValues)[Matrix.MSCALE_X]

        fun bind(item: Media?, active: Boolean) {
            if (item?.uri != media?.uri || item?.version != media?.version) {
                stop()
                signal?.cancel()
                // An edited file keeps its old picture until the new one loads.
                if (item?.uri != media?.uri) {
                    image.setImageDrawable(item?.let { activity.thumbs.get(it.version) }?.let { BitmapDrawable(resources, it) })
                    fit()
                }
                media = item
                if (item != null) load(item)
            }
            media = item
            if (active && item?.video == true) play() else stop()
        }

        private fun load(item: Media) {
            val s = CancellationSignal().also { signal = it }
            val metrics = resources.displayMetrics
            val limit = min(max(metrics.widthPixels, metrics.heightPixels) * 2, 4096)
            activity.io.execute {
                if (s.isCanceled) return@execute
                val drawable: Drawable = try {
                    if (item.video) {
                        BitmapDrawable(resources, activity.contentResolver.loadThumbnail(item.uri, Size(limit, limit), s))
                    } else {
                        ImageDecoder.decodeDrawable(ImageDecoder.createSource(activity.contentResolver, item.uri)) { decoder, info, _ ->
                            val k = min(1f, limit.toFloat() / max(info.size.width, info.size.height))
                            decoder.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
                        }
                    }
                } catch (_: Exception) {
                    return@execute
                }
                post {
                    if (s.isCanceled) return@post
                    image.setImageDrawable(drawable)
                    (drawable as? AnimatedImageDrawable)?.start()
                    fit()
                }
            }
        }

        private fun play() {
            if (video != null) return
            val item = media ?: return
            val controller = MediaController(activity).also { controller = it }
            video = VideoView(activity).apply {
                setMediaController(controller)
                setOnPreparedListener { mp ->
                    image.visibility = GONE
                    requestLayout()
                    mp.setOnInfoListener { _, what, _ ->
                        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) image.visibility = GONE
                        false
                    }
                    start()
                }
                setVideoURI(item.uri)
            }
            addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
            controller.setAnchorView(this)
        }

        fun stop() {
            controller?.hide()
            controller = null
            video?.let {
                it.stopPlayback()
                removeView(it)
            }
            video = null
            image.visibility = VISIBLE
        }

        fun fit() {
            val d = image.drawable
            transform.reset()
            if (d != null && width > 0 && d.intrinsicWidth > 0 && d.intrinsicHeight > 0) {
                base = min(width / d.intrinsicWidth.toFloat(), height / d.intrinsicHeight.toFloat())
                transform.setScale(base, base)
                transform.postTranslate((width - d.intrinsicWidth * base) / 2, (height - d.intrinsicHeight * base) / 2)
            }
            image.imageMatrix = transform
        }

        fun zoom(factor: Float, x: Float, y: Float) {
            if (image.drawable == null || video != null) return
            val k = (scale() * factor).coerceIn(base, base * MAX_ZOOM) / scale()
            transform.postScale(k, k, x, y)
            clamp()
        }

        fun pan(dx: Float, dy: Float) {
            transform.postTranslate(-dx, -dy)
            clamp()
        }

        /** Centres the image on an axis where it fits, and otherwise keeps its edges outside the screen. */
        private fun clamp() {
            val d = image.drawable ?: return
            val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also(transform::mapRect)
            fun shift(start: Float, end: Float, size: Int) = when {
                end - start <= size -> (size - (end - start)) / 2 - start
                start > 0 -> -start
                end < size -> size - end
                else -> 0f
            }
            transform.postTranslate(shift(r.left, r.right, width), shift(r.top, r.bottom, height))
            image.imageMatrix = transform
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fit()
    }
}
