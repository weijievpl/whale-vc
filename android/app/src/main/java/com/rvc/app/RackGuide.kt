/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 【声学 B4】机架页三步上手（纯 JVM，可单测）：① 录 3 秒建立声纹 → ② 选目标场景 → ③ 一键套用。
 *
 * 一键套用 = 场景预设的机架参数 + 推荐的检索 / 保护 / 包络 + 移调。移调优先用 3 秒校准按个人声纹算出的值
 * （对准当前模型的音高中心），并夹在场景的移调范围里保证方向正确；没校准时用范围中点，并提示先录 3 秒更准。
 * 这是用户点按钮触发的显式操作，套用后用一句话说明「为什么这么调」；之后手动拖任何滑块都以用户为准。
 */
object RackGuidePolicy {
    enum class Step { RECORD, PICK_SCENE, APPLY, DONE }

    fun currentStep(calibrated: Boolean, scene: EchidnaRackPresets.Id?, applied: Boolean): Step = when {
        applied -> Step.DONE
        !calibrated -> Step.RECORD
        scene == null -> Step.PICK_SCENE
        else -> Step.APPLY
    }

    /** 【声学 C1】用户音高中位对准目标音高所需的半音数（四舍五入，±24 内）。 */
    fun pitchToward(userF0: Float, targetF0: Float): Int? {
        if (userF0 <= 0f || targetF0 <= 0f) return null
        return Math.round(12f * (kotlin.math.ln(targetF0 / userF0) / kotlin.math.ln(2f))).coerceIn(-24, 24)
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

    fun stepLabel(step: Step): String = when (step) {
        Step.RECORD -> "第 1 步：在下方「声纹标定」对着麦克风念 5 秒"
        Step.PICK_SCENE -> "第 2 步：选一个想要的效果"
        Step.APPLY -> "第 3 步：点「一键套用」"
        Step.DONE -> "已完成，可在下方逐项微调"
    }
}
