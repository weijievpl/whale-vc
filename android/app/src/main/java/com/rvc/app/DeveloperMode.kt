/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 「开发者选项」展开了没有（纯 JVM）。设置页最后那一组的折叠状态就是它：
 * 展开时，通道详情、延迟明细和体检结果也跟着显示原始读数，收起就一起收。不落盘，重启应用后是收起的。
 */
object DeveloperMode {
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    fun toggle() {
        _unlocked.update { !it }
    }
}
