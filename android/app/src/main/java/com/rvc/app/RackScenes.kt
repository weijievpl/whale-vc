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

/** 「场景搭配」里的顺序（纯 JVM）：最常用的四款排在前面。「去闷」已经是六套人声预设之一，这里不再摆一遍。 */
internal object RackScenes {
    private val first = listOf(EchidnaRackPresets.Id.M2F, EchidnaRackPresets.Id.F2M, EchidnaRackPresets.Id.ANCHOR, EchidnaRackPresets.Id.GAME_NOISE)

    val all: List<EchidnaRackPresets.Preset> =
        (first.map { id -> EchidnaRackPresets.all.first { it.id == id } } + EchidnaRackPresets.all).distinct().filter { it.id != EchidnaRackPresets.Id.CLEAR }

    /** 抽屉里分两段摆，点之前就看得出会动到哪里。有几款一直只写机架，不能跟着说成「整套换」。 */
    enum class Reach(val title: String) {
        WHOLE("音调、音色度和机架一起换"),
        RACK("只换机架，音调和音色度不动"),
    }

    fun of(reach: Reach): List<EchidnaRackPresets.Preset> = all.filter { reachOf(it) == reach }

    fun reachOf(preset: EchidnaRackPresets.Preset): Reach = when (RackGuidePolicy.applyFor(preset)) {
        RackGuidePolicy.Apply.RACK_AND_VOICE -> Reach.WHOLE
        RackGuidePolicy.Apply.RACK_ONLY -> Reach.RACK
    }

    /** 一行里的说明。整套换的里面也有不移调的，写明白。 */
    fun line(preset: EchidnaRackPresets.Preset): String =
        if (preset.voice?.let(RackGuidePolicy::keepsPitch) == true) "${preset.subtitle}；音调不动" else preset.subtitle

    /** 入口那一行：各有几套。 */
    fun entry(): String = "${of(Reach.WHOLE).size} 套整套换，另有 ${of(Reach.RACK).size} 套只换机架"
}

/** 「快速润色」那张卡的上下两栏，各自写明管到哪里（纯 JVM）。 */
internal enum class PolishPart(val title: String, val reach: String) {
    VOICE("仅润色声音", "不动音调和音色度"),
    SCENE("整套换场景", "同时改音调 / 音色度 / 机架"),
    ;

    companion object {
        const val TITLE = "快速润色"
    }
}
