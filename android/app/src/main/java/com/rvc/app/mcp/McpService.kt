/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.rvc.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「AI 连接」开着的时候常驻的那条通知：一直看得见它开着，下拉就能断开。
 * 它和连接同生同死：通知挂不住就不开，划掉应用、被系统收走就断开，也不会自己重新开起来。
 */
class McpService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val host get() = McpLink.host(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            combine(host.look, host.log.look) { look, seen -> look.on to line(look, seen) }.distinctUntilChanged().collectLatest { (on, line) ->
                if (on) {
                    getSystemService(NotificationManager::class.java).notify(ID, notice(line))
                } else {
                    // 换配对码、换端口是关一下马上再开。过一会儿还关着就是真的关了（刚点开又点关、新端口被占着），通知不能还说开着。
                    delay(SETTLE_MS)
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!promote()) {
            off(this)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            CLOSE -> off(this)
            HALT -> halt(this)
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        off(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        val home = applicationContext
        hands.launch { McpLink.host(home).close() }
        super.onDestroy()
    }

    private fun promote(): Boolean = runCatching {
        val notice = notice(line(host.look.value, host.log.look.value))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) startForeground(ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, notice)
    }.isSuccess

    private fun line(look: McpLook, seen: McpSeen): String =
        listOfNotNull(look.reach.title, seen.client?.let { "$it 连上过" } ?: "还没有人连上").joinToString(" · ")

    private fun notice(line: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "AI 连接", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                description = "AI 连接开着时一直显示"
            },
        )
        val home = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_whale).setContentTitle("AI 连接已打开").setContentText(line)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(home)
            .addAction(button(HALT, "停声音并断开")).addAction(button(CLOSE, "断开")).build()
    }

    private fun button(action: String, text: String): Notification.Action = Notification.Action.Builder(
        Icon.createWithResource(this, R.drawable.ic_stat_whale), text,
        PendingIntent.getService(this, 0, Intent(this, McpService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE),
    ).build()

    companion object {
        private const val ID = 1003
        private const val CHANNEL = "whale_mcp"
        private const val HALT = "halt"
        private const val CLOSE = "close"
        private const val SETTLE_MS = 1_500L

        /** 开关门要等锁、读写文件，都在后台做；界面关了也做完。 */
        private val hands = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** 打开。只在鲸变正开在屏幕上时叫。没开成时原因在 [McpLook.trouble]，通知没挂上就当没开。 */
        internal fun on(context: Context) {
            val home = context.applicationContext
            hands.launch {
                val host = McpLink.host(home)
                if (!host.open()) return@launch
                val up = withContext(Dispatchers.Main) { runCatching { ContextCompat.startForegroundService(home, Intent(home, McpService::class.java)) }.isSuccess }
                if (!up) host.close()
            }
        }

        internal fun off(context: Context) {
            val home = context.applicationContext
            hands.launch {
                McpLink.host(home).close()
                home.stopService(Intent(home, McpService::class.java))
            }
        }

        /** 急停：当场什么都不再答应，排着队的「开始变声」也作废；再停声音、断开。停声音要等它真的停了，断开不等它。 */
        internal fun halt(context: Context) {
            val home = context.applicationContext
            McpLink.host(home).shut()
            hands.launch { McpLink.halt(home) }
            off(home)
        }

        /** 改设置、换配对码。 */
        internal fun change(context: Context, work: (McpHost) -> Unit) {
            val home = context.applicationContext
            hands.launch { work(McpLink.host(home)) }
        }
    }
}
