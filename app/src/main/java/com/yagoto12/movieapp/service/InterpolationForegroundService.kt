package com.yagoto12.movieapp.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yagoto12.movieapp.MainActivity
import com.yagoto12.movieapp.MovieAppApplication
import java.util.concurrent.atomic.AtomicBoolean

class InterpolationForegroundService : Service() {

    private var isInForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14-16: Always satisfy startForeground contract promptly when invoked via startForegroundService.
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "フレーム補間処理中"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "処理を実行しています..."
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0
        val max = intent?.getIntExtra(EXTRA_MAX, 100) ?: 100
        val indeterminate = intent?.getBooleanExtra(EXTRA_INDETERMINATE, true) ?: true

        if (intent == null || intent.action == ACTION_STOP) {
            if (!isInForeground) {
                // If started via startForegroundService and immediately stopped, call startForeground briefly
                // only when needed, then stop safely.
                runCatching { stopSelfResult(startId) }
            } else {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                isInForeground = false
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val notification = buildNotification(this, title, text, progress, max, indeterminate)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.onFailure { t ->
            Log.w(TAG, "startForeground failed safely (continuing without FGS): ${t.javaClass.simpleName}: ${t.message}")
            isServiceRequested.set(false)
            stopSelf()
        }.getOrDefault(false)

        if (started) {
            isInForeground = true
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached (fgsType=$fgsType); stopping cleanly.")
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        isInForeground = false
        isServiceRequested.set(false)
        stopSelf()
    }

    override fun onDestroy() {
        isInForeground = false
        isServiceRequested.set(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "InterpolationFGS"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.yagoto12.movieapp.action.START_SERVICE"
        const val ACTION_STOP = "com.yagoto12.movieapp.action.STOP_SERVICE"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_PROGRESS = "extra_progress"
        const val EXTRA_MAX = "extra_max"
        const val EXTRA_INDETERMINATE = "extra_indeterminate"

        private val isServiceRequested = AtomicBoolean(false)

        /**
         * Starts the ForegroundService at most once per active job.
         * Subsequent progress updates should call [updateNotification] directly
         * to avoid repeated startForegroundService IPC races (ForegroundServiceDidNotStartInTimeException).
         */
        fun start(
            context: Context,
            title: String,
            text: String,
            progress: Int = 0,
            max: Int = 100,
            indeterminate: Boolean = true
        ) {
            if (!isServiceRequested.compareAndSet(false, true)) {
                updateNotification(context, title, text, progress, max, indeterminate)
                return
            }
            val intent = Intent(context, InterpolationForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_MAX, max)
                putExtra(EXTRA_INDETERMINATE, indeterminate)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { t ->
                isServiceRequested.set(false)
                Log.w(TAG, "Unable to start foreground service: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        /**
         * Updates the ongoing progress notification directly via NotificationManager
         * without calling startForegroundService repeatedly.
         */
        fun updateNotification(
            context: Context,
            title: String,
            text: String,
            progress: Int,
            max: Int,
            indeterminate: Boolean
        ) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val notification = buildNotification(context, title, text, progress, max, indeterminate)
                nm.notify(NOTIFICATION_ID, notification)
            }
        }

        /**
         * Stops the ForegroundService safely only if it was actually started.
         */
        fun stop(context: Context) {
            if (!isServiceRequested.compareAndSet(true, false)) {
                runCatching {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.cancel(NOTIFICATION_ID)
                }
                return
            }
            runCatching {
                context.stopService(Intent(context, InterpolationForegroundService::class.java))
            }
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            }
        }

        fun buildNotification(
            context: Context,
            title: String,
            text: String,
            progress: Int,
            max: Int,
            indeterminate: Boolean
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, MovieAppApplication.CHANNEL_INTERPOLATION)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .setProgress(max.coerceAtLeast(1), progress.coerceIn(0, max.coerceAtLeast(1)), indeterminate)
                .build()
        }
    }
}
