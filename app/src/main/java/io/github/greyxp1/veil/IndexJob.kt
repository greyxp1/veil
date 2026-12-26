package io.github.greyxp1.veil

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.BatteryManager
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

private const val DOWNLOAD = 1
private const val LIBRARY = 2
private const val NEW = 3

// The most new files to read without a charger.
private const val FEW = 50

// The battery percentage to leave alone, even on a charger that can't keep up.
private const val LOW = 30

// The longest side of a picture while reading its text.
private const val READ_SIZE = 1600

/** Prepares photos for search: everything while charging, and a few new ones at any time. */
class IndexJob : JobService() {
    private val running = ConcurrentHashMap<Int, Thread>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.jobId
        val thread = Thread({
            val done = runCatching { work(id) }.onFailure { Log.w("Veil", "Preparing photo search failed", it) }.getOrDefault(false)
            if (running.remove(id, Thread.currentThread())) {
                if (id == NEW) {
                    watch(this)
                    if (!done) schedule(this)
                }
                jobFinished(params, !done && id != NEW)
            }
        }, "index")
        thread.priority = Thread.MIN_PRIORITY
        running[id] = thread
        thread.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)
        if (params.jobId == NEW) watch(this)
        return params.jobId != NEW
    }

    /** Returns whether nothing is left to do. */
    private fun work(id: Int): Boolean {
        val self = Thread.currentThread()
        val stopped = { running[id] !== self }
        val model = Model(this)
        if (id == DOWNLOAD) {
            model.download(stopped)
            if (model.ready) schedule(this)
            return model.ready
        }
        if (!model.ready) return true
        // Whatever is already at it also picks up what's new, but the library job checks again in case that gets killed.
        if (!busy.tryLock()) return id == NEW
        try {
            if (id == NEW && PhotoIndex.get(this).missing().size > FEW) {
                schedule(this)
                return true
            }
            return index(this, stopped)
        } finally {
            busy.unlock()
        }
    }

    companion object {
        private val busy = ReentrantLock()

        /** Keeps photo search up to date from now on, first downloading its model. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!Model(context).ready) {
                if (scheduler.getPendingJob(DOWNLOAD) == null) scheduler.schedule(
                    job(context, DOWNLOAD).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).build(),
                )
                return
            }
            if (scheduler.getPendingJob(LIBRARY) == null) scheduler.schedule(
                job(context, LIBRARY).setRequiresCharging(true).build(),
            )
            if (scheduler.getPendingJob(NEW) == null) watch(context)
        }

        private fun watch(context: Context) {
            val job = JobInfo.Builder(NEW, ComponentName(context, IndexJob::class.java)).setTriggerContentUpdateDelay(10_000)
            for (uri in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
                job.addTriggerContentUri(JobInfo.TriggerContentUri(uri, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            }
            context.getSystemService(JobScheduler::class.java).schedule(job.build())
        }

        private fun job(context: Context, id: Int) =
            JobInfo.Builder(id, ComponentName(context, IndexJob::class.java)).setPersisted(true)

        /** Prepares what's missing until [stopped] and returns whether that's everything. */
        private fun index(context: Context, stopped: () -> Boolean): Boolean {
            val index = PhotoIndex.get(context)
            var missing = index.missing()
            if (missing.isEmpty()) return true
            val failed = HashSet<Long>()
            var retryable = false
            Model(context).Pictures().use { pictures ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).use { reader ->
                    val ahead = Executors.newSingleThreadExecutor()
                    try {
                        fun read(media: Media) = ahead.submit<Pair<Bitmap?, String?>> {
                            val picture = try {
                                open(context, media)
                            } catch (e: Exception) {
                                Log.w("Veil", "Opening ${media.uri} failed", e)
                                return@submit null to null
                            }
                            val text = if (media.video) "" else try {
                                Tasks.await(reader.process(InputImage.fromBitmap(picture, 0))).text
                            } catch (e: Exception) {
                                Log.w("Veil", "Reading text from ${media.uri} failed", e)
                                null
                            }
                            picture to text
                        }
                        while (missing.isNotEmpty()) {
                            var next = read(missing[0])
                            for ((i, media) in missing.withIndex()) {
                                if (stopped()) {
                                    next.cancel(false)
                                    return false
                                }
                                val (picture, text) = next.get()
                                // The next one is read while this one is described.
                                missing.getOrNull(i + 1)?.let { next = read(it) }
                                when {
                                    picture == null -> {
                                        if (index.fail(media)) retryable = true
                                        failed += media.id
                                    }
                                    text == null -> {
                                        if (index.fail(media)) {
                                            retryable = true
                                            failed += media.id
                                        } else {
                                            val vector = try {
                                                pictures.describe(picture)
                                            } catch (e: Exception) {
                                                Log.w("Veil", "Describing ${media.uri} failed", e)
                                                null
                                            }
                                            if (vector != null) index.save(media, vector, "") else failed += media.id
                                        }
                                    }
                                    else -> {
                                        val vector = try {
                                            pictures.describe(picture)
                                        } catch (e: Exception) {
                                            Log.w("Veil", "Describing ${media.uri} failed", e)
                                            if (index.fail(media)) retryable = true
                                            failed += media.id
                                            continue
                                        }
                                        index.save(media, vector, text)
                                    }
                                }
                            }
                            missing = index.missing().filter { it.id !in failed }
                        }
                    } finally {
                        ahead.shutdown()
                        ahead.awaitTermination(1, TimeUnit.MINUTES)
                    }
                }
            }
            return !retryable
        }

        private fun open(context: Context, media: Media): Bitmap =
            if (media.video) context.contentResolver.loadThumbnail(media.uri, Size(512, 512), null)
            else ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, media.uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val side = max(info.size.width, info.size.height)
                if (side > READ_SIZE) decoder.setTargetSize(max(1, info.size.width * READ_SIZE / side), max(1, info.size.height * READ_SIZE / side))
            }

        /** Hands a large batch to [IndexService] while charging. Only works while Veil is on the screen. */
        fun hurry(context: Context) {
            if (!Model(context).ready || !powered(context) || PhotoIndex.get(context).missing().size <= FEW) return
            context.startForegroundService(Intent(context, IndexService::class.java))
        }

        /** Whether there's power to spare. A weak charger counts, though Android calls that discharging under load. */
        fun powered(context: Context): Boolean {
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
            return battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 && battery.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) >= LOW
        }

        /** Takes over from the jobs until everything is ready or [stopped]. */
        fun finish(context: Context, stopped: () -> Boolean) {
            context.getSystemService(JobScheduler::class.java).cancel(LIBRARY)
            busy.withLock {
                schedule(context)
                index(context, stopped)
            }
        }
    }
}
