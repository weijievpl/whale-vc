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
import com.rvc.app.EarbackPolicy
import com.rvc.app.RvcAudioService
import com.rvc.app.WhaleCommandCoordinator
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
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
    /** 【第三波 6a】收起换窗的代际：再次展开 / 新的切换会让排队中的换窗作废。 */
    private var collapseSeq = 0

    private fun runOnMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    override fun onCreate() {
        super.onCreate()
        if (!BackgroundServiceNotice.promote(this, "悬浮岛控制已就绪")) stopSelf()
        host = FloatingIslandHost(this)
        val mode = IslandTriggerMode.fromStorage(prefs.getString(KEY_TRIGGER_MODE, null))
        val earbackEnabled = AppPrefs.of(this, PrefStore.MAIN)
            .getBoolean(EarbackPolicy.PREFERENCE_KEY, true)
        AppAudioPreview.muteLocalPlayback = EarbackPolicy.muteLocalPlayback(earbackEnabled)
        IslandStateBus.update { it.copy(triggerMode = mode, earbackEnabled = earbackEnabled) }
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
            applyVisibility()
        } else {
            IslandStateBus.update { it.copy(floating = false, expanded = false) }
            host?.relayoutForExpanded(false)
            host?.hide()
        }
        return START_NOT_STICKY
    }

    private fun setFloating(enabled: Boolean) {
        if (!enabled) {
            IslandStateBus.update { it.copy(floating = false, expanded = false) }
            host?.relayoutForExpanded(false)
            host?.hide()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            IslandStateBus.update { it.copy(floating = false, expanded = false) }; IslandStateBus.notify("请先授予悬浮窗权限", IslandNoticePolicy.ERROR_TTL_MS)
            host?.hide()
            return
        }
        IslandStateBus.update { it.copy(floating = true) }
        applyVisibility()
    }

    private fun setExpanded(expanded: Boolean) {
        val snapshot = IslandStateBus.snapshot.value
        if (!snapshot.floating || !Settings.canDrawOverlays(this)) {
            IslandStateBus.update { it.copy(expanded = false, floating = false) }
            host?.hide()
            return
        }
        collapseSeq++
        // 【第三波 6a】展开 → 收起：总线先置 expanded = false，让展开面板播完反向动画，EXIT_MS 后再换回胶囊窗口；
        // 期间再次展开（或任何新的切换）会让 collapseSeq 前进，排队中的换窗作废，面板直接动画回展开态。
        if (IslandTransitionPolicy.shouldDeferCollapse(snapshot.expanded, expanded)) {
            IslandStateBus.update { it.copy(expanded = false) }
            val seq = collapseSeq
            mainHandler.postDelayed({
                if (seq == collapseSeq && !IslandStateBus.snapshot.value.expanded) applyVisibility()
            }, IslandTransitionPolicy.EXIT_MS)
            return
        }
        IslandStateBus.update { it.copy(expanded = expanded) }
        applyVisibility()
    }

    private fun setTriggerMode(mode: IslandTriggerMode) {
        prefs.edit().putString(KEY_TRIGGER_MODE, mode.storageValue).apply()
        IslandStateBus.update { it.copy(triggerMode = mode, expanded = false) }
        applyVisibility()
    }

    private fun applyVisibility() {
        val state = IslandStateBus.snapshot.value
        if (!state.floating || !Settings.canDrawOverlays(this)) {
            host?.hide()
            if (!Settings.canDrawOverlays(this)) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            }
            IslandStateBus.update { it.copy(floating = false, expanded = false) }
            return
        }
        if (!IslandTriggerPolicy.shouldShowVisibleOverlay(true, true, state.triggerMode, state.expanded)) {
            host?.hide()
            IslandStateBus.update { it.copy(expanded = false) }
            return
        }
        val attached = host?.show(state.expanded) == true
        if (!attached) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            IslandStateBus.update { it.copy(floating = false, expanded = false) }; IslandStateBus.notify("悬浮窗未能显示，请检查权限", IslandNoticePolicy.ERROR_TTL_MS)
            host?.hide()
        } else {
            val laidOut = host?.relayoutForExpanded(state.expanded) == true
            if (!laidOut) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                IslandStateBus.update { it.copy(floating = false, expanded = false) }; IslandStateBus.notify("悬浮窗布局已失效，请重新开启", IslandNoticePolicy.ERROR_TTL_MS)
                host?.hide()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        host?.onConfigurationChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        collapseSeq++ // 作废排队中的收起换窗，服务销毁后不再碰窗口。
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

        /** Model/API-only trigger configuration; settings UI may bind this without duplicating policy. */
        fun setTriggerMode(context: Context, mode: IslandTriggerMode) {
            AppPrefs.of(context, PrefStore.ISLAND).edit().putString(KEY_TRIGGER_MODE, mode.storageValue).apply()
            IslandStateBus.update { it.copy(triggerMode = mode, expanded = false) }
            IslandStateBus.command(IslandCommand.SetTriggerMode(mode))
        }

        fun triggerMode(context: Context): IslandTriggerMode =
            IslandTriggerMode.fromStorage(AppPrefs.of(context, PrefStore.ISLAND).getString(KEY_TRIGGER_MODE, null))
    }
}
