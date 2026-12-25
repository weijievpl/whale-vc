/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy

/**
 * 现在用的是哪一款预设：拿实时参数反查，手改任何一根滑杆就回到「自定义」（null），不会参数早改过了还亮着选中。
 * T-121：滑杆每走一格参数都在变，但只有答案变了才通知界面。
 */
internal fun activeRackPreset(live: () -> EchidnaRack.Params): State<EchidnaRackPresets.Preset?> =
    derivedStateOf(structuralEqualityPolicy()) {
        val params = live()
        EchidnaRackPresets.all.firstOrNull { EchidnaRackPresets.matches(it, params) }
    }

/**
 * T-119 机架页「场景预设」的分组（纯 JVM，可单测）：四款常用场景常驻，其余收在「全部」里。
 * 参数一律取自 [EchidnaRackPresets]，这里只决定摆放。
 */
internal object RackScenes {
    const val COLUMNS = 2

    val featured: List<EchidnaRackPresets.Preset> = listOf(
        EchidnaRackPresets.Id.M2F, EchidnaRackPresets.Id.F2M, EchidnaRackPresets.Id.ANCHOR, EchidnaRackPresets.Id.GAME_NOISE,
    ).map { id -> EchidnaRackPresets.all.first { it.id == id } }

    val others: List<EchidnaRackPresets.Preset> = EchidnaRackPresets.all - featured.toSet()

    /** 「全部」抽屉里的顺序：先是页面上那四款，再是其余的。 */
    val all: List<EchidnaRackPresets.Preset> = featured + others
}
