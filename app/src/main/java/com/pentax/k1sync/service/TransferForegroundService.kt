package com.pentax.k1sync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.pentax.k1sync.MainActivity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TransferForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
    }

    override fun onDestroy() {
        isServiceActive.set(false)
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        isServiceActive.set(false)
        shouldRun.set(false)
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf(startId)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isServiceActive.set(false)
                shouldRun.set(false)
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_UPDATE, ACTION_START -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "Pentax Lab 正在传输照片"
                val progress = intent.getIntExtra(EXTRA_PROGRESS, 0)
                val max = intent.getIntExtra(EXTRA_MAX, 100)
                val detail = intent.getStringExtra(EXTRA_DETAIL) ?: "后台保活传输中..."
                val intentGen = intent.getIntExtra(EXTRA_GEN, -1)
                val notification = buildNotification(this, title, detail, progress, max)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    isServiceActive.set(true)
                } catch (_: Exception) {
                    isServiceActive.set(false)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                // If stop() was called while startForegroundService() was in flight, satisfy startForeground() first,
                // then tear down immediately to avoid both ForegroundServiceDidNotStartInTimeException and stuck notifications.
                if (!shouldRun.get() || (intentGen >= 0 && intentGen != runGeneration.get())) {
                    isServiceActive.set(false)
                    try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
                    stopSelf(startId)
                }
            }
            else -> {
                if (!shouldRun.get()) {
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "pentax_k1_transfer_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.pentax.k1sync.action.START"
        const val ACTION_UPDATE = "com.pentax.k1sync.action.UPDATE"
        const val ACTION_STOP = "com.pentax.k1sync.action.STOP"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_DETAIL = "extra_detail"
        const val EXTRA_PROGRESS = "extra_progress"
        const val EXTRA_MAX = "extra_max"
        private const val EXTRA_GEN = "extra_gen"

        private val isServiceActive = AtomicBoolean(false)
        private val shouldRun = AtomicBoolean(false)
        private val runGeneration = AtomicInteger(0)

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        "Pentax Lab 后台传图保活",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        private fun buildNotification(
            context: Context,
            title: String,
            detail: String,
            progress: Int,
            max: Int
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val contentIntent = PendingIntent.getActivity(context, 0, openIntent, pendingFlags)

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(detail)
                .setContentIntent(contentIntent)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setProgress(max, progress, max <= 0)
                .build()
        }

        /**
         * Ensures the foreground service is running. Once active, subsequent updates use NotificationManager.notify()
         * directly — completely eliminating Android 12-15 ForegroundServiceStartNotAllowedException in background!
         */
        fun updateProgress(context: Context, title: String, detail: String, progress: Int, max: Int) {
            val appCtx = context.applicationContext
            createChannel(appCtx)
            shouldRun.set(true)
            val gen = runGeneration.get()
            if (isServiceActive.get()) {
                try {
                    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.notify(NOTIFICATION_ID, buildNotification(appCtx, title, detail, progress, max))
                    return
                } catch (_: Exception) {
                }
            }
            val intent = Intent(appCtx, TransferForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_MAX, max)
                putExtra(EXTRA_GEN, gen)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appCtx.startForegroundService(intent)
                else appCtx.startService(intent)
            } catch (_: Exception) {
                // Fallback: if app is already backgrounded on Android 12+, still update notification cleanly
                try {
                    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.notify(NOTIFICATION_ID, buildNotification(appCtx, title, detail, progress, max))
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            shouldRun.set(false)
            runGeneration.incrementAndGet()
            isServiceActive.set(false)
            try {
                appCtx.stopService(Intent(appCtx, TransferForegroundService::class.java))
            } catch (_: Exception) {
            }
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {
            }
        }
    }
}
