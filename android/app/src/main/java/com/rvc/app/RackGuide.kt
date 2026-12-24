/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 机架页「场景预设」卡（纯 JVM，可单测）：点一个预设一步到位。
 *
 * - 纯机架预设（直通 / 游戏抗噪 / 深夜轻声）只写机架参数；
 * - 场景预设（带 [EchidnaRackPresets.VoiceHint]）同时写推荐的检索 / 保护 / 包络与移调。移调优先用个人声纹算出的值
 *   （对准当前模型的音高中心），并夹在场景的移调范围里保证方向正确；没声纹时用范围中点。
 *   「不移调」的场景（降电音 / 播音）保留用户当前移调，不把男变女的 +12 冲回 0。
 * 点按是用户的显式操作，套用后用一句话说明「为什么这么调」；之后手动拖任何滑块都以用户为准。
 * 声纹引导只在从未建立声纹时显示一条，已有声纹即隐藏。
 */
object RackGuidePolicy {
    enum class Apply { RACK_ONLY, RACK_AND_VOICE }

    const val GUIDE_TEXT = "先建 5 秒个人声纹，自动算好移调参数 →"
    const val TUNE_TEXT = "挑不准？念 3 秒，按你的声音和房间配一套 →"
    const val CUSTOM_BADGE = "自定义"
    /** 当前模型没有参考音高时录音机按女声中心 210Hz 出方案（与声纹卡默认一致）。 */
    const val DEFAULT_TARGET_HZ = 210

    fun applyFor(preset: EchidnaRackPresets.Preset): Apply = if (preset.voice != null) Apply.RACK_AND_VOICE else Apply.RACK_ONLY

    /** 卡片右上角胶囊：当前生效预设名；手改任一参数后回到「自定义」。 */
    fun badge(active: EchidnaRackPresets.Preset?): String = active?.title ?: CUSTOM_BADGE

    fun showsVoiceprintGuide(hasVoiceprint: Boolean): Boolean = !hasVoiceprint

    /** 「不移调」场景：保留用户当前移调。 */
    fun keepsPitch(hint: EchidnaRackPresets.VoiceHint): Boolean = hint.pitchMin == 0 && hint.pitchMax == 0

    /** 【声学 C1】用户音高中位对准目标音高所需的半音数（四舍五入，±24 内）。 */
    fun pitchToward(userF0: Float, targetF0: Float): Int? {
        if (userF0 <= 0f || targetF0 <= 0f) return null
        return Math.round(12f * (kotlin.math.ln(targetF0 / userF0) / kotlin.math.ln(2f))).coerceIn(-24, 24)
    }

    /**
     * 审查 E02：场景移调采用哪一份声纹。
     * - 本次 3 秒校准是对着「校准时的当前模型」算的：仍是同一模型时直接用它的首选方案；
     * - 换了模型：用校准得到的音高中位对准**当前**模型的参考音高重算，不沿用旧模型的半音数；
     *   当前模型没有参考音高时才退回首选方案；
     * - 本次没校准：用保存的声纹档案对准当前模型；都没有则 null（由 [pitchFor] 取场景中点）。
     */
    fun calibratedPitch(
        planPitch: Int?,
        calibrationMedianHz: Float?,
        calibratedForCurrentRole: Boolean,
        profileMedianHz: Float?,
        roleRefHz: Float?,
    ): Int? {
        if (calibrationMedianHz != null && calibrationMedianHz > 0f) {
            if (calibratedForCurrentRole && planPitch != null) return planPitch
            if (roleRefHz != null) pitchToward(calibrationMedianHz, roleRefHz)?.let { return it }
            return planPitch
        }
        if (profileMedianHz != null && roleRefHz != null) return pitchToward(profileMedianHz, roleRefHz)
        return null
    }

    /** 校准给出的移调（null = 没校准）夹进场景范围；没校准时取范围中点。 */
    fun pitchFor(hint: EchidnaRackPresets.VoiceHint, calibratedPitch: Int?): Int =
        calibratedPitch?.coerceIn(hint.pitchMin, hint.pitchMax) ?: Math.round((hint.pitchMin + hint.pitchMax) / 2f)

    /** 套用后的一句话说明。 */
    fun explain(scene: EchidnaRackPresets.Preset, pitch: Int, calibratedPitch: Int?, medianF0: Float?): String {
        val signed = if (pitch > 0) "+$pitch" else "$pitch"
        val why = when {
            calibratedPitch == null -> "还没录声纹，按常见值移调 $signed 半音；先录 5 秒会更准"
            calibratedPitch == pitch -> "按你的声纹（音高中位 ${medianF0?.let { "%.0f".format(java.util.Locale.US, it) } ?: "—"}Hz）对准模型，移调 $signed 半音"
            else -> "你的声纹算出 ${if (calibratedPitch > 0) "+$calibratedPitch" else "$calibratedPitch"} 半音，已收进本场景的常见范围 $signed 半音"
        }
        return "已套用「${scene.title}」：$why；检索 / 保护 / 包络用场景推荐值，之后手动调整以你为准"
    }

    /** T-133：当前模型没有音高时，场景只套机架和其余参数。 */
    fun explainPitchless(scene: EchidnaRackPresets.Preset): String =
        "已套用「${scene.title}」：当前模型没有音高，不能移调；其余参数用场景推荐值，之后手动调整以你为准"

    /** 「不移调」场景套用后的说明。 */
    fun explainKeptPitch(scene: EchidnaRackPresets.Preset): String =
        "已套用「${scene.title}」：移调保持不变；检索 / 保护 / 包络用场景推荐值，之后手动调整以你为准"
}
