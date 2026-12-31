/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

/** 现在听起来是谁。 */
internal enum class Speaker { WATCHING, OWNER, OTHER }

/**
 * T-220：一窗一窗的相似度怎么变成「压不压」（纯 JVM）。两条线：过了上线才认本人，掉到下线以下、连着两次才算旁人，
 * 中间那一带保持原样。拿不准就放行——宁可漏过旁人，不吞掉本人。
 */
internal class OwnerJudge(private val centre: Float) {
    var speaker = Speaker.WATCHING
        private set
    /** 最近一次拿得准的判断，是听到哪个样本为止得出的。 */
    var sureAt = 0L
        private set
    private var smooth = Float.NaN
    private var lows = 0
    private var middle = centre

    /** 过了这条线才认本人。 */
    val high: Float get() = middle + HALF_GAP
    /** 低于这条线才可能是旁人。 */
    val low: Float get() = middle - HALF_GAP

    /** 滑杆 0（更保留我）到 100（更压旁人）：两条线一起移，间隔不变。动过就从头数。 */
    fun lean(sensitivity: Int) {
        val next = (centre + PER_NOTCH * (sensitivity.coerceIn(0, 100) - 50)).coerceIn(-0.9f, 0.9f)
        if (next == middle) return
        middle = next
        lows = 0
    }

    /**
     * 又听完一窗，听到 [end] 为止，和本人的相似度是 [similarity]。
     * [fresh] = 这句话开口以后已经说得够久；不够时窗里多半还是上一句，低分不算数，高分照认。
     */
    fun heard(similarity: Float, end: Long, fresh: Boolean = true) {
        if (!similarity.isFinite()) return unsure(end)
        expire(end)
        val x = similarity.coerceIn(-1f, 1f)
        val q = if (smooth.isNaN()) x else NEW_SHARE * x + (1f - NEW_SHARE) * smooth
        smooth = q
        val lowNow = q <= low && x <= low && fresh
        when (speaker) {
            Speaker.OTHER -> if (x >= high && q >= middle) turn(Speaker.OWNER, end) else if (lowNow) sureAt = end
            else -> when {
                q >= high -> turn(Speaker.OWNER, end)
                lowNow -> if (++lows >= LOWS) turn(Speaker.OTHER, end)
                else -> lows = 0
            }
        }
    }

    /** 这一窗没法判断（没怎么说话、太吵、破音、算不出来）：低分从头数，已经得出的结论也不续期。 */
    fun unsure(end: Long) {
        lows = 0
        expire(end)
    }

    /** 停了一会儿又有人开口：正压着旁人的话先放开，重新听。 */
    fun newSentence() {
        if (speaker == Speaker.OTHER) watch()
    }

    /** 录音断过：前面听到的都不算数。 */
    fun broke() = watch()

    private fun turn(to: Speaker, end: Long) {
        speaker = to
        sureAt = end
        lows = 0
    }

    private fun expire(end: Long) {
        if (speaker != Speaker.WATCHING && end - sureAt > KEEP_SAMPLES) watch()
    }

    private fun watch() {
        speaker = Speaker.WATCHING
        smooth = Float.NaN
        lows = 0
    }

    companion object {
        /** 1.2 秒没有拿得准的新判断，旧的就作废。 */
        const val KEEP_SAMPLES = 57_600L
        private const val HALF_GAP = 0.06f
        private const val PER_NOTCH = 0.0016f
        private const val NEW_SHARE = 0.7f
        private const val LOWS = 2
    }
}
