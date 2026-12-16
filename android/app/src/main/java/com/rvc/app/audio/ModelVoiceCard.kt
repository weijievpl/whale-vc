/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 【声学 C2】模型声学名片（纯 JVM，可单测）。按模型库标签区分两类模型的默认推理参数：
 *
 * - 角色模型（标签「角色」）——高还原：检索比例较高（0.40）贴近角色音色，protect 0.33，
 *   并锁角色舒适区（音域软映射把喊叫 / 大笑收进角色常用音域）；
 * - 全音域模型（标签「全音域」）——高自然替身：克制检索（0.20）、宽动态（包络 0.75，跟随一部分说话人的轻重）、
 *   高 protect（0.45，数值接近 0.5：全音域模型自己就能把清辅音唱自然，少混原特征）；不锁舒适区；
 * - 其余模型：保持通用默认值（检索 0.30 / protect 0.33 / 包络 1.00）。
 *
 * 这些只是「第一次选用该模型、还没有手动记录」时的默认值；用户拖动任何滑块后都以手动值为准，绝不静默覆盖。
 */
object ModelVoiceCard {
    enum class Kind(val label: String) {
        ROLE("角色模型 · 高还原"),
        FULL_RANGE("全音域模型 · 高自然替身"),
        GENERIC("通用模型"),
    }

    data class Defaults(
        val indexRate: Float,
        val protect: Float,
        val rmsMix: Float,
        /** 是否锁角色舒适区（音域软映射）。 */
        val lockComfortZone: Boolean,
    )

    const val FULL_RANGE_TAG = "全音域"
    const val ROLE_TAG = "角色"

    /** 同时有两个标签时按「全音域」处理（覆盖范围是更强的能力声明）。 */
    fun kindOf(tags: Set<String>): Kind = when {
        FULL_RANGE_TAG in tags -> Kind.FULL_RANGE
        ROLE_TAG in tags -> Kind.ROLE
        else -> Kind.GENERIC
    }

    fun defaults(kind: Kind): Defaults = when (kind) {
        Kind.ROLE -> Defaults(indexRate = 0.40f, protect = 0.33f, rmsMix = 1.00f, lockComfortZone = true)
        Kind.FULL_RANGE -> Defaults(indexRate = 0.20f, protect = 0.45f, rmsMix = 0.75f, lockComfortZone = false)
        Kind.GENERIC -> Defaults(indexRate = 0.30f, protect = 0.33f, rmsMix = 1.00f, lockComfortZone = false)
    }

    /** 用户音高中位对准模型参考音高的移调（四舍五入，±24 内）；任一未知返回 null。 */
    fun autoPitch(profile: VoiceProfile?, roleRefF0: Float?): Int? {
        val user = profile?.f0P50 ?: return null
        val target = roleRefF0?.takeIf { it in 50f..1000f } ?: return null
        return (12f * ln(target / user) / ln(2f)).roundToInt().coerceIn(-24, 24)
    }

    /** 校准卡上的一行名片。 */
    fun describe(kind: Kind, roleRefF0: Float?, profile: VoiceProfile?): String {
        val d = defaults(kind)
        val params = "检索 ${fmt(d.indexRate)} · 保护 ${fmt(d.protect)} · 包络 ${fmt(d.rmsMix)}" +
            if (d.lockComfortZone) " · 锁舒适区" else ""
        val pitch = autoPitch(profile, roleRefF0)?.let { p ->
            val signed = if (p > 0) "+$p" else "$p"
            "；按你的声纹建议移调 $signed 半音（你 ${hz(profile?.f0P50)}Hz → 模型 ${hz(roleRefF0)}Hz）"
        } ?: when {
            profile == null -> "；建立声纹后可自动移调"
            else -> "；模型没有参考音高，提取参考音频后可自动移调"
        }
        return "${kind.label}：$params$pitch"
    }

    private fun fmt(v: Float) = String.format(java.util.Locale.US, "%.2f", v)
    private fun hz(v: Float?) = v?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "—"
}
