package io.github.greyxp1.veil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.google.android.material.R as M

/** Built-in video editor supporting trim, crop, 90-degree rotation, and mute. */
class VideoEditor(
    private val activity: MainActivity,
    val media: Media,
) : LinearLayout(activity.dark) {

    private val dp get() = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    private var rawW = 0
    private var rawH = 0
    private var srcRotation = 0
    private var durationMs = 0L
    private var bitrate = 8_000_000

    private var startMs = 0L
    private var endMs = 0L
    private var extraRotation = 0
    private var muted = false

    // Normalized crop rect in displayed (rotated) coordinates [0, 1].
    private var cropLeft = 0f
    private var cropTop = 0f
    private var cropRight = 1f
    private var cropBottom = 1f

    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var playing = false
    private var released = false

    private val previewStage = FrameLayout(context)
    private val textureView = TextureView(context)
    private val cropOverlay = CropOverlay()
    private val trimBar = TrimBar()
    private val timeLabel = TextView(context).apply {
        setTextAppearance(M.style.TextAppearance_Material3_LabelLarge)
        setTextColor(context.color(M.attr.colorOnSurfaceVariant))
        gravity = Gravity.CENTER
    }
    private val muteBtn: MaterialButton
    private val resetCropBtn: MaterialButton

    private val playheadTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!released && playing) {
                val pos = runCatching { p.currentPosition.toLong() }.getOrDefault(startMs)
                if (endMs > 0 && pos >= endMs) {
                    p.seekTo(startMs.toInt())
                    trimBar.playheadMs = startMs
                } else {
                    trimBar.playheadMs = pos
                }
                handler.postDelayed(this, 40)
            }
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)

        previewStage.addView(textureView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        previewStage.addView(cropOverlay, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(previewStage, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val controls = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                setColor(context.color(M.attr.colorSurfaceContainer))
                cornerRadius = 28 * dp
            }
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
        }

        val btnRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun pill(label: String, icon: Int, onClick: () -> Unit) =
            (LayoutInflater.from(context).inflate(R.layout.button_tonal, btnRow, false) as MaterialButton).apply {
                text = label
                setIconResource(icon)
                setOnClickListener { onClick() }
            }

        val rotateBtn = pill("Rotate", R.drawable.ic_rotate) {
            extraRotation = (extraRotation + 90) % 360
            // Rotate existing crop box 90 degrees clockwise to stay aligned with content.
            val nl = 1f - cropBottom
            val nt = cropLeft
            val nr = 1f - cropTop
            val nb = cropRight
            cropLeft = nl; cropTop = nt; cropRight = nr; cropBottom = nb
            updatePreviewTransform()
            cropOverlay.invalidate()
        }
        muteBtn = pill("Mute", R.drawable.ic_mute) {
            muted = !muted
            updateMuteUi()
        }
        muteBtn.isCheckable = true
        muteBtn.isToggleCheckedStateOnClick = false
        resetCropBtn = pill("Reset crop", R.drawable.ic_crop) {
            cropLeft = 0f; cropTop = 0f; cropRight = 1f; cropBottom = 1f
            updateCropResetVisibility()
            cropOverlay.invalidate()
        }.apply { visibility = GONE }

        val gap = (10 * dp).toInt()
        btnRow.addView(rotateBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        btnRow.addView(muteBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        btnRow.addView(resetCropBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        controls.addView(btnRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (10 * dp).toInt() })
        controls.addView(timeLabel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (6 * dp).toInt() })
        controls.addView(trimBar, LayoutParams(LayoutParams.MATCH_PARENT, (56 * dp).toInt()))

        addView(controls, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surface = Surface(st)
                startPlayer()
                updatePreviewTransform()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = updatePreviewTransform()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stop()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        loadMetadata()
    }

    private fun updateMuteUi() {
        muteBtn.text = if (muted) "Muted" else "Mute"
        muteBtn.isChecked = muted
        val vol = if (muted) 0f else 1f
        runCatching { player?.setVolume(vol, vol) }
    }

    private fun isCropped() = cropLeft > 0.005f || cropTop > 0.005f || cropRight < 0.995f || cropBottom < 0.995f

    private fun updateCropResetVisibility() {
        resetCropBtn.visibility = if (isCropped()) VISIBLE else GONE
    }

    private fun updateTimeLabel() {
        val len = max(0L, endMs - startMs)
        timeLabel.text = "${fmtMs(startMs)}  –  ${fmtMs(endMs)}   (${fmtMs(len)})"
    }

    private fun fmtMs(ms: Long): String {
        val totalTenths = ms / 100
        val tenths = totalTenths % 10
        val sec = (totalTenths / 10) % 60
        val min = totalTenths / 600
        return String.format(Locale.US, "%d:%02d.%d", min, sec, tenths)
    }

    private fun loadMetadata() {
        activity.io.execute {
            val retriever = MediaMetadataRetriever()
            val thumbs = ArrayList<Bitmap>()
            try {
                retriever.setDataSource(activity, media.uri)
                rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                srcRotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 8_000_000

                post {
                    if (released) return@post
                    endMs = durationMs
                    trimBar.durationMs = durationMs
                    trimBar.startMs = 0L
                    trimBar.endMs = durationMs
                    updateTimeLabel()
                    updatePreviewTransform()
                }

                if (durationMs > 0) {
                    val count = 8
                    for (i in 0 until count) {
                        if (released) break
                        val tUs = (durationMs * 1000L * i) / count
                        val bmp = runCatching {
                            retriever.getScaledFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160)
                        }.getOrNull()
                        if (bmp != null) thumbs += bmp
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
            post {
                if (!released) trimBar.setThumbs(thumbs)
            }
        }
    }

    private fun startPlayer() {
        val s = surface ?: return
        if (released) return
        stopPlayerOnly()
        val p = MediaPlayer()
        try {
            p.setDataSource(activity, media.uri)
            p.setSurface(s)
            p.isLooping = true
            p.setOnPreparedListener { mp ->
                if (released) return@setOnPreparedListener
                if (rawW <= 0 || rawH <= 0) {
                    rawW = mp.videoWidth
                    rawH = mp.videoHeight
                }
                if (durationMs <= 0) {
                    durationMs = mp.duration.toLong()
                    endMs = durationMs
                    trimBar.durationMs = durationMs
                    trimBar.endMs = durationMs
                    updateTimeLabel()
                }
                val vol = if (muted) 0f else 1f
                mp.setVolume(vol, vol)
                updatePreviewTransform()
                mp.seekTo(startMs.toInt())
                mp.start()
                playing = true
                handler.removeCallbacks(playheadTick)
                handler.post(playheadTick)
            }
            p.prepareAsync()
            player = p
        } catch (_: Throwable) {
            runCatching { p.release() }
        }
    }

    private fun togglePlay() {
        val p = player ?: return
        if (playing) {
            runCatching { p.pause() }
            playing = false
            handler.removeCallbacks(playheadTick)
        } else {
            val pos = runCatching { p.currentPosition.toLong() }.getOrDefault(startMs)
            if (pos < startMs || (endMs > 0 && pos >= endMs - 50)) {
                runCatching { p.seekTo(startMs.toInt()) }
            }
            runCatching { p.start() }
            playing = true
            handler.removeCallbacks(playheadTick)
            handler.post(playheadTick)
        }
    }

    private fun stopPlayerOnly() {
        handler.removeCallbacks(playheadTick)
        playing = false
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
    }

    fun stop() {
        released = true
        stopPlayerOnly()
        surface?.release()
        surface = null
    }

    /** Displayed width/height after source rotation (what MediaPlayer outputs to TextureView). */
    private fun baseDisplaySize(): Pair<Float, Float> {
        val w = if (srcRotation % 180 == 0) rawW else rawH
        val h = if (srcRotation % 180 == 0) rawH else rawW
        return w.toFloat().coerceAtLeast(1f) to h.toFloat().coerceAtLeast(1f)
    }

    /** Displayed width/height after both source rotation and user's extraRotation. */
    private fun effectiveDisplaySize(): Pair<Float, Float> {
        val (bw, bh) = baseDisplaySize()
        return if (extraRotation % 180 == 0) bw to bh else bh to bw
    }

    /** Fitted rect of the rotated video inside previewStage. */
    private fun fittedVideoRect(): RectF {
        val vw = previewStage.width.toFloat()
        val vh = previewStage.height.toFloat()
        if (vw <= 0f || vh <= 0f) return RectF()
        val pad = 12 * dp
        // Keeps the crop handles out of reach of the back gesture, which apps can only turn off for a short stretch of each edge.
        val gestures = rootWindowInsets?.getInsets(WindowInsets.Type.systemGestures())
        val side = pad + max(gestures?.left ?: 0, gestures?.right ?: 0)
        val availW = (vw - side * 2).coerceAtLeast(1f)
        val availH = (vh - pad * 2).coerceAtLeast(1f)
        val (dw, dh) = effectiveDisplaySize()
        val scale = min(availW / dw, availH / dh)
        val outW = dw * scale
        val outH = dh * scale
        val cx = vw / 2f
        val cy = vh / 2f
        return RectF(cx - outW / 2f, cy - outH / 2f, cx + outW / 2f, cy + outH / 2f)
    }

    private fun updatePreviewTransform() {
        val vw = textureView.width.toFloat()
        val vh = textureView.height.toFloat()
        if (vw <= 0f || vh <= 0f || rawW <= 0 || rawH <= 0) return
        val rect = fittedVideoRect()
        // TextureView's default mapping stretches the MediaPlayer surface (baseDisplaySize) to (vw, vh).
        // Undo that stretch to draw the rotated video cleanly inside rect.
        val (rectW, rectH) = if (extraRotation % 180 == 0) rect.width() to rect.height() else rect.height() to rect.width()
        val m = Matrix()
        m.postScale(rectW / vw, rectH / vh, vw / 2f, vh / 2f)
        if (extraRotation != 0) m.postRotate(extraRotation.toFloat(), vw / 2f, vh / 2f)
        textureView.setTransform(m)
        cropOverlay.invalidate()
    }

    /** Runs the edit to [outFile], copying the frames when they allow it and re-encoding them otherwise. */
    fun saveTo(outFile: File, onProgress: (Int) -> Unit) {
        val startUs = startMs * 1000L
        val endUs = (if (endMs > startMs) endMs else durationMs) * 1000L
        if (!isCropped() && canCopyFrom(startUs)) {
            transcodeLossless(outFile, startUs, endUs, (srcRotation + extraRotation) % 360, muted, onProgress)
        } else {
            reencode(outFile, startUs, endUs, (srcRotation + extraRotation) % 360, muted, onProgress)
        }
    }

    /**
     * Whether to copy frames from [startUs], which includes everything since the keyframe before it. That is at most
     * one extra frame, except in HDR videos when the device cannot re-encode them in HDR.
     */
    private fun canCopyFrom(startUs: Long): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(activity, media.uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
            } ?: throw IOException("No video track")
            val format = extractor.getTrackFormat(track)
            val transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0)
            if (isHdrTransfer(transfer)) {
                val w = format.getInteger(MediaFormat.KEY_WIDTH, 0).takeIf { it > 0 } ?: rawW
                val h = format.getInteger(MediaFormat.KEY_HEIGHT, 0).takeIf { it > 0 } ?: rawH
                val rot = (srcRotation + extraRotation) % 360
                val dispW = if (rot % 180 == 0) w else h
                val dispH = if (rot % 180 == 0) h else w
                if (findHdrEncoder(transfer, dispW, dispH) == null) return true
            }
            extractor.selectTrack(track)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            return extractor.sampleTime >= startUs - 34_000
        } finally {
            extractor.release()
        }
    }

    private fun transcodeLossless(
        outFile: File,
        startUs: Long,
        endUs: Long,
        orientationHint: Int,
        mute: Boolean,
        onProgress: (Int) -> Unit,
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerStopped = false
        try {
            extractor.setDataSource(activity, media.uri, null)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrack < 0) videoTrack = i
                else if (mime.startsWith("audio/") && audioTrack < 0 && !mute) audioTrack = i
            }
            require(videoTrack >= 0) { "No video track" }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(orientationHint)
            val outVideo = muxer.addTrack(extractor.getTrackFormat(videoTrack))
            val outAudio = if (audioTrack >= 0) muxer.addTrack(extractor.getTrackFormat(audioTrack)) else -1
            muxer.start()
            muxerStarted = true

            val buf = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val spanUs = max(1L, endUs - startUs)

            // Copy video track from previous sync frame.
            extractor.selectTrack(videoTrack)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var firstVideoPts = -1L
            while (true) {
                info.size = extractor.readSampleData(buf, 0)
                if (info.size < 0) break
                val pts = extractor.sampleTime
                if (pts < 0 || (endUs > 0 && pts > endUs)) break
                if (firstVideoPts < 0) firstVideoPts = pts
                info.offset = 0
                info.presentationTimeUs = max(0L, pts - firstVideoPts)
                info.flags = sampleFlagsToCodecFlags(extractor.sampleFlags)
                muxer.writeSampleData(outVideo, buf, info)
                onProgress(((pts - firstVideoPts) * 80 / spanUs).toInt().coerceIn(0, 80))
                extractor.advance()
            }
            extractor.unselectTrack(videoTrack)

            // Copy audio track aligned with actual video start.
            if (audioTrack >= 0 && outAudio >= 0) {
                val audioOrigin = if (firstVideoPts >= 0) firstVideoPts else startUs
                extractor.selectTrack(audioTrack)
                extractor.seekTo(audioOrigin, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                while (true) {
                    info.size = extractor.readSampleData(buf, 0)
                    if (info.size < 0) break
                    val pts = extractor.sampleTime
                    if (pts < 0 || (endUs > 0 && pts > endUs)) break
                    if (pts >= audioOrigin) {
                        info.offset = 0
                        info.presentationTimeUs = pts - audioOrigin
                        info.flags = sampleFlagsToCodecFlags(extractor.sampleFlags)
                        muxer.writeSampleData(outAudio, buf, info)
                    }
                    extractor.advance()
                }
            }
            muxerStopped = true
            muxer.stop()
            onProgress(100)
        } finally {
            if (muxerStarted && !muxerStopped) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun sampleFlagsToCodecFlags(flags: Int): Int {
        var out = 0
        if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) out = out or MediaCodec.BUFFER_FLAG_KEY_FRAME
        if ((flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) out = out or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        return out
    }

    private fun reencode(
        outFile: File,
        startUs: Long,
        endUs: Long,
        totalRotation: Int,
        mute: Boolean,
        onProgress: (Int) -> Unit,
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var egl: GlSurfaceTranscoder? = null
        var stThread: HandlerThread? = null
        var muxerStarted = false
        var muxerStopped = false

        try {
            extractor.setDataSource(activity, media.uri, null)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrack < 0) videoTrack = i
                else if (mime.startsWith("audio/") && audioTrack < 0 && !mute) audioTrack = i
            }
            require(videoTrack >= 0) { "No video track" }
            val inVideoFormat = extractor.getTrackFormat(videoTrack)
            val srcW = if (rawW > 0) rawW else inVideoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = if (rawH > 0) rawH else inVideoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val dispW = if (totalRotation % 180 == 0) srcW else srcH
            val dispH = if (totalRotation % 180 == 0) srcH else srcW
            val rawOutW = ((dispW * (cropRight - cropLeft)).toInt() and 0x7FFFFFFE).coerceAtLeast(16)
            val rawOutH = ((dispH * (cropBottom - cropTop)).toInt() and 0x7FFFFFFE).coerceAtLeast(16)

            val inTransfer = inVideoFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0)
            val hdr = if (isHdrTransfer(inTransfer)) {
                findHdrEncoder(inTransfer, rawOutW, rawOutH)
                    ?: throw IOException("Device cannot encode HDR video at ${rawOutW}x$rawOutH")
            } else {
                null
            }
            val outW = hdr?.let { alignSize(rawOutW, it.caps.supportedWidths, it.caps.widthAlignment) } ?: rawOutW
            val outH = hdr?.let { alignSize(rawOutH, it.caps.supportedHeights, it.caps.heightAlignment) } ?: rawOutH

            val fps = inVideoFormat.getNumber(MediaFormat.KEY_FRAME_RATE)?.toInt() ?: 30
            val areaRatio = (outW.toFloat() * outH) / max(1f, dispW.toFloat() * dispH)
            val targetBitrate = (bitrate * areaRatio).toInt().coerceIn(1_500_000, 20_000_000)

            val outMime = if (hdr != null) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val hdrStandard = inVideoFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0).takeIf { it != 0 }
                ?: MediaFormat.COLOR_STANDARD_BT2020
            val hdrRange = inVideoFormat.getInteger(MediaFormat.KEY_COLOR_RANGE, 0).takeIf { it != 0 }
                ?: MediaFormat.COLOR_RANGE_LIMITED
            val hdrStaticInfo = if (hdr != null) inVideoFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate() else null

            val encFormat = MediaFormat.createVideoFormat(outMime, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(15, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (hdr != null) {
                    setInteger(MediaFormat.KEY_PROFILE, hdr.profile)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, hdrStandard)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, inTransfer)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, hdrRange)
                    hdrStaticInfo?.let { setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, it.duplicate()) }
                }
            }
            encoder = if (hdr != null) MediaCodec.createByCodecName(hdr.name) else MediaCodec.createEncoderByType(outMime)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encInputSurface = encoder.createInputSurface()
            encoder.start()

            stThread = HandlerThread("VeilGl").apply { start() }
            egl = GlSurfaceTranscoder(
                encInputSurface,
                outW,
                outH,
                cropLeft,
                cropTop,
                cropRight,
                cropBottom,
                totalRotation,
                if (hdr != null) inTransfer else 0,
                Handler(stThread.looper),
            )

            val inMime = inVideoFormat.getString(MediaFormat.KEY_MIME)!!
            // The renderer applies the rotation, which the decoder would otherwise add a second time.
            inVideoFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(inVideoFormat, egl.decoderSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var outVideoTrack = -1
            var outAudioTrack = -1

            extractor.selectTrack(videoTrack)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decodeDone = false
            var encodeDone = false
            var firstOutPts = -1L
            val spanUs = max(1L, endUs - startUs)

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) encoder.signalEndOfInputStream()
                while (true) {
                    val idx = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFormat = encoder.outputFormat
                            if (hdr != null) {
                                if (outFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0) == 0) {
                                    outFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, hdrStandard)
                                }
                                if (outFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0) == 0) {
                                    outFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, inTransfer)
                                }
                                if (outFormat.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == 0) {
                                    outFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, hdrRange)
                                }
                                if (hdrStaticInfo != null && !outFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                                    outFormat.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo.duplicate())
                                }
                            }
                            outVideoTrack = muxer.addTrack(outFormat)
                            if (audioTrack >= 0) outAudioTrack = muxer.addTrack(extractor.getTrackFormat(audioTrack))
                            muxer.start()
                            muxerStarted = true
                        }
                        idx >= 0 -> {
                            val encoded = encoder.getOutputBuffer(idx)!!
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) encInfo.size = 0
                            if (encInfo.size > 0 && muxerStarted) {
                                encoded.position(encInfo.offset)
                                encoded.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(outVideoTrack, encoded, encInfo)
                            }
                            encoder.releaseOutputBuffer(idx, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encodeDone = true
                                break
                            }
                        }
                    }
                }
            }

            while (!encodeDone) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        val pts = extractor.sampleTime
                        if (size < 0 || (endUs > 0 && pts > endUs + 500_000L)) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, pts, 0)
                            extractor.advance()
                        }
                    }
                }
                if (!decodeDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                    if (outIdx >= 0) {
                        val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val pts = decInfo.presentationTimeUs
                        val inRange = decInfo.size > 0 && pts >= startUs && (endUs <= 0 || pts <= endUs)
                        decoder.releaseOutputBuffer(outIdx, inRange)
                        if (inRange) {
                            if (firstOutPts < 0) firstOutPts = pts
                            egl.awaitAndDraw((pts - firstOutPts) * 1000L)
                            onProgress(((pts - firstOutPts) * 85 / spanUs).toInt().coerceIn(0, 85))
                        }
                        if (eos || (endUs > 0 && pts > endUs)) {
                            decodeDone = true
                            drainEncoder(endOfStream = true)
                        }
                    }
                }
                if (!encodeDone) drainEncoder(endOfStream = false)
            }

            extractor.unselectTrack(videoTrack)

            if (audioTrack >= 0 && outAudioTrack >= 0 && muxerStarted) {
                val origin = if (firstOutPts >= 0) firstOutPts else startUs
                val audioBuf = ByteBuffer.allocate(512 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                extractor.selectTrack(audioTrack)
                extractor.seekTo(origin, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                while (true) {
                    audioInfo.size = extractor.readSampleData(audioBuf, 0)
                    if (audioInfo.size < 0) break
                    val pts = extractor.sampleTime
                    if (pts < 0 || (endUs > 0 && pts > endUs)) break
                    if (pts >= origin) {
                        audioInfo.offset = 0
                        audioInfo.presentationTimeUs = pts - origin
                        audioInfo.flags = sampleFlagsToCodecFlags(extractor.sampleFlags)
                        muxer.writeSampleData(outAudioTrack, audioBuf, audioInfo)
                    }
                    extractor.advance()
                }
            }
            check(muxerStarted) { "No video frames encoded" }
            muxerStopped = true
            muxer.stop()
            onProgress(100)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { egl?.release() }
            runCatching { stThread?.quitSafely() }
            if (muxerStarted && !muxerStopped) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Interactive crop frame over the video preview. */
    private inner class CropOverlay : View(activity) {
        private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
        private val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * dp
        }
        private val handlePaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f * dp
            strokeCap = Paint.Cap.ROUND
        }
        private var dragMode = 0 // 0=none, 1=TL, 2=TR, 3=BL, 4=BR, 5=L, 6=T, 7=R, 8=B, 9=move
        private var lastX = 0f
        private var lastY = 0f
        private var moved = false

        override fun onDraw(canvas: Canvas) {
            val vr = fittedVideoRect()
            if (vr.isEmpty) return
            val l = vr.left + cropLeft * vr.width()
            val t = vr.top + cropTop * vr.height()
            val r = vr.left + cropRight * vr.width()
            val b = vr.top + cropBottom * vr.height()

            if (isCropped()) {
                canvas.drawRect(vr.left, vr.top, vr.right, t, dimPaint)
                canvas.drawRect(vr.left, b, vr.right, vr.bottom, dimPaint)
                canvas.drawRect(vr.left, t, l, b, dimPaint)
                canvas.drawRect(r, t, vr.right, b, dimPaint)
            }
            canvas.drawRect(l, t, r, b, borderPaint)

            val arm = 18f * dp
            // Corner handles
            canvas.drawLine(l, t, l + arm, t, handlePaint)
            canvas.drawLine(l, t, l, t + arm, handlePaint)
            canvas.drawLine(r, t, r - arm, t, handlePaint)
            canvas.drawLine(r, t, r, t + arm, handlePaint)
            canvas.drawLine(l, b, l + arm, b, handlePaint)
            canvas.drawLine(l, b, l, b - arm, handlePaint)
            canvas.drawLine(r, b, r - arm, b, handlePaint)
            canvas.drawLine(r, b, r, b - arm, handlePaint)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val vr = fittedVideoRect()
            if (vr.isEmpty) return false
            val l = vr.left + cropLeft * vr.width()
            val t = vr.top + cropTop * vr.height()
            val r = vr.left + cropRight * vr.width()
            val b = vr.top + cropBottom * vr.height()
            val hit = 28f * dp

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = ev.x
                    lastY = ev.y
                    moved = false
                    dragMode = when {
                        abs(ev.x - l) < hit && abs(ev.y - t) < hit -> 1
                        abs(ev.x - r) < hit && abs(ev.y - t) < hit -> 2
                        abs(ev.x - l) < hit && abs(ev.y - b) < hit -> 3
                        abs(ev.x - r) < hit && abs(ev.y - b) < hit -> 4
                        abs(ev.x - l) < hit && ev.y in t..b -> 5
                        abs(ev.y - t) < hit && ev.x in l..r -> 6
                        abs(ev.x - r) < hit && ev.y in t..b -> 7
                        abs(ev.y - b) < hit && ev.x in l..r -> 8
                        isCropped() && ev.x in l..r && ev.y in t..b -> 9
                        else -> 0
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.x - lastX) / vr.width()
                    val dy = (ev.y - lastY) / vr.height()
                    if (abs(ev.x - lastX) > 4 * dp || abs(ev.y - lastY) > 4 * dp) moved = true
                    lastX = ev.x
                    lastY = ev.y
                    val minSpan = 0.12f
                    when (dragMode) {
                        1 -> { cropLeft = (cropLeft + dx).coerceIn(0f, cropRight - minSpan); cropTop = (cropTop + dy).coerceIn(0f, cropBottom - minSpan) }
                        2 -> { cropRight = (cropRight + dx).coerceIn(cropLeft + minSpan, 1f); cropTop = (cropTop + dy).coerceIn(0f, cropBottom - minSpan) }
                        3 -> { cropLeft = (cropLeft + dx).coerceIn(0f, cropRight - minSpan); cropBottom = (cropBottom + dy).coerceIn(cropTop + minSpan, 1f) }
                        4 -> { cropRight = (cropRight + dx).coerceIn(cropLeft + minSpan, 1f); cropBottom = (cropBottom + dy).coerceIn(cropTop + minSpan, 1f) }
                        5 -> cropLeft = (cropLeft + dx).coerceIn(0f, cropRight - minSpan)
                        6 -> cropTop = (cropTop + dy).coerceIn(0f, cropBottom - minSpan)
                        7 -> cropRight = (cropRight + dx).coerceIn(cropLeft + minSpan, 1f)
                        8 -> cropBottom = (cropBottom + dy).coerceIn(cropTop + minSpan, 1f)
                        9 -> {
                            val w = cropRight - cropLeft
                            val h = cropBottom - cropTop
                            cropLeft = (cropLeft + dx).coerceIn(0f, 1f - w)
                            cropTop = (cropTop + dy).coerceIn(0f, 1f - h)
                            cropRight = cropLeft + w
                            cropBottom = cropTop + h
                        }
                    }
                    if (dragMode != 0) {
                        updateCropResetVisibility()
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && dragMode == 0) togglePlay()
                    dragMode = 0
                    return true
                }
            }
            return true
        }
    }

    /** Thumbnail filmstrip with draggable start/end trim handles and playhead. */
    private inner class TrimBar : View(activity) {
        var durationMs = 0L
        var startMs = 0L
        var endMs = 0L
        var playheadMs = 0L
            set(value) {
                field = value
                invalidate()
            }

        private var thumbs: List<Bitmap> = emptyList()
        private val handleW = 14f * dp
        private val dimPaint = Paint().apply { color = 0xAA000000.toInt() }
        private val handlePaint = Paint().apply { color = context.color(androidx.appcompat.R.attr.colorPrimary) }
        private val gripPaint = Paint().apply { color = context.color(M.attr.colorOnPrimary); strokeWidth = 2f * dp; strokeCap = Paint.Cap.ROUND }
        private val borderPaint = Paint().apply { color = context.color(androidx.appcompat.R.attr.colorPrimary); style = Paint.Style.STROKE; strokeWidth = 2.5f * dp }
        private val playheadPaint = Paint().apply { color = Color.WHITE; strokeWidth = 2f * dp }
        private var activeHandle = 0 // 0=none, 1=start, 2=end, 3=scrub

        fun setThumbs(list: List<Bitmap>) {
            thumbs = list
            invalidate()
        }

        // The handles rest where swipes from the screen edge would otherwise go back.
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
        }

        private fun trackLeft() = handleW
        private fun trackRight() = width - handleW
        private fun msToX(ms: Long) = if (durationMs <= 0) trackLeft() else trackLeft() + (trackRight() - trackLeft()) * (ms.toFloat() / durationMs)
        private fun xToMs(x: Float) = if (durationMs <= 0) 0L else (((x - trackLeft()) / max(1f, trackRight() - trackLeft())).coerceIn(0f, 1f) * durationMs).toLong()

        override fun onDraw(canvas: Canvas) {
            val tl = trackLeft()
            val tr = trackRight()
            val h = height.toFloat()
            if (tr <= tl || h <= 0f) return

            if (thumbs.isNotEmpty()) {
                val cellW = (tr - tl) / thumbs.size
                val dst = RectF()
                for (i in thumbs.indices) {
                    dst.set(tl + i * cellW, 2 * dp, tl + (i + 1) * cellW, h - 2 * dp)
                    canvas.drawBitmap(thumbs[i], null, dst, null)
                }
            }

            val sx = msToX(startMs)
            val ex = msToX(endMs)
            canvas.drawRect(tl, 2 * dp, sx, h - 2 * dp, dimPaint)
            canvas.drawRect(ex, 2 * dp, tr, h - 2 * dp, dimPaint)

            // Top & bottom trim rails
            canvas.drawRect(sx, 2 * dp, ex, h - 2 * dp, borderPaint)

            // Left & right handles
            val r = 4 * dp
            canvas.drawRoundRect(sx - handleW, 0f, sx, h, r, r, handlePaint)
            canvas.drawRoundRect(ex, 0f, ex + handleW, h, r, r, handlePaint)
            canvas.drawLine(sx - handleW / 2f, h * 0.3f, sx - handleW / 2f, h * 0.7f, gripPaint)
            canvas.drawLine(ex + handleW / 2f, h * 0.3f, ex + handleW / 2f, h * 0.7f, gripPaint)

            // Playhead
            val px = msToX(playheadMs).coerceIn(sx, ex)
            canvas.drawLine(px, 0f, px, h, playheadPaint)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (durationMs <= 0) return false
            val sx = msToX(startMs)
            val ex = msToX(endMs)
            val minLenMs = min(500L, durationMs)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val touchSlop = 28f * dp
                    activeHandle = when {
                        abs(ev.x - (sx - handleW / 2f)) < touchSlop -> 1
                        abs(ev.x - (ex + handleW / 2f)) < touchSlop -> 2
                        else -> 3
                    }
                    updateFromX(ev.x, minLenMs)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    updateFromX(ev.x, minLenMs)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeHandle = 0
                    return true
                }
            }
            return true
        }

        private fun updateFromX(x: Float, minLenMs: Long) {
            val ms = xToMs(x)
            when (activeHandle) {
                1 -> {
                    startMs = ms.coerceIn(0L, max(0L, endMs - minLenMs))
                    this@VideoEditor.startMs = startMs
                    playheadMs = startMs
                    runCatching { player?.seekTo(startMs.toInt()) }
                }
                2 -> {
                    endMs = ms.coerceIn(min(durationMs, startMs + minLenMs), durationMs)
                    this@VideoEditor.endMs = endMs
                    playheadMs = endMs
                    runCatching { player?.seekTo(endMs.toInt()) }
                }
                3 -> {
                    val clamped = ms.coerceIn(startMs, endMs)
                    playheadMs = clamped
                    runCatching { player?.seekTo(clamped.toInt()) }
                }
            }
            updateTimeLabel()
            invalidate()
        }
    }
}

private const val EGL_RECORDABLE_ANDROID = 0x3142
private const val EGL_GL_COLORSPACE_KHR = 0x309D
private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540

private fun isHdrTransfer(transfer: Int) =
    transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084

private class HdrEncoder(val name: String, val profile: Int, val caps: MediaCodecInfo.VideoCapabilities)

private fun alignSize(size: Int, supported: android.util.Range<Int>, alignment: Int): Int {
    val step = max(2, alignment)
    val clamped = size.coerceIn(supported.lower, supported.upper)
    val aligned = (clamped / step) * step
    return if (aligned >= supported.lower) aligned else ((supported.lower + step - 1) / step) * step
}

private fun findHdrEncoder(transfer: Int, width: Int, height: Int): HdrEncoder? {
    val wantedProfiles = if (transfer == MediaFormat.COLOR_TRANSFER_ST2084) {
        intArrayOf(
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
        )
    } else {
        intArrayOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
    }
    val preferredFeature = if (transfer == MediaFormat.COLOR_TRANSFER_HLG) {
        MediaCodecInfo.CodecCapabilities.FEATURE_HlgEditing
    } else {
        MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing
    }
    for (codec in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
        if (!codec.isEncoder) continue
        val caps = runCatching { codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: continue
        if (!caps.isFeatureSupported(preferredFeature) && !caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)) {
            continue
        }
        val vc = caps.videoCapabilities ?: continue
        val w = alignSize(width, vc.supportedWidths, vc.widthAlignment)
        val h = alignSize(height, vc.supportedHeights, vc.heightAlignment)
        if (!vc.isSizeSupported(w, h)) continue
        val profile = wantedProfiles.firstOrNull { wanted -> caps.profileLevels.any { it.profile == wanted } } ?: continue
        return HdrEncoder(codec.name, profile, vc)
    }
    return null
}

/** Hardware surface-to-surface OpenGL ES renderer applying crop, rotation, and optional 10-bit HDR passthrough. */
private class GlSurfaceTranscoder(
    encoderSurface: Surface,
    private val outW: Int,
    private val outH: Int,
    cropL: Float,
    cropT: Float,
    cropR: Float,
    cropB: Float,
    totalRotation: Int,
    hdrTransfer: Int,
    callbackHandler: Handler,
) {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val textureId: Int
    private val surfaceTexture: SurfaceTexture
    val decoderSurface: Surface

    private val program: Int
    private val aPos: Int
    private val aTex: Int
    private val uTexMatrix: Int
    private val vertexBuf: ByteBuffer
    private val stMatrix = FloatArray(16)

    private val frameLock = Object()
    private var frameAvailable = false

    init {
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
        val isHdr = hdrTransfer != 0
        val surfAttribs = if (isHdr) {
            val exts = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
            val (ext, space) = if (hdrTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
                "EGL_EXT_gl_colorspace_bt2020_hlg" to EGL_GL_COLORSPACE_BT2020_HLG_EXT
            } else {
                "EGL_EXT_gl_colorspace_bt2020_pq" to EGL_GL_COLORSPACE_BT2020_PQ_EXT
            }
            check("EGL_KHR_gl_colorspace" in exts && ext in exts) { "Missing $ext for HDR export" }
            intArrayOf(EGL_GL_COLORSPACE_KHR, space, EGL14.EGL_NONE)
        } else {
            intArrayOf(EGL14.EGL_NONE)
        }
        val cfgAttribs = if (isHdr) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_NONE,
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
        }
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        check(EGL14.eglChooseConfig(display, cfgAttribs, 0, cfgs, 0, 1, numCfg, 0) && numCfg[0] > 0 && cfgs[0] != null) {
            "No matching EGL config for ${if (isHdr) "10-bit HDR" else "SDR"}"
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, if (isHdr) 3 else 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(display, cfgs[0], encoderSurface, surfAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setOnFrameAvailableListener({
            synchronized(frameLock) {
                frameAvailable = true
                frameLock.notifyAll()
            }
        }, callbackHandler)
        decoderSurface = Surface(surfaceTexture)

        val vShader = compileShader(
            GLES20.GL_VERTEX_SHADER,
            if (isHdr) {
                """
                #version 300 es
                in vec2 aPos;
                in vec2 aTex;
                uniform mat4 uTexMatrix;
                out vec2 vTex;
                void main() {
                    gl_Position = vec4(aPos, 0.0, 1.0);
                    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
                }
                """.trimIndent()
            } else {
                """
                attribute vec2 aPos;
                attribute vec2 aTex;
                uniform mat4 uTexMatrix;
                varying vec2 vTex;
                void main() {
                    gl_Position = vec4(aPos, 0.0, 1.0);
                    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
                }
                """.trimIndent()
            },
        )
        val fShader = compileShader(
            GLES20.GL_FRAGMENT_SHADER,
            if (isHdr) {
                """
                #version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTex;
                uniform samplerExternalOES uTex;
                out vec4 fragColor;
                void main() {
                    fragColor = texture(uTex, vTex);
                }
                """.trimIndent()
            } else {
                """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTex;
                uniform samplerExternalOES uTex;
                void main() {
                    gl_FragColor = texture2D(uTex, vTex);
                }
                """.trimIndent()
            },
        )
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vShader)
            GLES20.glAttachShader(it, fShader)
            GLES20.glLinkProgram(it)
            val status = IntArray(1)
            GLES20.glGetProgramiv(it, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "Program link failed: ${GLES20.glGetProgramInfoLog(it)}" }
        }
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")

        // Map each NDC corner (ox, oy) through display crop rect and inverse totalRotation into raw GL texture coords.
        fun uvForCorner(ox: Float, oy: Float): Pair<Float, Float> {
            val dx = cropL + (ox * 0.5f + 0.5f) * (cropR - cropL)
            val dy = cropT + (0.5f - oy * 0.5f) * (cropB - cropT)
            val (ux, uy) = when (totalRotation % 360) {
                90 -> dy to (1f - dx)
                180 -> (1f - dx) to (1f - dy)
                270 -> (1f - dy) to dx
                else -> dx to dy
            }
            return ux to (1f - uy)
        }
        val corners = arrayOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)
        val floats = FloatArray(16)
        for (i in 0 until 4) {
            val (ox, oy) = corners[i]
            val (tx, ty) = uvForCorner(ox, oy)
            floats[i * 4 + 0] = ox
            floats[i * 4 + 1] = oy
            floats[i * 4 + 2] = tx
            floats[i * 4 + 3] = ty
        }
        vertexBuf = ByteBuffer.allocateDirect(floats.size * 4).order(ByteOrder.nativeOrder()).apply {
            asFloatBuffer().put(floats)
            position(0)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val status = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(s)}" }
        return s
    }

    fun awaitAndDraw(ptsNs: Long) {
        synchronized(frameLock) {
            while (!frameAvailable) {
                frameLock.wait(2500)
                if (!frameAvailable) return
            }
            frameAvailable = false
        }
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)

        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, stMatrix, 0)

        vertexBuf.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)
        vertexBuf.position(8)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsNs)
        EGL14.eglSwapBuffers(display, eglSurface)
    }

    fun release() {
        decoderSurface.release()
        surfaceTexture.release()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }
}
