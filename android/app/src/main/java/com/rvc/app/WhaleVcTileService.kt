package com.rvc.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

    private val scope = MainScope()
    private var watching: Job? = null
    private var stopping = false

    override fun onTileAdded() {
        super.onTileAdded()
        QuickTile.note(this, added = true)
        show(face())
    }

    override fun onTileRemoved() {
        QuickTile.note(this, added = false)
        super.onTileRemoved()
    }

    /** 面板拉开：先写一次，之后状态每变一次就跟着改，直到面板收起。 */
    override fun onStartListening() {
        super.onStartListening()
        QuickTile.note(this, added = true)
        stopping = false
        show(face())
        watching?.cancel()
        watching = scope.launch {
            combine(revision, IslandStateBus.snapshot) { _, _ -> face() }.distinctUntilChanged().collect { show(it) }
        }
    }

    override fun onStopListening() {
        watching?.cancel()
        watching = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val running = AppAudioPreview.isRunning() || VirtualMicEngine.isRunning()
        if (running || WhaleCommandCoordinator.currentMode() == EngineMode.STARTING) {
            stopping = true
            show(TileFace(false, "正在停止…"))
            // 真正停下来之后，状态自己会变，磁贴跟着改成「点击开启变声」；这里不提前替它宣布。
            if (!WhaleCommandCoordinator.dispatch(IslandCommand.StopEngine)) {
                RvcAudioService.stopEverythingAsync(applicationContext)
                if (!running) WhaleCommandCoordinator.syncRuntime(engineRunning = false, injectRunning = false)
            }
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

    private fun face(): TileFace {
        val engine = AppAudioPreview.isRunning()
        val inject = VirtualMicEngine.isRunning()
        if (!engine && !inject) stopping = false
        return TileFace.of(WhaleCommandCoordinator.currentMode(), engine, inject, stopping)
    }

    private fun show(face: TileFace) {
        val tile = qsTile ?: return
        tile.label = QuickTile.label
        tile.state = if (face.on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = face.words
        tile.updateTile()
    }

    companion object {
        const val EXTRA_QUICK_START = "whalevc_quick_start"
        private const val REQ_QUICK_START = 1002

        /** 变声或注入状态变了就加一：面板开着的磁贴当场改字；没开时什么都不用做，下次拉开面板会重新读。 */
        private val revision = MutableStateFlow(0)

        /**
         * 不用系统的 requestListeningState：它只对「主动模式」的磁贴生效。
         * 也不改成主动模式——那样进程一旦被系统收走，磁贴会一直停在「运行中」。
         */
        @Suppress("UNUSED_PARAMETER")
        fun requestSync(ctx: Context) = revision.update { it + 1 }
    }
}
