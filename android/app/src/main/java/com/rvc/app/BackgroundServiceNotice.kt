package com.rvc.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.app.Service
import android.content.pm.ServiceInfo

/** Shared low-priority control notification for Root/overlay lifecycle services. */
internal object BackgroundServiceNotice {
    const val ID = 1002
    private const val CHANNEL = "whale_control"

    fun promote(service: Service, text: String): Boolean = runCatching {
        val notification = notification(service, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            @Suppress("DEPRECATION") service.startForeground(ID, notification)
        }
        true
    }.getOrDefault(false)

    fun notification(context: Context, text: String): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "后台控制", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    description = "音量键与悬浮岛后台控制"
                },
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
        return builder.setSmallIcon(R.drawable.ic_stat_whale)
            .setContentTitle("鲸变后台控制")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }
}
