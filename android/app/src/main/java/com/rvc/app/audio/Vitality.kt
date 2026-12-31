/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/** T-217「免夹嗓 · 语调活力」：强度 0–100 对应把起伏放大几倍。只放大本来就有的起伏，平着说还是平的。 */
object VitalityCurve {
    const val FULL = 100
    private val strengths = intArrayOf(0, 50, 80, FULL)
    private val gains = floatArrayOf(1.00f, 1.25f, 1.45f, 1.60f)

    fun gain(strength: Int): Float {
        val s = strength.coerceIn(0, FULL)
        var i = 1
        while (s > strengths[i]) i++
        return gains[i - 1] + (gains[i] - gains[i - 1]) * (s - strengths[i - 1]) / (strengths[i] - strengths[i - 1])
    }
}

/**
 * T-217：一个音色此刻的活力怎么算（不可变，控制线程算好，特征线程每块读一次引用）。单位都是半音，`12·log₂(Hz)`。
 *
 * 以说话人自己的音高中位为中心，偏离多少就放大 [gain] 倍，然后只收一次软膝：中间一大段是直线，
 * 靠近边界才柔和地弯下来，渐近边界、永不越过。放大之后就是最终的移调后音高，C2 的压缩系数不再乘上去。
 * 这里定的是该到哪里；音高猛跳时怎么走过去由 VitalityShaper 管，那一两帧可以比边界多出不到半个半音。
 */
class VitalityPlan private constructor(
    val gain: Float,
    val shift: Float,
    /** 说话人的中心，移调前与移调后。 */
    private val center: Double,
    private val landed: Double,
    private val low: Double,
    private val high: Double,
    private val knee: Double,
) {
    /** 移调前的 [hz] 放大之后落在哪里，还没收。 */
    fun stretch(hz: Float): Double = landed + gain * (semitones(hz) - center)

    fun fold(at: Double): Double = when {
        at < low + knee -> low + knee + knee * tanh((at - low - knee) / knee)
        at > high - knee -> high - knee + knee * tanh((at - high + knee) / knee)
        else -> at
    }

    enum class Verdict {
        OFF,

        /** 不知道说话人平时多高。 */
        NO_PROFILE,

        /** 移调之后离角色太远，放大只会撞在边上。 */
        MISALIGNED,
        READY,
    }

    companion object {
        /** 连续音高能去的地方；生成器的 255 格音高也只到这里。 */
        const val FLOOR_HZ = 50f
        const val CEILING_HZ = 1_100f

        /** 角色中心差过这么多，就只认角色自己的音域。 */
        const val NEAR_ST = 2.0
        private const val HALF_WIDTH_ST = 7f
        private const val KNEE_ST = 2f

        fun semitones(hz: Float): Double = 12.0 * log2(hz.toDouble())

        fun check(strength: Int, shift: Float, speakerHz: Float?, range: PitchRangeMapper.Config?): Verdict = when {
            strength <= 0 -> Verdict.OFF
            speakerHz == null || speakerHz !in 50f..1_000f -> Verdict.NO_PROFILE
            of(strength, shift, speakerHz, range) == null -> Verdict.MISALIGNED
            else -> Verdict.READY
        }

        /** 算不了（没开、没有声纹、没对准）返回 null，照原来的走，绝不替用户改移调。 */
        fun of(strength: Int, shift: Float, speakerHz: Float?, range: PitchRangeMapper.Config?): VitalityPlan? {
            if (strength <= 0 || !shift.isFinite() || speakerHz == null || speakerHz !in 50f..1_000f) return null
            val zone = range?.takeIf { it.isValid() }
            val half = zone?.comfortHalfSt ?: HALF_WIDTH_ST
            val knee = (zone?.kneeSt ?: KNEE_ST).toDouble()
            val center = semitones(speakerHz)
            val landed = center + shift
            val role = zone?.let { semitones(it.roleCenterHz) } ?: landed
            val far = abs(role - landed) > NEAR_ST
            val low = max(semitones(FLOOR_HZ), (if (far) role else min(role, landed)) - half)
            val high = min(semitones(CEILING_HZ), (if (far) role else max(role, landed)) + half)
            if (high - low <= 2 * knee || landed !in low + knee..high - knee) return null
            return VitalityPlan(VitalityCurve.gain(strength), shift, center, landed, low, high, knee)
        }
    }
}
