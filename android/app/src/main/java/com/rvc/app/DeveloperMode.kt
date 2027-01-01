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
 * 设置页最后那一组「开发者选项」（纯 JVM）。分两件事：
 * - [shown]：这一组摆不摆出来。默认不摆，在「关于」里连点版本号才有，见 [VersionTaps]；记在手机里，由视图模型读写。
 * - [unlocked]：展开了没有。展开时，通道详情、延迟明细和体检结果也跟着显示原始读数，收起就一起收；不落盘，重启应用后是收起的。
 *
 * 没摆出来就不会是展开的：藏起来以后，别的页面不会还留着原始读数。
 */
object DeveloperMode {
    const val KEY_SHOWN = "developer_options_shown"

    private val _shown = MutableStateFlow(false)
    val shown: StateFlow<Boolean> = _shown.asStateFlow()

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    /** 只摆出来，是收着的。 */
    fun show() {
        _shown.value = true
    }

    /** 收回去。里面改过的开关不动。 */
    fun hide() {
        _unlocked.value = false
        _shown.value = false
    }

    fun toggle() {
        _unlocked.update { !it && _shown.value }
    }
}

/** 连点版本号点到第几下了（纯 JVM）。[at] 是上一下的时刻。 */
internal data class VersionTaps(val count: Int = 0, val at: Long = 0L) {
    /** 两下隔得太久就从头数。 */
    fun tap(now: Long): VersionTaps = VersionTaps(if (count > 0 && now - at in 0..GAP_MS) count + 1 else 1, now)

    val enough: Boolean get() = count >= NEEDED

    /** 版本号那个位置临时写什么；null = 照常写版本号。头两下不吭声，免得随手碰到也冒出字来。 */
    fun hint(shown: Boolean): String? = when {
        count < QUIET -> null
        shown -> "开发者选项已经开着了"
        enough -> null
        else -> "再点 ${NEEDED - count} 次开启开发者选项"
    }

    companion object {
        const val NEEDED = 7
        const val GAP_MS = 2_000L
        /** 从第几下开始提示。 */
        private const val QUIET = 3
    }
}
