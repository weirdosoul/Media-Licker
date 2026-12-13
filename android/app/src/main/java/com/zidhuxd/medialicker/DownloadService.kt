package com.zidhuxd.medialicker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/** Keeps downloads running (with a progress notification) while the app is in the background. */
class DownloadService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val tick = object : Runnable {
        override fun run() {
            if (Jobs.activeCount() == 0) {
                stopSelf()
                return
            }
            wakeLock?.acquire(10 * 60_000L) // renewed for as long as something is downloading
            getSystemService(NotificationManager::class.java).notify(ID, build())
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // A silent but not "low" channel: low ones are folded to one line, which hides the bar.
        val manager = getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel("downloads")
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Download progress", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
            },
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MediaLicker:download")
            .apply {
                setReferenceCounted(false)
                acquire(10 * 60_000L)
            }
        // Keeps Wi-Fi awake with the screen off.
        @Suppress("DEPRECATION")
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MediaLicker:download")
            .apply { acquire() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) Jobs.cancelAll()
        startForeground(ID, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    // Android 15 limits how long this kind of service may run in a day.
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    private fun build(): Notification {
        val progress = Jobs.progress()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_FILES), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(progress.title)
            .setContentText(progress.text)
            .setProgress(100, progress.percent, progress.percent <= 0)
            .setCategory(Notification.CATEGORY_PROGRESS)
            // Without this Android holds the notification back for ten seconds.
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancel", PendingIntent.getService(
                this, 1, Intent(this, DownloadService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE,
            )).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "progress"
        private const val ID = 1
        private const val ALL = 2
        private const val DONE = "finished"
        private const val CANCEL = "com.zidhuxd.medialicker.CANCEL"

        /** "Saved" (tap to open) or "failed" (tap to see why), for downloads started outside the app. */
        fun finished(context: Context, job: Jobs.Job, saved: Pair<Uri, String>?) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT),
            )
            val tap = if (saved != null) {
                Intent(Intent.ACTION_VIEW).setDataAndType(saved.first, saved.second)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            } else Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_FILES)
            manager.notify(
                job.id.hashCode(),
                Notification.Builder(context, DONE)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(job.title)
                    .setContentText(if (saved != null) "Saved. Tap to open." else job.error)
                    .setContentIntent(PendingIntent.getActivity(context, job.id.hashCode(), tap, PendingIntent.FLAG_IMMUTABLE))
                    .setAutoCancel(true)
                    .build(),
            )
        }

        /** Clears this app's notifications and leaves one for the whole queue. */
        fun allFinished(context: Context, saved: Int, failed: Int) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT),
            )
            manager.cancelAll()
            val files = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_FILES),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val title = when {
                failed == 0 -> "All downloads complete"
                saved == 0 -> "Downloads failed"
                else -> "Downloads finished"
            }
            manager.notify(
                ALL,
                Notification.Builder(context, DONE)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(title)
                    .setContentText("$saved saved" + if (failed > 0) ", $failed failed" else "")
                    .setContentIntent(files)
                    .addAction(Notification.Action.Builder(null, "Open Files", files).build())
                    .setAutoCancel(true)
                    .build(),
            )
        }

        fun start(context: Context) {
            // Jobs are only created from a visible screen, so a foreground start is allowed.
            runCatching { context.startForegroundService(Intent(context, DownloadService::class.java)) }
        }
    }
}
