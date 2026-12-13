/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.hotkey

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus
import android.os.Handler
import android.os.Looper
import com.rvc.app.VolumeKeyServicePolicy

/** Key-only service: explicitly does not retrieve window content. */
class VolumeKeyService:AccessibilityService() {
    private val machine=VolumeKeyStateMachine()
    private val handler=Handler(Looper.getMainLooper())
    private var pendingLong:Runnable?=null
    override fun onServiceConnected() {
        serviceInfo=serviceInfo.apply {
            flags=flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
    }
    override fun onAccessibilityEvent(event:AccessibilityEvent?) = Unit
    override fun onInterrupt() {
        pendingLong?.let(handler::removeCallbacks); pendingLong=null
        machine.reset()
    }
    override fun onDestroy() {
        pendingLong?.let(handler::removeCallbacks); pendingLong=null
        machine.reset()
        super.onDestroy()
    }
    override fun onKeyEvent(event:KeyEvent):Boolean {
        if (!VolumeKeyTransportController.accessibilityMayHandle()) return false
        if (!VolumeKeyServicePolicy.shouldIntercept(event.keyCode, event.repeatCount)) return false
        val key=when(event.keyCode){ KeyEvent.KEYCODE_VOLUME_DOWN->VolumeKeyStateMachine.Key.VOLUME_DOWN; KeyEvent.KEYCODE_VOLUME_UP->VolumeKeyStateMachine.Key.VOLUME_UP; else->return false }
        val action=if(event.action==KeyEvent.ACTION_DOWN) VolumeKeyStateMachine.Action.DOWN else VolumeKeyStateMachine.Action.UP
        machine.setExpandKey(VolumeKeyTransportController.expandKey(this))
        val wasDown=machine.isDown()
        val result=machine.onEvent(key,action,event.eventTime)
        if(event.repeatCount==0 && machine.shouldScheduleLongPress(wasDown,key,action,result)) {
            pendingLong?.let(handler::removeCallbacks)
            pendingLong=Runnable { machine.onLongPress(android.os.SystemClock.uptimeMillis()).command?.let(::dispatch) }.also { handler.postDelayed(it,500) }
        }
        if(key==VolumeKeyStateMachine.Key.VOLUME_DOWN && action==VolumeKeyStateMachine.Action.UP && wasDown) {
            pendingLong?.let(handler::removeCallbacks); pendingLong=null
        }
        result.command?.let(::dispatch)
        return result.consume
    }
    private fun dispatch(command:VolumeKeyStateMachine.Command) { IslandStateBus.command(when(command){ VolumeKeyStateMachine.Command.ToggleExpand->IslandCommand.TriggerToggle(com.rvc.app.island.IslandTriggerSource.VOLUME_KEY); VolumeKeyStateMachine.Command.ToggleBypass->IslandCommand.ToggleBypass }) }
}
