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
import android.media.MediaPlayer
import android.os.CancellationSignal
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.MediaController
import android.widget.VideoView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val MAX_ZOOM = 8f

/** Full screen pager over a [Source] with pinch zoom for images and playback for videos. */
class Viewer(private val activity: MainActivity, val source: Source, private var index: Int) : FrameLayout(activity) {
    private val pages = MutableList(3) { Page() }
    private var offset = 0f
    private var dragging = false
    private var verticalDrag = false
    private var verticalOffset = 0f
    private var pinched = false
    private var settling: ValueAnimator? = null
    private val current get() = pages[1]
    val media get() = source.items.getOrNull(index)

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
                    if (abs(dy) > abs(dx)) verticalDrag = true else dragging = true
                }
                if (verticalDrag) {
                    verticalOffset = min(0f, verticalOffset - dy)
                    current.translationY = verticalOffset * 0.25f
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
            } else if (verticalDrag && abs(vy) > abs(vx) && vy < -600f) {
                finishVertical(openInfo = true)
            }
            return true
        }

        override fun onSingleTapUp(e: MotionEvent) = true.also {
            activity.toggleChrome()
            current.controller?.show()
        }
    })

    private fun cancelDrag() {
        if (dragging) {
            dragging = false
            offset = 0f
            place()
        }
        if (verticalDrag) {
            verticalDrag = false
            verticalOffset = 0f
            current.translationY = 0f
        }
    }

    private fun finishVertical(openInfo: Boolean) {
        val threshold = 60f * resources.displayMetrics.density
        val shouldOpen = openInfo || verticalOffset < -threshold
        verticalDrag = false
        verticalOffset = 0f
        current.animate()
            .translationY(0f)
            .setDuration(150)
            .setInterpolator(DecelerateInterpolator())
            .start()
        if (shouldOpen) media?.let(activity::showInfo)
    }

    init {
        setBackgroundColor(Color.BLACK)
        pages.forEach { addView(it) }
        refresh()
    }

    /** Rebinds the pages after the source loaded more items or changed. */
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
        if (index >= source.items.size - 5) activity.loadMore(source)
    }

    /** Plays a quick shrink-and-fade on the current item when deleting or moving it out of the viewer. */
    fun animateOut() {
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = place()

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            settling?.end()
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
            } else if (verticalDrag && !pinched && ev.actionMasked == MotionEvent.ACTION_UP) {
                finishVertical(openInfo = false)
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
            if (item?.uri != media?.uri) {
                stop()
                signal?.cancel()
                media = item
                image.setImageDrawable(item?.let { activity.thumbs.get(it.id) }?.let { BitmapDrawable(resources, it) })
                fit()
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
