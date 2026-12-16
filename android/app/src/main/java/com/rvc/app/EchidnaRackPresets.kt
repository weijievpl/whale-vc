/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.pow

/**
 * WhaleVC 自研 DSP 机架预设；总线性增益估算上限为 2 倍。
 *
 * v0.9.0 文案诚实化（任务书 PR #77 §交付1.1）：
 *   `EchidnaRack` 是兼容 Kotlin 包装类名，底层为 WhaleVC 自研实现；机架只有门 / 5 段 EQ / 压缩 / 高通，**没有混响模块**。旧名「K 歌空间感」
 *   会让用户以为点了就有 KTV 混响，属于误导。现改名为「人声增亮」，副标题明确写出
 *   「空间感预设 · 无真实混响」——做到既不否认听感，也不承诺不存在的效果。
 */
object EchidnaRackPresets {
    enum class Id { BYPASS, GAME_NOISE, ANCHOR, SWEET_FEMALE, KARAOKE, NIGHT }

    /**
     * @param subtitle 一句人话副说明（UI 在预设行下方展示；为空表示不展示）。
     */
    data class Preset(
        val id: Id,
        val title: String,
        val params: EchidnaRack.Params,
        val maxLinearGain: Float,
        val subtitle: String = "",
    )

    val all:List<Preset> = listOf(
        Preset(Id.BYPASS,"直通",EchidnaRack.Params(highpassOn=false),1.00f,"全部模块旁路，原声直出"),
        Preset(Id.GAME_NOISE,"游戏抗噪",EchidnaRack.Params(gateOn=true,gateThresholdDb=-50f,gateReleaseMs=220f,eqOn=true,eqGains=listOf(-3f,0f,1f,1f,0f),compOn=true,compThresholdDb=-28f,compRatio=2.0f,compMakeupDb=1f),1.58f,"温和噪声门 + 轻压缩，降低键盘与环境声"),
        Preset(Id.ANCHOR,"播音磁性",EchidnaRack.Params(eqOn=true,eqGains=listOf(2f,1f,-1f,1f,1f),compOn=true,compThresholdDb=-22f,compRatio=3f,compMakeupDb=1f),2.00f,"低频与中频提亮 + 压缩，适合播报"),
        Preset(Id.SWEET_FEMALE,"清甜女声",EchidnaRack.Params(eqOn=true,eqGains=listOf(-1f,0f,1f,1.5f,1.5f),compOn=true,compRatio=2.5f,compMakeupDb=1f),1.78f,"高频提亮 + 轻压缩，齿音偏亮"),
        Preset(Id.KARAOKE,"人声增亮",EchidnaRack.Params(eqOn=true,eqGains=listOf(1f,0f,-1f,1f,1f),compOn=true,compRatio=2f,compMakeupDb=2f),2.00f,"空间感预设 · 无真实混响（只做 EQ 与压缩）"),
        Preset(Id.NIGHT,"深夜轻声",EchidnaRack.Params(gateOn=true,gateThresholdDb=-55f,gateReleaseMs=300f,compOn=true,compThresholdDb=-34f,compRatio=2.5f,compMakeupDb=2f),2.00f,"轻压缩 + 慢释放，降低小音量动态起伏"),
    )

    fun validate(preset:Preset):Boolean {
        val q=preset.params
        val positiveEqDb=if(q.eqOn) q.eqGains.sumOf{it.coerceAtLeast(0f).toDouble()}.toFloat() else 0f
        val maxEq=(positiveEqDb).coerceAtLeast(0f)
        val maxEqLinear = 10f.pow(maxEq/20f)
        val compressorLinear = if(q.compOn) 10f.pow((q.compMakeupDb.coerceAtLeast(0f))/20f) else 1f
        val estimated=maxEqLinear*compressorLinear
        return q.eqGains.size==5 && q.eqGains.all{it.isFinite()&&it in -12f..12f} &&
            q.compMakeupDb.isFinite() && estimated<=minOf(2f,preset.maxLinearGain) && preset.maxLinearGain<=2f &&
            q.gateThresholdDb.isFinite() && q.compRatio.isFinite() && q.compRatio>=1f
    }

    fun safeParams(preset:Preset):EchidnaRack.Params = if(validate(preset)) preset.params else EchidnaRack.Params()

    /**
     * 实时参数是否等于某个预设。
     *
     * 只比 UI 真正写入的字段：`RvcViewModel` 对 `gateReleaseMs` 既没有 StateFlow 也没有
     * setter，界面无法读回它，所以它不参与比对（否则永远匹配不上）。
     * 其余 10 个字段全部由预设点击回调写入，因此该判定与"用户看到的状态"严格一致。
     */
    fun matches(preset:Preset, live:EchidnaRack.Params):Boolean {
        val p=preset.params
        return live.gateOn==p.gateOn &&
            live.gateThresholdDb==p.gateThresholdDb &&
            live.eqOn==p.eqOn &&
            live.eqGains==p.eqGains &&
            live.compOn==p.compOn &&
            live.compThresholdDb==p.compThresholdDb &&
            live.compRatio==p.compRatio &&
            live.compMakeupDb==p.compMakeupDb &&
            live.highpassOn==p.highpassOn &&
            live.highpassHz==p.highpassHz &&
            live.deesserOn==p.deesserOn
    }

    /** 当前实时参数命中的内置预设；自定义参数返回 null（UI 据此熄灭全部选中态）。 */
    fun activeId(live:EchidnaRack.Params):Id? = all.firstOrNull { matches(it, live) }?.id
}
