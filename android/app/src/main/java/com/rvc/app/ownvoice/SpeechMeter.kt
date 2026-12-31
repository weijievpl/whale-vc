/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import kotlin.math.log10

/**
 * T-220：每 20 毫秒看一眼有没有人在说话（48 kHz 原声，纯 JVM，建好以后不分配）。
 * 只比音量：房间底噪取最近两秒里最安静的那一刻，比它高出一截才算说话。用来给判断把关，不剪掉任何声音。
 */
internal class SpeechMeter {
    private val levels = FloatArray(HISTORY)
    private var seen = 0
    private var knownFloor = Float.NaN
    /** 连续没人说话多少拍了；只响一拍的不算有人说话。 */
    private var quiet = 0
    private var active = 0

    // 最近 [WINDOW] 拍的记录，凑满一窗就是判断要用的那 1.5 秒。
    private val spoke = BooleanArray(WINDOW)
    private val power = FloatArray(WINDOW)
    private val clipped = IntArray(WINDOW)

    /** 刚量完的这一拍有没有人说话。 */
    var speaking = false
        private set
    /** 停了至少 300 毫秒以后又开口了，刚确认。声音是从 [ONSET_FRAMES] 拍以前开始的。 */
    var newSentence = false
        private set
    /** 开口以后已经说了多少拍。 */
    var sinceOnset = 0
        private set

    fun reset() {
        seen = 0
        knownFloor = Float.NaN
        quiet = 0
        active = 0
        speaking = false
        newSentence = false
        sinceOnset = 0
        spoke.fill(false)
        power.fill(0f)
        clipped.fill(0)
    }

    /** 已经知道房间有多吵（录声纹之前先听了一秒）：以后就用这个数，不再边听边猜。 */
    fun knowFloor(db: Float) {
        knownFloor = db
    }

    fun frame(pcm: FloatArray, from: Int = 0) {
        var sum = 0.0
        var hot = 0
        for (i in from until from + FRAME) {
            val v = pcm[i]
            sum += v.toDouble() * v
            if (v >= CLIP || v <= -CLIP) hot++
        }
        val mean = sum / FRAME
        val db = db(mean)
        val slot = seen % HISTORY
        // 全零不是房间安静，是没有录音（回听、暂停）：不拿它当底噪。
        levels[slot] = if (db < DIGITAL_SILENCE) Float.POSITIVE_INFINITY else db
        val loud = db > maxOf(floorDb(seen + 1) + ACTIVE_ABOVE_DB, QUIETEST_SPEECH_DB)
        val at = seen % WINDOW
        spoke[at] = loud
        power[at] = mean.toFloat()
        clipped[at] = hot
        seen++
        speaking = loud
        newSentence = false
        if (loud) {
            active++
            if (active == ONSET_FRAMES) {
                newSentence = quiet >= PAUSE_FRAMES
                if (newSentence) sinceOnset = ONSET_FRAMES - 1
                quiet = 0
            }
            sinceOnset++
        } else {
            active = 0
            quiet++
        }
    }

    private fun floorDb(count: Int): Float {
        if (!knownFloor.isNaN()) return knownFloor
        var lowest = Float.POSITIVE_INFINITY
        for (i in 0 until minOf(count, HISTORY)) if (levels[i] < lowest) lowest = levels[i]
        // 刚开始就有人在说话时还没听到过安静，先按一般房间算。
        if (count < HISTORY) lowest = minOf(lowest, TYPICAL_FLOOR_DB)
        return if (lowest == Float.POSITIVE_INFINITY) TYPICAL_FLOOR_DB else maxOf(lowest, LOWEST_FLOOR_DB)
    }

    /** 最近一窗里有多少拍在说话。 */
    fun activeFrames(): Int {
        var n = 0
        for (s in spoke) if (s) n++
        return n
    }

    /** 最近一窗里顶到头的样本占多少。 */
    fun clippedShare(): Float {
        var n = 0
        for (c in clipped) n += c
        return n.toFloat() / (WINDOW * FRAME)
    }

    /** 说话的那些拍，比房间底噪高多少分贝。 */
    fun marginDb(): Float {
        var sum = 0.0
        var n = 0
        for (i in 0 until WINDOW) if (spoke[i]) { sum += power[i]; n++ }
        return if (n == 0) 0f else db(sum / n) - floorDb(seen)
    }

    companion object {
        /** 20 毫秒。 */
        const val FRAME = 960
        /** 1.5 秒。 */
        const val WINDOW = 75
        /** 停多久算说完一句：300 毫秒。 */
        const val PAUSE_FRAMES = 15
        /** 连着两拍才算开口，敲一下桌子不算。 */
        const val ONSET_FRAMES = 2
        private const val HISTORY = 96
        private const val ACTIVE_ABOVE_DB = 8f
        private const val QUIETEST_SPEECH_DB = -58f
        private const val TYPICAL_FLOOR_DB = -52f
        private const val LOWEST_FLOOR_DB = -75f
        private const val DIGITAL_SILENCE = -100f
        private const val CLIP = 0.999f

        fun db(meanSquare: Double): Float = (10.0 * log10(meanSquare.coerceAtLeast(1e-12))).toFloat()
    }
}
