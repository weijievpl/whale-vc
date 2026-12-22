/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 鲸变自己的界面此刻是不是占着整块屏幕（纯 JVM，可单测）。
 *
 * 按「亮着几个界面」计数，不只记真假：从别的应用里打开音色包时会同时有两个实例，切换时新的先亮、旧的后停，
 * 迟到的那次停止不能被当成离开。旋转屏幕重建界面的那一小段空档，也算还在应用里。
 */
internal data class ForegroundState(
    val visible: Int = 0,
    val recreating: Boolean = false,
    val smallWindow: Boolean = false,
) {
    /** 小窗 / 分屏时旁边就是别的应用，灵动岛仍有用处，不算「在鲸变里」。 */
    val inApp: Boolean get() = (visible > 0 || recreating) && !smallWindow

    fun started(smallWindow: Boolean): ForegroundState =
        ForegroundState(visible = visible + 1, recreating = false, smallWindow = smallWindow)

    fun stopped(changingConfigurations: Boolean): ForegroundState =
        copy(visible = (visible - 1).coerceAtLeast(0), recreating = changingConfigurations)

    fun windowed(smallWindow: Boolean): ForegroundState = copy(smallWindow = smallWindow)
}

/** 前后台的唯一信号源：只由 RvcComposeActivity 的生命周期回调写入（都在主线程）。 */
internal object AppForeground {
    private var state = ForegroundState()
    private val _inApp = MutableStateFlow(false)
    val inApp: StateFlow<Boolean> = _inApp.asStateFlow()

    fun onStart(smallWindow: Boolean) = moveTo(state.started(smallWindow))

    fun onStop(changingConfigurations: Boolean) = moveTo(state.stopped(changingConfigurations))

    fun onWindowModeChanged(smallWindow: Boolean) = moveTo(state.windowed(smallWindow))

    private fun moveTo(next: ForegroundState) {
        state = next
        _inApp.value = next.inApp
    }
}
