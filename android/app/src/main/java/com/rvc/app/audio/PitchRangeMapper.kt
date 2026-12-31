/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.tanh

/**
 * 【声学 C2】对数域音域软映射（纯 JVM，可单测；特征线程逐帧原地处理，零分配）。
 *
 * 大跨度变声只靠硬拉 pitch 时，用户自己的音高起伏原样搬过去：说话人音域比角色宽就容易冲出角色常用音域
 * （发尖 / 破音 / 电音），窄了又显得平。这里在半音域里做两件事（只对角色模型、有个人声纹与角色参考音高时生效）：
 * 1. 以用户音高中位为中心，按「角色常用跨度 / 用户跨度」压缩或放宽起伏，系数夹在 [MIN_K]..[MAX_K]；
 * 2. 移调后若超出舒适区（角色中心与用户移调后中心两者外扩 [Config.comfortHalfSt] 半音），在 [Config.kneeSt] 宽的
 *    软拐点里柔和收回，永不越界。舒适区同时包住用户移调后的中心：用户刻意不移调时不会被压成一条直线。
 *
 * 移调仍由用户 / 自动移调决定（f0ToPitch 里乘 2^(shift/12)），本映射在移调前的域里工作，两者叠加口径一致。
 */
object PitchRangeMapper {
    const val MIN_K = 0.7f
    const val MAX_K = 1.3f

    data class Config(
        val userP10: Float,
        val userP50: Float,
        val userP90: Float,
        val roleCenterHz: Float,
        /** 角色常用说话跨度（p10–p90，半音）。角色档案只有中位音高时按常见说话跨度 10 半音估计。 */
        val roleSpanSt: Float = 10f,
        val comfortHalfSt: Float = 7f,
        val kneeSt: Float = 2f,
    ) {
        val userSpanSt: Float get() = 12f * log2(userP90 / userP10)
        /** 起伏压缩 / 放宽系数。 */
        val k: Float get() = if (userSpanSt <= 0.5f) 1f else (roleSpanSt / userSpanSt).coerceIn(MIN_K, MAX_K)
        fun isValid(): Boolean =
            userP10 in 50f..1000f && userP50 in 50f..1000f && userP90 in 50f..1000f && userP10 <= userP50 &&
                userP50 <= userP90 && roleCenterHz in 50f..1000f && comfortHalfSt > kneeSt && kneeSt > 0f
    }

    private fun st(hz: Float) = 12f * log2(hz)
    private fun hz(st: Float) = 2f.pow(st / 12f)

    /** 单个浊音帧的映射（Hz → Hz，移调前的域）。 */
    fun mapHz(f: Float, c: Config, pitchShiftSt: Float): Float {
        val cu = st(c.userP50)
        val y = cu + (st(f) - cu) * c.k
        val shifted = y + pitchShiftSt
        val centerShifted = cu + pitchShiftSt
        val cr = st(c.roleCenterHz)
        val hi = maxOf(cr, centerShifted) + c.comfortHalfSt
        val lo = minOf(cr, centerShifted) - c.comfortHalfSt
        val w = c.kneeSt
        val hiSoft = hi - w
        val loSoft = lo + w
        val limited = when {
            shifted > hiSoft -> hiSoft + w * tanh((shifted - hiSoft) / w)
            shifted < loSoft -> loSoft - w * tanh((loSoft - shifted) / w)
            else -> shifted
        }
        return hz(limited - pitchShiftSt)
    }

    /** 原地映射前 [frames] 帧（清音帧 0 不动）。返回被软拐点收拢的帧数。 */
    fun apply(f0: FloatArray, frames: Int, c: Config, pitchShiftSt: Float): Int {
        if (!c.isValid() || !pitchShiftSt.isFinite()) return 0
        var knee = 0
        val n = minOf(frames, f0.size)
        val cu = st(c.userP50)
        val cr = st(c.roleCenterHz)
        val hiSoft = maxOf(cr, cu + pitchShiftSt) + c.comfortHalfSt - c.kneeSt
        val loSoft = minOf(cr, cu + pitchShiftSt) - c.comfortHalfSt + c.kneeSt
        for (i in 0 until n) {
            val f = f0[i]
            if (!(f > 0f) || !f.isFinite()) continue
            val mapped = mapHz(f, c, pitchShiftSt)
            val shifted = cu + (st(f) - cu) * c.k + pitchShiftSt
            if (shifted > hiSoft || shifted < loSoft) knee++
            if (abs(mapped - f) > 1e-4f) f0[i] = mapped
        }
        return knee
    }
}

/**
 * 【声学 C2】某个角色的音域快照（不可变）：映射配置、参考音高、声纹修订一起冻结，并标明属于哪个角色。
 * [config] 为 null = 不映射。[rev] 只增不减，迟到的旧快照不会覆盖新的。
 */
data class RoleRange(
    val roleKey: String,
    val config: PitchRangeMapper.Config? = null,
    val roleRefHz: Float? = null,
    val profileRev: String? = null,
    val rev: Long = 0L,
    /** T-217：说话人自己的音高中位（声纹里的）；null = 没有声纹。 */
    val speakerHz: Float? = null,
    /** T-219：参考音高是给哪个模型定的；null = 说不清。 */
    val modelDigest: String? = null,
) {
    /** 是不是给这个模型的。两边有一边说不清就不拦。 */
    fun fits(weights: Set<String>): Boolean = modelDigest == null || weights.isEmpty() || modelDigest in weights
}

/**
 * 【声学 C2】界面当前选中角色的音域快照（ViewModel 发布）。只有角色模型 + 已建立个人声纹 + 模型有参考音高时才有映射配置。
 * T-116 P2-A1：引擎不再每块读这里——冷启动、热切换、离线各取一次本角色的快照，之后只认随生成器生效的那一份，
 * 因此切角色的加载期间旧角色读不到新角色的音域。
 */
object PitchRangeSession {
    @Volatile private var latest: RoleRange? = null
    private var serial = 0L
    @Volatile var kneeFrames: Long = 0L
        private set

    fun keyOf(roleDir: java.io.File): String = roleDir.absoluteFile.path

    /** 发布 [roleDir] 的新快照；没有选中角色时清空并返回 null。 */
    @Synchronized
    fun publish(
        roleDir: java.io.File?, config: PitchRangeMapper.Config?, roleRefHz: Float?, profileRev: String?, speakerHz: Float? = null, modelDigest: String? = null,
    ): RoleRange? {
        latest = roleDir?.let { RoleRange(keyOf(it), config, roleRefHz, profileRev, ++serial, speakerHz, modelDigest) }
        return latest
    }

    /** 只取属于 [roleDir] 的快照；界面已经选了别的角色时返回 null。 */
    fun forRole(roleDir: java.io.File): RoleRange? = latest?.takeIf { it.roleKey == keyOf(roleDir) }

    internal fun addKnee(n: Int) {
        if (n > 0) kneeFrames += n
    }

    /** @param active 当前生效角色的映射配置（来自引擎的生效快照） */
    fun summary(enabled: Boolean, active: PitchRangeMapper.Config?): String {
        if (!enabled) return "关（对照）"
        val c = active ?: return "开（未生效：需角色模型 + 个人声纹 + 模型参考音高）"
        return "开（中心 ${String.format(java.util.Locale.US, "%.0f", c.roleCenterHz)}Hz · 起伏系数 " +
            "${String.format(java.util.Locale.US, "%.2f", c.k)} · 收拢 $kneeFrames 帧）"
    }
}
