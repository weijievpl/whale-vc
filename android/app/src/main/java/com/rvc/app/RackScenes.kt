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
 * T-119 机架页「场景预设」的分组（纯 JVM，可单测）：四款常用场景配插画常驻，其余收在「全部」里。
 * 参数一律取自 [EchidnaRackPresets]，这里只决定摆放。
 */
internal object RackScenes {
    const val COLUMNS = 2

    private val artwork = listOf(
        EchidnaRackPresets.Id.M2F to AstraArt.Note,
        EchidnaRackPresets.Id.F2M to AstraArt.Planet,
        EchidnaRackPresets.Id.ANCHOR to AstraArt.Mic,
        EchidnaRackPresets.Id.GAME_NOISE to AstraArt.Game,
    )

    val featured: List<Pair<EchidnaRackPresets.Preset, AstraArt>> =
        artwork.map { (id, art) -> EchidnaRackPresets.all.first { it.id == id } to art }

    val others: List<EchidnaRackPresets.Preset> =
        EchidnaRackPresets.all.filter { preset -> artwork.none { it.first == preset.id } }

    /** 「全部」抽屉里的顺序：先是页面上那四款，再是其余的。 */
    val all: List<EchidnaRackPresets.Preset> = featured.map { it.first } + others
}
