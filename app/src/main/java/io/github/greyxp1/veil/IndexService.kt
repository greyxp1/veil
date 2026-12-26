package io.github.greyxp1.veil

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.util.Log

private const val CHANNEL = "search"

/** Prepares a large library for search. Android limits jobs to the slowest cores and half an hour, which would take days. */
class IndexService : Service() {
    @Volatile
    private var running: Thread? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Photo search", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_search).setContentTitle("Preparing photo search").build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        if (running != null) return START_NOT_STICKY
        running = Thread({
            val self = Thread.currentThread()
            val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "veil:search")
            awake.acquire()
            try {
                IndexJob.finish(this) { running !== self || !IndexJob.powered(this) }
            } catch (e: Exception) {
                Log.w("Veil", "Preparing photo search failed", e)
            } finally {
                awake.release()
                stopSelf()
            }
        }, "index").apply { start() }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, type: Int) = stopSelf()

    override fun onDestroy() {
        running = null
    }
}
