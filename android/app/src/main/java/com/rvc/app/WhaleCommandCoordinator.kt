package com.rvc.app

import android.content.Context
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus
import java.lang.ref.WeakReference

/** Single process command owner shared by Compose, the overlay service, tiles and key transports. */
enum class EngineMode { OFF, RUNNING, STARTING, PREVIEW, INJECTING, BYPASS, STOPPING, FAILED }

object EngineModePolicy {
    fun targetFor(command: IslandCommand, current: EngineMode): EngineMode? = when (command) {
        IslandCommand.ToggleEngine -> if (current == EngineMode.INJECTING || current == EngineMode.PREVIEW || current == EngineMode.STARTING) EngineMode.OFF else EngineMode.RUNNING
        IslandCommand.StopEngine -> EngineMode.OFF
        IslandCommand.ToggleBypass -> if (current == EngineMode.BYPASS) EngineMode.RUNNING else EngineMode.BYPASS
        else -> null
    }

    fun project(engineRunning: Boolean, injectRunning: Boolean, bypass: Boolean): EngineMode = when {
        engineRunning && injectRunning -> EngineMode.INJECTING
        engineRunning -> EngineMode.PREVIEW
        bypass -> EngineMode.BYPASS
        else -> EngineMode.OFF
    }
}

/**
 * Coordinator deliberately has no Activity/View reference. The VM adapter is weak and the service
 * adapter remains available when the Activity is gone, while visual commands are owned by the
 * overlay service. Commands are never routed through two competing synchronous handlers.
 */
object WhaleCommandCoordinator {
    interface Backend {
        fun execute(command: IslandCommand, targetMode: EngineMode?): Boolean
    }

    interface OverlayPort {
        fun execute(command: IslandCommand): Boolean
    }

    private val lock = Any()
    private var primary: Backend? = null
    private var fallback: Backend? = null
    private var overlay: OverlayPort? = null
    private var mode: EngineMode = EngineMode.OFF
    private var reach: MicCheck.Verdict? = null

    fun currentMode(): EngineMode = synchronized(lock) { mode }

    fun installBus() {
        IslandStateBus.setCommandSink { dispatch(it) }
    }

    fun attachPrimary(backend: Backend) = synchronized(lock) { primary = backend }
    fun detachPrimary(backend: Backend) = synchronized(lock) { if (primary === backend) primary = null }
    fun attachFallback(backend: Backend) = synchronized(lock) { fallback = backend }
    fun detachFallback(backend: Backend) = synchronized(lock) { if (fallback === backend) fallback = null }
    fun attachOverlay(port: OverlayPort) = synchronized(lock) { overlay = port }
    fun detachOverlay(port: OverlayPort) = synchronized(lock) { if (overlay === port) overlay = null }

    fun dispatch(command: IslandCommand): Boolean {
        val target = synchronized(lock) { EngineModePolicy.targetFor(command, mode) }
        val overlayHandled = when (command) {
            IslandCommand.ToggleExpand, is IslandCommand.TriggerToggle, is IslandCommand.SetExpanded,
            is IslandCommand.SetFloating, is IslandCommand.SetTriggerMode, is IslandCommand.Move,
            IslandCommand.ResetPosition -> synchronized(lock) { overlay }?.execute(command) == true
            else -> false
        }
        if (overlayHandled) return true

        val backends = synchronized(lock) { listOfNotNull(primary, fallback).distinct() }
        // 先进入「正在启动 / 正在停止」再交给后端：后端当场就没启动成时会自己报回来，不能反过来被这里盖掉。
        val before = if (target == null) null else synchronized(lock) {
            mode.also {
                mode = when (target) {
                    EngineMode.RUNNING -> EngineMode.STARTING
                    EngineMode.OFF -> EngineMode.STOPPING
                    else -> target
                }
                projectSnapshotLocked()
            }
        }
        for (backend in backends) {
            if (runCatching { backend.execute(command, target) }.getOrDefault(false)) return true
        }
        if (before != null) synchronized(lock) {
            mode = before
            projectSnapshotLocked()
        }
        return false
    }

    fun syncRuntime(engineRunning: Boolean, injectRunning: Boolean, bypass: Boolean = currentMode() == EngineMode.BYPASS) {
        synchronized(lock) {
            mode = EngineModePolicy.project(engineRunning, injectRunning, bypass)
            projectSnapshotLocked()
        }
    }

    /** 启动没成（[starting] = false：跑到一半断了）：回到待命，灵动岛上也说一声；具体原因在鲸变里看。 */
    fun startFailed(starting: Boolean = true) {
        syncRuntime(engineRunning = false, injectRunning = false, bypass = false)
        IslandStateBus.notify(
            if (starting) "没能开始变声，打开鲸变看原因" else "变声中断了，打开鲸变看原因",
            com.rvc.app.island.IslandNoticePolicy.ERROR_TTL_MS,
        )
    }

    /** 对方听不听得见（[MicCheck]）。变成听不见的那一刻在灵动岛上弹一次，之后一直写着，直到好了。 */
    internal fun reportReach(verdict: MicCheck.Verdict?) {
        val broke = synchronized(lock) {
            val was = reach
            reach = verdict
            projectSnapshotLocked()
            verdict?.reach == MicCheck.Reach.BROKEN && was?.reach != MicCheck.Reach.BROKEN
        }
        if (broke) verdict?.brief?.let { IslandStateBus.notify(it, com.rvc.app.island.IslandNoticePolicy.ERROR_TTL_MS) }
    }

    private fun projectSnapshotLocked() {
        val current = mode
        IslandStateBus.update { snapshot ->
            snapshot.copy(
                engineRunning = current == EngineMode.PREVIEW || current == EngineMode.INJECTING,
                bypass = current == EngineMode.BYPASS,
                runtimeStatus = when (current) {
                    EngineMode.INJECTING -> reach?.brief ?: "变声运行中 · 通道已开"
                    EngineMode.PREVIEW -> reach?.brief ?: "变声运行中"
                    EngineMode.RUNNING -> "正在启动变声…"
                    EngineMode.BYPASS -> "原声保命已开启"
                    EngineMode.STARTING -> "正在启动变声…"
                    EngineMode.STOPPING -> "正在停止变声…"
                    EngineMode.FAILED -> "变声启动失败"
                    EngineMode.OFF -> "鲸变已就绪"
                },
            )
        }
    }

    class ViewModelBackend(vm: RvcViewModel) : Backend {
        private val ref = WeakReference(vm)
        override fun execute(command: IslandCommand, targetMode: EngineMode?): Boolean {
            val viewModel = ref.get() ?: return false
            when (command) {
            IslandCommand.ToggleEngine, IslandCommand.ToggleBypass -> {
                    val target = targetMode ?: return false
                    viewModel.setHalActive(target == EngineMode.RUNNING || target == EngineMode.PREVIEW || target == EngineMode.INJECTING)
                }
                is IslandCommand.SetEarbackEnabled -> viewModel.setEarbackEnabled(command.enabled)
                is IslandCommand.SelectVoice -> viewModel.setCurrentRole(command.roleId)
                IslandCommand.StopEngine -> viewModel.setHalActive(false, forceStop = true)
                else -> return false
            }
            return true
        }
    }

    /** Safe fallback for an Activity-free process; role selection remains queued until a VM exists. */
    class ServiceBackend(private val context: Context) : Backend {
        override fun execute(command: IslandCommand, targetMode: EngineMode?): Boolean {
            val app = context.applicationContext
            when (command) {
                IslandCommand.StopEngine -> {
                    RvcAudioService.stopEverythingAsync(app)
                    IslandStateBus.notify("请打开鲸变停止变声", com.rvc.app.island.IslandNoticePolicy.ERROR_TTL_MS)
                }
                IslandCommand.ToggleEngine, IslandCommand.ToggleBypass -> when (targetMode) {
                    EngineMode.BYPASS, EngineMode.OFF -> RvcAudioService.stopEverythingAsync(app)
                    EngineMode.RUNNING, EngineMode.PREVIEW, EngineMode.INJECTING -> RvcAudioService.start(app)
                    else -> return false
                }
                is IslandCommand.SetEarbackEnabled -> {
                    AppPrefs.of(app, PrefStore.MAIN).edit()
                        .putBoolean(EarbackPolicy.PREFERENCE_KEY, command.enabled).apply()
                    AppAudioPreview.muteLocalPlayback = !command.enabled
                }
                is IslandCommand.SelectVoice -> {
                    IslandStateBus.notify("请打开鲸变换音色", com.rvc.app.island.IslandNoticePolicy.ERROR_TTL_MS)
                    return false
                }
                else -> return false
            }
            return true
        }
    }
}
