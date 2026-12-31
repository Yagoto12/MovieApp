package com.yagoto12.movieapp

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class MovieAppApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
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
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_INTERPOLATION = "interpolation_progress_channel"
    }
}
