/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import com.rvc.app.BackgroundServiceNotice
import android.os.SystemClock
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus

/** Explicitly opt-in Root input reader; WhaleVC has no accessibility key route. */
class RootInputService : Service() {
    private var transport: RootInputTransport? = null

    override fun onCreate() {
        super.onCreate()
        if (!BackgroundServiceNotice.promote(this, "音量键控制已就绪")) stopSelf()
        transport = RootInputTransport(
            onCommand = { command ->
                val expandCode = if (VolumeKeyTransportController.currentExpandKey() == VolumeKeyStateMachine.Key.VOLUME_UP) {
                    VolumeKeyTransportArbiter.KEY_VOLUME_UP
                } else {
                    VolumeKeyTransportArbiter.KEY_VOLUME_DOWN
                }
                if (VolumeKeyTransportController.arbiter.accepts(
                        VolumeKeyTransportArbiter.Channel.ROOT,
                        VolumeKeyTransportArbiter.KeyEvent(
                            if (command == VolumeKeyStateMachine.Command.ToggleExpand) expandCode else VolumeKeyTransportArbiter.KEY_VOLUME_DOWN,
                            VolumeKeyUserService.VALUE_PRESS,
                        ),
                    )
                ) IslandStateBus.command(
                    when (command) {
                        VolumeKeyStateMachine.Command.ToggleExpand -> IslandCommand.TriggerToggle(com.rvc.app.island.IslandTriggerSource.VOLUME_KEY)
                        VolumeKeyStateMachine.Command.ToggleBypass -> IslandCommand.ToggleBypass
                    },
                )
            },
            onState = { active, status ->
                RootInputStatus.publish(status)
                if (active) IslandStateBus.update { it.copy(statusText = status) }
                VolumeKeyTransportController.onRootState(this@RootInputService, active, status)
                if (!active) {
                    setEnabledPreference(false)
                    if (VolumeKeyTransportController.arbiter.state() != VolumeKeyTransportArbiter.State.PROBING_ROOT) stopSelf()
                }
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BackgroundServiceNotice.promote(this, "音量键控制已就绪")) {
            setEnabledPreference(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val enabled = intent?.getBooleanExtra(EXTRA_ENABLED, false) == true
        if (!enabled) {
            transport?.stop()
            setEnabledPreference(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        setEnabledPreference(true)
        if (transport?.start(true) != true) setEnabledPreference(false)
        return START_NOT_STICKY
    }

    private fun setEnabledPreference(enabled: Boolean) {
        getSharedPreferences(RootInputTransport.PREF_FILE, MODE_PRIVATE).edit()
            .putBoolean(RootInputTransport.PREF_ENABLED, enabled).apply()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        transport?.stop(); transport = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_ENABLED = "root_input_enabled"
        fun setEnabled(context: Context, enabled: Boolean): Boolean {
            val prefs = context.getSharedPreferences(RootInputTransport.PREF_FILE, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(RootInputTransport.PREF_ENABLED, enabled).apply()
            return runCatching {
                if (enabled) ContextCompat.startForegroundService(context, Intent(context, RootInputService::class.java).putExtra(EXTRA_ENABLED, true))
                else context.stopService(Intent(context, RootInputService::class.java))
                true
            }.getOrElse {
                prefs.edit().putBoolean(RootInputTransport.PREF_ENABLED, false).apply()
                false
            }
        }
    }
}
