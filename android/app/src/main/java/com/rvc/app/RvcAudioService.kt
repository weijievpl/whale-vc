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
        RvcDiagnostics.record("ForegroundService.onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RvcDiagnostics.record("ForegroundService.onStartCommand action=${intent?.action}")
        if (intent?.action == ACTION_STOP) {
            stopEverythingAsync(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        val ok = startAsForeground()
        if (!ok) {
            stopSelf()
            return START_NOT_STICKY
        }
        WhaleVcTileService.requestSync(this)
        WhaleCommandCoordinator.syncRuntime(engineRunning = true, injectRunning = VirtualMicEngine.isRunning())
        if (AppPrefs.of(this, PrefStore.ISLAND).getBoolean("enabled", false) && android.provider.Settings.canDrawOverlays(this)) {
            com.rvc.app.island.IslandOverlayService.setEnabled(this, true)
        }
        // Android 14+ 禁止后台重启 microphone FGS；使用 START_NOT_STICKY 防止被系统回收后后台自启抛 SecurityException
        return START_NOT_STICKY
    }

    private fun startAsForeground(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "变声运行中",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "让变声在后台继续运行"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }

        val notif = notification(this)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
            shown = true
            true
        } catch (t: Throwable) {
            // Android 14–16 处于非 TOP_APP 豁免态（如副屏/后台/分屏切换瞬间）启动
            // microphone FGS 会抛 SecurityException；降级跳过保活而不崩溃进程。
            RvcDiagnostics.record("ForegroundService.startForeground denied: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 【v0.3.6 关键修复：服务退出必须彻底让出麦克风】
     */
    override fun onDestroy() {
        RvcDiagnostics.record("ForegroundService.onDestroy")
        shown = false
        RvcDiagnostics.flushTimeline("ForegroundService.onDestroy")
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        }
        WhaleVcTileService.requestSync(this)
        WhaleCommandCoordinator.syncRuntime(engineRunning = false, injectRunning = false)
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务划掉 App：不要留后台幽灵录音
        stopEverythingAsync(applicationContext)
        stopSelf()
        WhaleVcTileService.requestSync(this)
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        private const val CHANNEL_ID = "rvc_audio"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "${BuildConfig.APPLICATION_ID}.STOP_AUDIO"

        private const val DEFAULT_LINE = "点一下回到鲸变"
        /** 常驻通知此刻在不在、第二行写什么。读写都在主线程。 */
        private var shown = false
        private var line = DEFAULT_LINE

        /** 对方听不听得见变了，通知栏那一行跟着改；没开着就只记下，不凭空冒出一条通知。 */
        internal fun showReach(ctx: Context, verdict: MicCheck.Verdict?) {
            val next = verdict?.brief ?: DEFAULT_LINE
            if (next == line) return
            line = next
            if (!shown) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.notify(NOTIF_ID, notification(ctx)) }
        }

        private fun notification(ctx: Context): Notification {
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, RvcComposeActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            // 使用 BroadcastReceiver 接收通知栏「停止变声」，在 Android 14–16 后台态也 100% 可达
            val stopPending = PendingIntent.getBroadcast(
                ctx, 1,
                Intent(ctx, RvcStopReceiver::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle("变声运行中")
                .setContentText(line)
                .setSmallIcon(com.rvc.app.R.drawable.ic_stat_whale)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "停止变声", stopPending).build())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
        }

        fun start(ctx: Context): Boolean {
            val i = Intent(ctx, RvcAudioService::class.java)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
                true
            }.onFailure {
                RvcDiagnostics.record("ForegroundService.start failed: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(false)
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, RvcAudioService::class.java)) }
        }

        internal fun stopEverythingAsync(appCtx: Context) {
            // 【第 8 轮返工】停机流程发起**之前**捕获世代号：若清理期间用户重新
            // 启动引擎（世代已推进），这次迟到的旧停机收尾会被 writeStoppedIf 拒绝，
            // 不会把新运行态覆写回 engineRunning=false。
            val stopGen = StatusSnapshot.currentGeneration()
            Thread({
                // 【第 10 轮收口】把 stop/release/stopService/快照写入全部置于同一
                // lifecycleLock 临界区：新启动若先推进世代，这个旧停机整体跳过；
                // 停机若先获锁，则完整清理结束后新启动才可推进并启动服务。
                StatusSnapshot.runTeardownIfCurrent(stopGen) {
                    runCatching { AppAudioPreview.stop() }
                    runCatching { VirtualMicEngine.release(appCtx) }
                    runCatching { stop(appCtx) }
                    // 【0.5.1 热修】停机后刷新磁盘终态快照。
                    runCatching {
                        StatusSnapshot.writeStoppedIf(
                            appCtx.filesDir,
                            "已通过通知栏停止变声",
                            expectedGeneration = stopGen,
                        ) { !AppAudioPreview.isRunning() }
                    }
                }
                WhaleVcTileService.requestSync(appCtx)
            }, "whalevc-notif-stop").apply { isDaemon = true }.start()
        }
    }
}

/** 通知栏「停止变声」快捷广播接收器：后台态同样 100% 可达，不触发后台启动服务限制。 */
class RvcStopReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == RvcAudioService.ACTION_STOP) {
            RvcAudioService.stopEverythingAsync(context.applicationContext)
        }
    }
}
