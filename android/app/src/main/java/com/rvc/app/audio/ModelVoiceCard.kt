/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 【声学 C2】模型声学名片（纯 JVM，可单测）。按模型库标签区分两类模型的默认推理参数：
 *
 * - 角色模型（标签「角色」）——高还原：检索比例较高（0.50）贴近角色音色，protect 0.33，
 *   并锁角色舒适区（音域软映射把喊叫 / 大笑收进角色常用音域）；
 * - 全音域模型（标签「全音域」）——高自然替身：克制检索（0.20）、宽动态（包络 0.30，最跟随说话人的轻重）、
 *   强保护（protect 0.25：数值越小保护越强，更完整地保留说话人自己的清辅音与气声）；不锁舒适区；
 * - 其余模型：检索 0.30 / protect 0.33 / 包络 0.40。
 *
 * 包络（rms_mix）口径与 RVC 一致：1 = 完全保留模型自己的包络（说话人的轻重一点不参与），0 = 完全跟随说话人。
 * 旧默认 1.00 让变声后的响度起伏与说话人脱节；RVC 实时版默认 0、WebUI 默认 0.25，这里统一落在 0.30–0.40。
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
        Kind.ROLE -> Defaults(indexRate = 0.50f, protect = 0.33f, rmsMix = 0.40f, lockComfortZone = true)
        Kind.FULL_RANGE -> Defaults(indexRate = 0.20f, protect = 0.25f, rmsMix = 0.30f, lockComfortZone = false)
        Kind.GENERIC -> Defaults(indexRate = 0.30f, protect = 0.33f, rmsMix = 0.40f, lockComfortZone = false)
    }

    /** 跨性别大移调的门槛（半音）：|移调| 达到它就按 [CROSS_GENDER] 的甜点给检索 / 保护 / 包络。 */
    const val CROSS_GENDER_SHIFT = 8

    /** 男低音转女声（98Hz → 210Hz 约 +13 半音）一类大移调的参数甜点：检索 0.50 · 保护 0.40 · 包络 0.30。 */
    val CROSS_GENDER = Defaults(indexRate = 0.50f, protect = 0.40f, rmsMix = 0.30f, lockComfortZone = true)

    /** 移调 [pitch] 半音时的起点：大移调用跨性别甜点（全音域模型保留它更强的保护），其余用名片默认值。 */
    fun defaultsAt(kind: Kind, pitch: Int?): Defaults {
        val card = defaults(kind)
        if (pitch == null || abs(pitch) < CROSS_GENDER_SHIFT) return card
        return if (kind == Kind.FULL_RANGE) CROSS_GENDER.copy(protect = card.protect) else CROSS_GENDER
    }

    /** 用户音高中位对准模型参考音高的移调（四舍五入，±24 内）；任一未知返回 null。 */
    fun autoPitch(profile: VoiceProfile?, roleRefF0: Float?): Int? = pitchTo(profile?.f0P50, roleRefF0)

    /** 同一把尺子，说话人的音高不来自声纹、直接给赫兹。 */
    fun pitchTo(userHz: Float?, roleRefF0: Float?): Int? {
        val user = userHz?.takeIf { it > 0f } ?: return null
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
            else -> "；当前模型还没有参考音，导入参考音后可自动移调"
        }
        return "${kind.label}：$params$pitch"
    }

    private fun fmt(v: Float) = String.format(java.util.Locale.US, "%.2f", v)
    private fun hz(v: Float?) = v?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "—"
}
