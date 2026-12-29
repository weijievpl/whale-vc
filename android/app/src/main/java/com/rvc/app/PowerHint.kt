/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode

/** 往别的应用送声时，提一句把鲸变设为省电无限制（纯 JVM）。 */
internal object PowerHint {
    const val TEXT = "建议设为省电无限制，防止退后台被系统冻结断麦"
    const val ACTION = "去设置"

    /**
     * [exempt] = 系统说已经放行了，还没问到时为 null。首页只提到用户去过一次设置为止（[visited]），之后不再占地方；
     * 通道抽屉里（[inDrawer]）一直留着，直到系统放行。
     */
    fun show(mode: InjectMode, exempt: Boolean?, visited: Boolean, inDrawer: Boolean): Boolean =
        mode != InjectMode.NORMAL && exempt == false && (inDrawer || !visited)
}
