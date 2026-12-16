/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程内的「开发者选项已解锁」开关（纯 JVM；去 AI 味 V2）。
 * 设置页连点「版本」解锁后置位，虚拟麦通道详情据此决定是否展示 AudioPolicy、采集源路数等运维信息。
 * 不落盘：与设置页一致，重启应用后重新隐藏。
 */
object DeveloperMode {
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    fun unlock() {
        _unlocked.value = true
    }
}
