/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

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

    /** 卡片下面那一行：现在用的是哪一款、它做了什么。手改过参数就是「自定义」。 */
    fun currentLine(active: EchidnaRackPresets.Preset?): String =
        "当前 · " + RackGuidePolicy.badge(active) + active?.subtitle.orEmpty().let { if (it.isBlank()) "" else "\n$it" }
}
