/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import java.lang.reflect.Proxy

/**
 * Non-root, zero-Accessibility dual-engine hardware volume key listener:
 * 1. Official MediaSessionManager.setOnVolumeKeyLongPressListener (auto-granted by Shizuku
 *    via `cmd package grant <pkg> android.permission.SET_VOLUME_KEY_LONG_PRESS_LISTENER`) —
 *    handles long-press even at 0% / 100% volume across any foreground app.
 * 2. Complementary VOLUME_CHANGED_ACTION double-tap detector with silent volume rollback —
 *    works across all Android 10-17 OEMs even if system long-press listener is restricted.
 */
internal object VolumeKeySystemLongPressBridge {
    private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
    private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
    private const val LONG_PRESS_COOLDOWN_MS = 550L

    data class StartResult(
        val longPressRegistered: Boolean,
        val doubleTapRegistered: Boolean,
    ) {
        val anyActive: Boolean get() = longPressRegistered || doubleTapRegistered
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val doubleTapDetector = VolumeChangeDoubleTapDetector()
    private val consistencyGate = VolumeChangeConsistencyGate()
    @Volatile private var registeredContext: Context? = null
    @Volatile private var volumeReceiver: BroadcastReceiver? = null
    @Volatile private var longPressActive: Boolean = false
    @Volatile private var lastLongPressHandledMs: Long = 0L

    @Synchronized
    fun start(
        context: Context,
        expandKeyProvider: () -> VolumeKeyStateMachine.Key,
        onCommand: (VolumeKeyStateMachine.Command) -> Unit,
    ): StartResult {
        stop()
        val appCtx = context.applicationContext
        registeredContext = appCtx
        doubleTapDetector.reset()

        val longPressOk = registerSystemLongPress(appCtx, expandKeyProvider, onCommand)
        longPressActive = longPressOk
        val doubleTapOk = registerVolumeDoubleTapReceiver(appCtx, expandKeyProvider, onCommand)
        if (!longPressOk && !doubleTapOk) {
            registeredContext = null
        }
        return StartResult(longPressRegistered = longPressOk, doubleTapRegistered = doubleTapOk)
    }

    @Synchronized
    fun stop() {
        val ctx = registeredContext
        registeredContext = null
        if (ctx != null && longPressActive) {
            runCatching { clearSystemLongPress(ctx) }
        }
        longPressActive = false
        volumeReceiver?.let { receiver ->
            if (ctx != null) runCatching { ctx.unregisterReceiver(receiver) }
        }
        volumeReceiver = null
        doubleTapDetector.reset()
        consistencyGate.reset()
    }

    private fun registerSystemLongPress(
        context: Context,
        expandKeyProvider: () -> VolumeKeyStateMachine.Key,
        onCommand: (VolumeKeyStateMachine.Command) -> Unit,
    ): Boolean = runCatching {
        val msm = context.getSystemService(MediaSessionManager::class.java) ?: return false
        val listenerClass = Class.forName("android.media.session.MediaSessionManager\$OnVolumeKeyLongPressListener")
        val setter = MediaSessionManager::class.java.getMethod(
            "setOnVolumeKeyLongPressListener",
            listenerClass,
            Handler::class.java,
        )
        val proxy = Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass)) { _, method, args ->
            if (method.name == "onVolumeKeyLongPress") {
                val event = args?.firstOrNull() as? KeyEvent
                if (event != null) handleLongPressKeyEvent(event, expandKeyProvider, onCommand)
            }
            null
        }
        setter.invoke(msm, proxy, mainHandler)
        true
    }.getOrDefault(false)

    private fun clearSystemLongPress(context: Context) {
        val msm = context.getSystemService(MediaSessionManager::class.java) ?: return
        val listenerClass = Class.forName("android.media.session.MediaSessionManager\$OnVolumeKeyLongPressListener")
        val setter = MediaSessionManager::class.java.getMethod(
            "setOnVolumeKeyLongPressListener",
            listenerClass,
            Handler::class.java,
        )
        setter.invoke(msm, null, null)
    }

    private fun handleLongPressKeyEvent(
        event: KeyEvent,
        expandKeyProvider: () -> VolumeKeyStateMachine.Key,
        onCommand: (VolumeKeyStateMachine.Command) -> Unit,
    ) {
        if (event.action != KeyEvent.ACTION_DOWN) return
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> VolumeKeyStateMachine.Key.VOLUME_UP
            KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeKeyStateMachine.Key.VOLUME_DOWN
            else -> return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastLongPressHandledMs < LONG_PRESS_COOLDOWN_MS) return
        lastLongPressHandledMs = now
        val command = if (key == expandKeyProvider()) {
            VolumeKeyStateMachine.Command.ToggleExpand
        } else {
            VolumeKeyStateMachine.Command.ToggleBypass
        }
        onCommand(command)
    }

    private fun registerVolumeDoubleTapReceiver(
        context: Context,
        expandKeyProvider: () -> VolumeKeyStateMachine.Key,
        onCommand: (VolumeKeyStateMachine.Command) -> Unit,
    ): Boolean = runCatching {
        val audioManager = context.getSystemService(AudioManager::class.java)
        if (audioManager != null) {
            VolumeChangeConsistencyGate.ALLOWED_STREAMS.forEach { s ->
                runCatching { consistencyGate.seed(s, audioManager.getStreamVolume(s)) }
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_VOLUME_CHANGED) return
                val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
                val newVal = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
                val prevVal = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
                if (stream < 0 || newVal < 0 || prevVal < 0 || newVal == prevVal) return
                // 导出接收器可被任意 App 伪造：只信任与 AudioManager 真实音量一致的广播。
                val actual = audioManager?.let { am -> runCatching { am.getStreamVolume(stream) }.getOrNull() }
                val max = audioManager?.let { am -> runCatching { am.getStreamMaxVolume(stream) }.getOrNull() }
                if (consistencyGate.check(stream, prevVal, newVal, actual, max) != VolumeChangeConsistencyGate.Verdict.ACCEPT) return
                val detection = doubleTapDetector.onVolumeChanged(
                    streamType = stream,
                    prevVolume = prevVal,
                    newVolume = newVal,
                    uptimeMs = SystemClock.uptimeMillis(),
                    expandKey = expandKeyProvider(),
                ) ?: return
                if (audioManager != null) {
                    runCatching { audioManager.setStreamVolume(detection.restoreStream, detection.restoreVolume, 0) }
                }
                onCommand(detection.command)
            }
        }
        val filter = IntentFilter(ACTION_VOLUME_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        volumeReceiver = receiver
        true
    }.getOrDefault(false)
}
