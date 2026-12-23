/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island


import com.rvc.app.AppPrefs
import com.rvc.app.PrefStore
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.IBinder
import android.provider.Settings
import com.rvc.app.AppAudioPreview
import com.rvc.app.AppForeground
import com.rvc.app.EarbackPolicy
import com.rvc.app.RvcAudioService
import com.rvc.app.WhaleCommandCoordinator
import com.rvc.app.hotkey.VolumeKeyTransportController
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import com.rvc.app.BackgroundServiceNotice

/** User-enabled WindowManager overlay controller; permission and attachment failures remain off. */
class IslandOverlayService : Service() {
    private var host: FloatingIslandHost? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val prefs by lazy { AppPrefs.of(this, PrefStore.ISLAND) }
    private var fallbackBackend: WhaleCommandCoordinator.Backend? = null
    private var overlayPort: WhaleCommandCoordinator.OverlayPort? = null

    private fun runOnMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    override fun onCreate() {
        super.onCreate()
        if (!BackgroundServiceNotice.promote(this, "悬浮岛控制已就绪")) stopSelf()
        host = FloatingIslandHost(this, onUnavailable = ::onOverlayUnavailable)
        val earbackEnabled = AppPrefs.of(this, PrefStore.MAIN)
            .getBoolean(EarbackPolicy.PREFERENCE_KEY, true)
        AppAudioPreview.muteLocalPlayback = EarbackPolicy.muteLocalPlayback(earbackEnabled)
        IslandStateBus.update { it.copy(triggerMode = effectiveTriggerMode(this), earbackEnabled = earbackEnabled, autoHideInApp = autoHideInApp(this)) }
        val fallback = WhaleCommandCoordinator.ServiceBackend(this)
        val port = object : WhaleCommandCoordinator.OverlayPort {
            override fun execute(command: IslandCommand): Boolean = when (command) {
                IslandCommand.ToggleExpand -> {
                    runOnMain {
                        if (IslandTriggerPolicy.acceptsTouch(IslandStateBus.snapshot.value.triggerMode)) {
                            setExpanded(!IslandStateBus.snapshot.value.expanded)
                        }
                    }
                    true
                }
                is IslandCommand.TriggerToggle -> {
                    runOnMain {
                        if (IslandTriggerPolicy.accepts(IslandStateBus.snapshot.value.triggerMode, command.source)) {
                            setExpanded(!IslandStateBus.snapshot.value.expanded)
                        }
                    }
                    true
                }
                is IslandCommand.SetExpanded -> { runOnMain { setExpanded(command.expanded) }; true }
                is IslandCommand.SetFloating -> { runOnMain { setFloating(command.enabled) }; true }
                is IslandCommand.SetTriggerMode -> { runOnMain { setTriggerMode(command.mode) }; true }
                is IslandCommand.Move -> { runOnMain { host?.updatePosition(command.x, command.y) }; true }
                IslandCommand.ResetPosition -> {
                    runOnMain {
                        IslandStateBus.update { it.copy(expanded = false) }
                        host?.resetToSafeAnchor()
                        applyPresence()
                    }
                    true
                }
                else -> false
            }
        }
        fallbackBackend = fallback
        overlayPort = port
        WhaleCommandCoordinator.attachFallback(fallback)
        WhaleCommandCoordinator.attachOverlay(port)
        WhaleCommandCoordinator.installBus()
        followForeground()
        followKeyChannel()
    }

    /** 音量键接上或断开时，重新对一次真正生效的触发方式；正展开着的控制台不受影响。 */
    private fun followKeyChannel() {
        scope.launch {
            VolumeKeyTransportController.reachable.collect {
                val mode = effectiveTriggerMode(this@IslandOverlayService)
                if (mode != IslandStateBus.snapshot.value.triggerMode) {
                    IslandStateBus.update { it.copy(triggerMode = mode) }
                    applyPresence()
                }
            }
        }
    }

    /** 回到鲸变就收起、离开就出现；拨动「在鲸变应用内自动隐藏灵动岛」也当场生效。 */
    private fun followForeground() {
        scope.launch {
            combine(
                AppForeground.inApp,
                IslandStateBus.snapshot.map { it.autoHideInApp }.distinctUntilChanged(),
            ) { inApp, autoHide -> inApp to autoHide }.collect { (inApp, autoHide) ->
                IslandStateBus.update {
                    if (IslandPresencePolicy.collapseOnReturn(autoHide, inApp, it.expanded)) it.copy(expanded = false) else it
                }
                applyPresence()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BackgroundServiceNotice.promote(this, "悬浮岛控制已就绪")) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val requested = intent?.getBooleanExtra(EXTRA_ENABLED, true) == true
        if (requested && Settings.canDrawOverlays(this)) {
            IslandStateBus.update { it.copy(floating = true) }
            applyPresence()
        } else {
            IslandStateBus.update { it.copy(floating = false, expanded = false) }
            host?.hide()
        }
        return START_NOT_STICKY
    }

    private fun setFloating(enabled: Boolean) {
        if (!enabled) {
            IslandStateBus.update { it.copy(floating = false, expanded = false) }
            host?.hide()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            IslandStateBus.update { it.copy(floating = false, expanded = false) }; IslandStateBus.notify("请先授予悬浮窗权限", IslandNoticePolicy.ERROR_TTL_MS)
            host?.hide()
            return
        }
        IslandStateBus.update { it.copy(floating = true) }
        applyPresence()
    }

    private fun setExpanded(expanded: Boolean) {
        val snapshot = IslandStateBus.snapshot.value
        if (!snapshot.floating || !Settings.canDrawOverlays(this)) {
            IslandStateBus.update { it.copy(expanded = false, floating = false) }
            host?.hide()
            return
        }
        IslandStateBus.update { it.copy(expanded = expanded) }
        applyPresence()
    }

    private fun setTriggerMode(mode: IslandTriggerMode) {
        saveTriggerMode(this, mode)
        IslandStateBus.update { it.copy(triggerMode = effectiveTriggerMode(this), expanded = false) }
        applyPresence()
    }

    /** 把总开关、权限、展开状态与前后台合成一个「该是什么样子」交给宿主；怎么走过去（动画、换窗）由宿主决定。 */
    private fun applyPresence() {
        val state = IslandStateBus.snapshot.value
        val allowed = Settings.canDrawOverlays(this)
        if (!state.floating || !allowed) {
            host?.hide()
            if (!allowed) prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            IslandStateBus.update { it.copy(floating = false, expanded = false) }
            return
        }
        host?.present(
            IslandPresencePolicy.target(
                floating = true,
                canDrawOverlays = true,
                mode = state.triggerMode,
                expanded = state.expanded,
                autoHideInApp = state.autoHideInApp,
                inApp = AppForeground.inApp.value,
            ),
        )
    }

    /** 窗口挂不上：如实关掉开关并说明原因（应用内自动隐藏不算，那时本来就不该有窗口）。 */
    private fun onOverlayUnavailable() {
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        IslandStateBus.update { it.copy(floating = false, expanded = false) }
        IslandStateBus.notify("悬浮窗未能显示，请检查权限", IslandNoticePolicy.ERROR_TTL_MS)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        host?.onConfigurationChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        scope.cancel()
        overlayPort?.let(WhaleCommandCoordinator::detachOverlay)
        fallbackBackend?.let(WhaleCommandCoordinator::detachFallback)
        overlayPort = null
        fallbackBackend = null
        host?.hide(); host = null
        IslandStateBus.update { it.copy(floating = false, expanded = false) }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ENABLED = "enabled"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TRIGGER_MODE = "trigger_mode"
        /** 有这个记号，说明存下的触发模式已经管着音量键（T-129）；没有就是旧版留下的，要先折算一次。 */
        private const val KEY_MODE_DRIVES_KEYS = "trigger_mode_drives_keys"

        fun isEnabled(context: Context): Boolean =
            AppPrefs.of(context, PrefStore.ISLAND).getBoolean(KEY_ENABLED, false) &&
                Settings.canDrawOverlays(context)

        /**
         * Reconciles persisted user preference with real overlay service liveness on app resume.
         * Prevents the "toggle stays ON after relaunch while island disappeared" state drift.
         */
        fun reconcile(context: Context): Boolean {
            val prefs = AppPrefs.of(context, PrefStore.ISLAND)
            val wanted = prefs.getBoolean(KEY_ENABLED, false)
            if (!wanted) return false
            if (!Settings.canDrawOverlays(context)) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                setEnabled(context, false)
                return false
            }
            val started = setEnabled(context, true)
            if (!started) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            }
            return started
        }

        /** Synchronous request result: false means the user has not granted overlay permission or start failed. */
        fun setEnabled(context: Context, enabled: Boolean): Boolean {
            val prefs = AppPrefs.of(context, PrefStore.ISLAND)
            if (!enabled) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                IslandStateBus.update { it.copy(floating = false, expanded = false) }
                return runCatching { context.stopService(Intent(context, IslandOverlayService::class.java)); true }.getOrDefault(false)
            }
            if (!Settings.canDrawOverlays(context)) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                IslandStateBus.update { it.copy(floating = false, expanded = false) }; IslandStateBus.notify("请先授予悬浮窗权限", IslandNoticePolicy.ERROR_TTL_MS)
                return false
            }
            return runCatching {
                prefs.edit().putBoolean(KEY_ENABLED, true).apply()
                IslandStateBus.update { it.copy(floating = true) }
                val intent = Intent(context, IslandOverlayService::class.java).putExtra(EXTRA_ENABLED, true)
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrElse {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                IslandStateBus.update { it.copy(floating = false, expanded = false) }; IslandStateBus.notify("悬浮窗启动失败", IslandNoticePolicy.ERROR_TTL_MS)
                false
            }
        }

        /** 触发模式是唯一的开关：先落盘，音量键跟着接上或放开，正在运行的岛当场换过去。 */
        fun setTriggerMode(context: Context, mode: IslandTriggerMode) {
            saveTriggerMode(context, mode)
            VolumeKeyTransportController.reconcile(context)
            IslandStateBus.update { it.copy(triggerMode = effectiveTriggerMode(context), expanded = false) }
            IslandStateBus.command(IslandCommand.SetTriggerMode(mode))
        }

        /** 用户选的触发模式。升级后第一次读到时，把旧版单独的音量键开关折算进来并落盘，此后只认这一个值。 */
        fun triggerMode(context: Context): IslandTriggerMode {
            val prefs = AppPrefs.of(context, PrefStore.ISLAND)
            val stored = prefs.getString(KEY_TRIGGER_MODE, null)
            if (prefs.getBoolean(KEY_MODE_DRIVES_KEYS, false)) return IslandTriggerMode.fromStorage(stored)
            return IslandTriggerPolicy.migrated(stored, VolumeKeyTransportController.legacySwitchOn(context))
                .also { saveTriggerMode(context, it) }
        }

        private fun saveTriggerMode(context: Context, mode: IslandTriggerMode) {
            AppPrefs.of(context, PrefStore.ISLAND).edit()
                .putString(KEY_TRIGGER_MODE, mode.storageValue)
                .putBoolean(KEY_MODE_DRIVES_KEYS, true)
                .apply()
        }

        /** 此刻真正生效的触发方式：音量键接不上时先按「仅手点」用着。 */
        private fun effectiveTriggerMode(context: Context): IslandTriggerMode =
            IslandTriggerPolicy.effectiveModeForChannel(triggerMode(context), VolumeKeyTransportController.reachable.value)

        /** 「在鲸变应用内自动隐藏灵动岛」，默认开启。 */
        fun autoHideInApp(context: Context): Boolean =
            AppPrefs.of(context, PrefStore.ISLAND).getBoolean(IslandPresencePolicy.KEY_AUTO_HIDE, IslandPresencePolicy.AUTO_HIDE_DEFAULT)

        /** 只改开关，不改总开关；服务在运行就当场收起或出现。 */
        fun setAutoHideInApp(context: Context, enabled: Boolean) {
            AppPrefs.of(context, PrefStore.ISLAND).edit().putBoolean(IslandPresencePolicy.KEY_AUTO_HIDE, enabled).apply()
            IslandStateBus.update { it.copy(autoHideInApp = enabled) }
        }
    }
}
