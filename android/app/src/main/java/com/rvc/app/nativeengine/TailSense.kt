/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * T-236：这一帧是不是一句话正在收尾（纯 JVM，特征线程单写者，零分配，不多等一帧）。
 *
 * 实时的时候听不到后面，只能看这句话是不是在轻下去：比这句话里响的地方低了 [FROM_DB] 以上、还在往下掉、
 * 窗口里看得到的后面几帧也没有再响起来，才慢慢给到满。句子中间的字轻一点、忽然收住的字都不算。
 * 只有要播出的帧推进状态，后面几帧临时算一遍，下一块重新算。
 */
internal class TailSense(frames: Int = NativeRvcEngine.T) {
    /** 逐帧给几成，0–1。 */
    val amount = FloatArray(frames)
    private val level = FloatArray(frames)

    /** 一句话到现在为止走到哪了。 */
    private var loud = NONE
    private var slow = NONE
    private var given = 0f
    private var voiced = 0
    private var silent = LONG

    fun reset() {
        loud = NONE
        slow = NONE
        given = 0f
        voiced = 0
        silent = LONG
    }

    /**
     * @param energy 逐帧均方能量 @param f0 逐帧音高，0 = 清音 @param start 这一块第一个播出的帧 @param end 播到哪一帧（不含）
     */
    fun read(energy: FloatArray, f0: FloatArray, start: Int, end: Int, frames: Int) {
        val n = min(frames, min(amount.size, min(energy.size, f0.size)))
        for (i in start until n) level[i] = 10f * log10(max(energy[i], FLOOR))
        var keptLoud = loud
        var keptSlow = slow
        var keptGiven = given
        var keptVoiced = voiced
        var keptSilent = silent
        for (i in start until n) {
            if (i == end) {
                keptLoud = loud; keptSlow = slow; keptGiven = given; keptVoiced = voiced; keptSilent = silent
            }
            amount[i] = step(i, n, f0[i] > 0f)
        }
        if (end < n) {
            loud = keptLoud; slow = keptSlow; given = keptGiven; voiced = keptVoiced; silent = keptSilent
        }
    }

    private fun step(i: Int, n: Int, sung: Boolean): Float {
        val now = level[i]
        if (!sung || !now.isFinite()) {
            voiced = 0
            given = 0f
            if (++silent >= PAUSE) loud = NONE
            return 0f
        }
        // 停顿以后是新的一句，响不响从头比。
        loud = if (loud == NONE) now else max(loud - LOUD_FALL, now)
        slow = if (voiced == 0) now else slow + (now - slow) * SLOW
        silent = 0
        voiced++
        var ahead = now
        for (j in i + 1 until min(n, i + 1 + LOOK)) ahead = max(ahead, level[j])
        val falling = voiced >= SETTLED && now < slow - FALLING_DB && ahead < now + RISES_DB
        val deep = ((loud - now - FROM_DB) / (FULL_DB - FROM_DB)).coerceIn(0f, 1f)
        val want = when {
            falling -> deep * deep * (3f - 2f * deep)
            // 掉到底以后平着拖一会儿，已经给的不收回。
            ahead < now + RISES_DB && deep > 0f -> min(given, deep)
            else -> 0f
        }
        given += (want - given).coerceIn(-STEP, STEP)
        return given
    }

    private companion object {
        const val NONE = -1_000f
        const val LONG = 1_000
        const val FLOOR = 1e-10f

        /** 比这句话响的地方低这么多才开始算，低到 [FULL_DB] 给满。 */
        const val FROM_DB = 8f
        const val FULL_DB = 16f

        /** 「这句话响的地方」每帧忘掉这么多：10 ms 0.03 dB，一秒 3 dB。 */
        const val LOUD_FALL = 0.03f
        const val SLOW = 0.12f
        const val FALLING_DB = 1f
        const val RISES_DB = 1.5f
        const val LOOK = 5

        /** 一个字刚起头的几帧不算；[PAUSE] 帧没有声音就是换了一句。 */
        const val SETTLED = 6
        const val PAUSE = 25
        const val STEP = 0.12f
    }
}
