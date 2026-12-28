package io.github.greyxp1.veil

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.CancellationSignal
import android.text.format.DateUtils
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.google.android.material.R as M

private const val MAX_ZOOM = 8f

/** Full screen pager over a [Source] with pinch zoom for images and playback for videos. */
class Viewer(private val activity: MainActivity, val source: Source, private var index: Int) : FrameLayout(activity.dark) {
    private val stage = FrameLayout(context)
    private val pages = MutableList(3) { Page() }
    private var offset = 0f
    private var dragging = false
    private var verticalDrag = false
    private var panelOffset = 0f
    private var panelAnim: ValueAnimator? = null
    private var loadedInfo: Media? = null
    private var downY = 0f
    private var downInPanel = false
    private var panelDragging = false
    private var pinched = false
    private var settling: ValueAnimator? = null
    private val player = Player()
    private val current get() = pages[1]
    var leaving = false
        private set
    val media get() = source.items.getOrNull(index)

    private val dp get() = resources.displayMetrics.density
    private val panelHeight get() = (height * 0.54f).coerceAtLeast(1f)
    val infoOpen get() = panelOffset > 0.5f

    private val infoContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding((22 * dp).toInt(), (4 * dp).toInt(), (22 * dp).toInt(), (24 * dp).toInt())
    }
    private val infoScroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(infoContent)
    }
    private val infoPanel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(context.color(M.attr.colorSurfaceContainerLow))
            val r = 28f * dp
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(context.color(M.attr.colorOnSurfaceVariant))
                cornerRadius = 2f * dp
            }
        }
        addView(handle, LinearLayout.LayoutParams((32 * dp).toInt(), (4 * dp).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = (16 * dp).toInt()
            bottomMargin = (12 * dp).toInt()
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
            }
        }
    })

    private fun ensureInfoLoaded() {
        val item = media ?: return
        if (loadedInfo == item) return
        loadedInfo = item
        infoContent.removeAllViews()
        infoScroll.scrollTo(0, 0)
        activity.loadInfo(item) { entries ->
            if (media != item) return@loadInfo
            infoContent.removeAllViews()
            infoContent.setPadding(
                (22 * dp).toInt(), (4 * dp).toInt(),
                (22 * dp).toInt(), activity.bottomInset + (24 * dp).toInt(),
            )
            if (!source.trashedOnly && activity.canEditInfo(item)) {
                val edit = LayoutInflater.from(context).inflate(R.layout.button_tonal, infoContent, false) as MaterialButton
                edit.text = "Edit metadata"
                edit.setIconResource(R.drawable.ic_edit)
                edit.setOnClickListener { media?.let(activity::editInfo) }
                infoContent.addView(edit)
            }
            for ((k, v) in entries) {
                infoContent.addView(TextView(context).apply {
                    text = k
                    setTextAppearance(M.style.TextAppearance_Material3_LabelLarge)
                    setTextColor(context.color(M.attr.colorOnSurfaceVariant))
                    setPadding(0, (10 * dp).toInt(), 0, (2 * dp).toInt())
                })
                infoContent.addView(TextView(context).apply {
                    text = v
                    setTextAppearance(M.style.TextAppearance_Material3_BodyLarge)
                    setTextColor(context.color(M.attr.colorOnSurface))
                    setTextIsSelectable(true)
                })
            }
        }
    }

    fun reloadInfo() {
        loadedInfo = null
        if (infoOpen) ensureInfoLoaded()
    }

    private fun setPanelOffset(value: Float) {
        val wasOpen = infoOpen
        panelOffset = value.coerceIn(0f, panelHeight)
        if (infoOpen != wasOpen) activity.refreshMenu()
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
        addView(player.view)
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
        activity.refreshMenu()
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

    /** The playback controls while they show. */
    val playback get() = player.view.takeIf { it.visibility == VISIBLE }

    /** Shows or hides the playback controls of an open video. */
    fun showControls(show: Boolean) = player.show(show && !infoOpen && media?.video == true)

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
        if (player.owns(ev)) return false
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

    /** The playback controls above the floating toolbar. */
    private inner class Player {
        val view: View = LayoutInflater.from(context).inflate(R.layout.player, this@Viewer, false)
        private val button = view.findViewById<MaterialButton>(R.id.play)
        private val seek = view.findViewById<Slider>(R.id.seek)
        private val time = view.findViewById<TextView>(R.id.time)
        private var seeking = false
        private var touched = false
        private val video get() = current.video
        private val tick = object : Runnable {
            override fun run() {
                update()
                view.postDelayed(this, 200)
            }
        }

        init {
            view.visibility = GONE
            button.setOnClickListener {
                video?.run { if (isPlaying) pause() else start() }
                update()
            }
            seek.addOnChangeListener { _, value, byUser ->
                if (byUser) video?.run { seekTo((value * duration).toInt()) }
            }
            seek.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) { seeking = true }
                override fun onStopTrackingTouch(slider: Slider) { seeking = false }
            })
        }

        /** Whether the touch began on the controls. */
        fun owns(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                touched = view.visibility == VISIBLE && ev.y >= view.top && ev.y <= view.bottom
            }
            return touched
        }

        fun show(show: Boolean) {
            view.removeCallbacks(tick)
            view.visibility = if (show) VISIBLE else GONE
            if (!show) return
            (view.layoutParams as LayoutParams).bottomMargin = activity.bottomInset + (96 * dp).toInt()
            view.requestLayout()
            tick.run()
        }

        private fun update() {
            val video = video ?: return
            val length = video.duration
            button.setIconResource(if (video.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            button.contentDescription = if (video.isPlaying) "Pause" else "Play"
            if (length <= 0) return
            if (!seeking) seek.value = (video.currentPosition / length.toFloat()).coerceIn(0f, 1f)
            time.text = "${DateUtils.formatElapsedTime(video.currentPosition / 1000L)} / ${DateUtils.formatElapsedTime(length / 1000L)}"
        }
    }

    private inner class Page : FrameLayout(context) {
        private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.MATRIX }
        private val transform = Matrix()
        private var base = 1f
        var media: Media? = null
        private var signal: CancellationSignal? = null
        var video: VideoView? = null
            private set

        init {
            addView(image, LayoutParams(-1, -1))
        }

        val zoomed get() = scale() > base * 1.01f

        private fun scale() = transform.mapRadius(1f)

        fun bind(item: Media?, active: Boolean) {
            if (item?.uri != media?.uri || item?.version != media?.version) {
                stop()
                signal?.cancel()
                // An edited file keeps its old picture until the new one loads.
                if (item?.uri != media?.uri) {
                    image.setImageDrawable(item?.let { activity.thumbs.get(it.version) }?.let { BitmapDrawable(resources, it) })
                    fit(item)
                }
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
            video = VideoView(context).apply {
                setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) image.visibility = GONE
                    false
                }
                setOnPreparedListener {
                    requestLayout()
                    start()
                }
                setVideoURI(item.uri)
            }
            // Placed behind the thumbnail so the SurfaceView doesn't punch a black hole before the first frame renders.
            addView(video, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        }

        fun stop() {
            video?.let {
                it.stopPlayback()
                removeView(it)
            }
            video = null
            image.visibility = VISIBLE
        }

        fun fit(item: Media? = media) {
            val d = image.drawable
            transform.reset()
            if (d != null && width > 0 && d.intrinsicWidth > 0 && d.intrinsicHeight > 0) {
                transform.setRotate(item?.pngRotation?.toFloat() ?: 0f)
                val bounds = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also(transform::mapRect)
                base = min(width / bounds.width(), height / bounds.height())
                transform.postScale(base, base)
                transform.postTranslate(width / 2f - bounds.centerX() * base, height / 2f - bounds.centerY() * base)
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
