package com.rvc.app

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

/**
 * 音频引擎保活服务。
 *
 * 为什么必须有它：
 *   MIUI 在 App 进入后台后会冻结进程（日志实测：
 *   "com.rvc.app/10344(31763): visible->invisible... invisible->background"），
 *   冻结后 RVC 推理线程停摆、注入通道写入阻塞，
 *   微信/录音机读到的是静音或原始麦克风。
 *
 * 有前台服务（FOREGROUND_SERVICE_MICROPHONE 类型）之后，
 * 系统把进程视为"正在录音"的活跃进程，不会冻结。
 */
class RvcAudioService : Service() {

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        // 被系统杀掉后自动重启，保证变声不中断
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "变声运行中",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持音频引擎在后台运行"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, RvcComposeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = builder
            .setContentTitle("变声运行中")
            .setContentText("麦克风 → 变声 → 注入，后台保持运行")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "rvc_audio"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.rvc.app.STOP_AUDIO"

        fun start(ctx: Context) {
            val i = Intent(ctx, RvcAudioService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, RvcAudioService::class.java)) }
        }
    }
}
