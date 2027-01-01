package com.yagoto12.movieapp

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MovieAppApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        createNotificationChannels()
    }

    private fun installCrashRecorder() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val report = "[$ts] Thread=${thread.name} (SDK=${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})\n$sw"
                crashLogFile(this).writeText(report.take(8000))
                Log.e("MovieAppCrash", report)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_INTERPOLATION,
                "フレーム補間処理",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "動画フレーム補間・端末間分散処理の進捗を表示します"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_INTERPOLATION = "interpolation_progress_channel"
        private const val CRASH_FILE_NAME = "last_crash.txt"

        private fun crashLogFile(context: Context): File = File(context.filesDir, CRASH_FILE_NAME)

        fun readLastCrash(context: Context): String? = runCatching {
            val f = crashLogFile(context)
            if (f.exists() && f.length() > 0) f.readText() else null
        }.getOrNull()

        fun clearLastCrash(context: Context) {
            runCatching { crashLogFile(context).delete() }
        }
    }
}
