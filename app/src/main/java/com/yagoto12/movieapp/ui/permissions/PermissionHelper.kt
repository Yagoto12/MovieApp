package com.yagoto12.movieapp.ui.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

object PermissionHelper {

    /**
     * Returns all runtime permissions required for Nearby Connections (Android 10-16),
     * notifications, and video file access.
     */
    fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()

        // Bluetooth & Nearby Wi-Fi
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
            list += Manifest.permission.POST_NOTIFICATIONS
            list += Manifest.permission.READ_MEDIA_VIDEO
        } else {
            list += Manifest.permission.READ_EXTERNAL_STORAGE
        }

        // ACCESS_FINE_LOCATION is required by Nearby Connections on Android 10-12 and some OEM ROMs
        list += Manifest.permission.ACCESS_FINE_LOCATION

        return list.distinct().toTypedArray()
    }

    fun missingPermissions(context: Context): List<String> {
        return requiredPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAllPermissions(context: Context): Boolean = missingPermissions(context).isEmpty()

    fun humanReadableLabel(permission: String): String = when (permission) {
        Manifest.permission.BLUETOOTH_SCAN -> "Bluetooth スキャン"
        Manifest.permission.BLUETOOTH_ADVERTISE -> "Bluetooth アドバタイズ"
        Manifest.permission.BLUETOOTH_CONNECT -> "Bluetooth 接続"
        Manifest.permission.NEARBY_WIFI_DEVICES -> "付近の Wi-Fi デバイス"
        Manifest.permission.ACCESS_FINE_LOCATION -> "位置情報（ローカル端末探索用）"
        Manifest.permission.POST_NOTIFICATIONS -> "通知（バックグラウンド進捗表示）"
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_EXTERNAL_STORAGE -> "動画ファイル読み取り"
        else -> permission.substringAfterLast('.')
    }
}
