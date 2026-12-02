package com.rvc.app

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 系统控制中心快捷磁贴（借鉴 Sonic-Keyframe / UniWave）。
 *
 * Android 14+ 合规双向策略：
 *   · 变声/注入运行中点击 → 后台直接安全停机（释放 VirtualMic + AppAudioPreview +
 *     前台服务），无需切出微信/游戏。
 *   · 未运行时点击 → 通过合规的 startActivityAndCollapse 拉起前台 Activity 并触发
 *     quick_start，合法获取 FOREGROUND_SERVICE_TYPE_MICROPHONE 豁免，避免后台直启崩溃。
 *   · 锁屏时点击 → 走 unlockAndRun，禁止锁屏静默开麦。
 */
class WhaleVcTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val running = AppAudioPreview.isRunning() || VirtualMicEngine.isRunning()
        if (running) {
            qsTile?.let { tile ->
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "正在停止…"
                }
                tile.updateTile()
            }
            val appCtx = applicationContext
            Thread({
                runCatching { VirtualMicEngine.release(appCtx) }
                runCatching { AppAudioPreview.stop() }
                runCatching { RvcAudioService.stop(appCtx) }
                runCatching { syncTile() }
            }, "whalevc-tile-stop").apply { isDaemon = true }.start()
            return
        }

        if (isLocked) {
            unlockAndRun { launchQuickStart() }
        } else {
            launchQuickStart()
        }
    }

    private fun launchQuickStart() {
        val intent = Intent(this, RvcComposeActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(EXTRA_QUICK_START, true)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    REQ_QUICK_START,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val running = AppAudioPreview.isRunning()
        val injectOn = VirtualMicEngine.isRunning()
        tile.label = if (BuildConfig.DESIGN_BUILD) "鲸变 UI" else "鲸变变声"
        tile.state = if (running || injectOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                running && injectOn -> "运行中 · 注入已开"
                running -> "运行中 · 试听"
                injectOn -> "注入通道已开"
                else -> "点击开启变声"
            }
        }
        tile.updateTile()
    }

    companion object {
        const val EXTRA_QUICK_START = "whalevc_quick_start"
        private const val REQ_QUICK_START = 1002

        fun requestSync(ctx: Context) {
            runCatching {
                val appCtx = ctx.applicationContext
                requestListeningState(
                    appCtx,
                    ComponentName(appCtx, WhaleVcTileService::class.java),
                )
            }
        }
    }
}
