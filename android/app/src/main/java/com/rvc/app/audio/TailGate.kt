/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.ResetRequest
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * 尾音收口（T-130）。一句话说完，剩下的混响尾巴和残余底噪也会被模型当成声音去变，听起来就是沙沙的电音尾巴。
 * 这里按「比刚才说话低多少」判断这句话完了没有：低 28 dB 以上持续 100 ms，就用 40 ms 收到真正的零，引擎见到全零直接跳过推理。
 *
 * - 只看相对差，不用调门限；大声说完接着小声嘀咕，基准会跟着降下来重新打开。
 * - 每 5 ms 判一次，判的就是手上这一块，不预读、不加延迟；开口时从前一个 5 ms 开始渐入，不切字头。
 * - 说话时一个样本都不动。采集线程独占，零分配。
 */
class TailGate {
    @Volatile var enabled = true

    private val reset = ResetRequest()

    /** 最近四跳的平均功率，合起来是 20 ms，低音的单个周期不会让它忽高忽低。 */
    private val recent = DoubleArray(4)
    private var recentAt = 0
    private var hopEnergy = 0.0
    private var hopFill = 0

    private var open = false
    private var speechDb = START_SPEECH_DB
    /** 收口以后的背景电平：一出现比它高一截的声音就算开口。 */
    private var backdropDb = START_BACKDROP_DB
    private var quietHops = 0
    private var gain = 0f

    /** 这一段音频按 5 ms 切开后，每一小段到哪里为止、该不该开。 */
    private val ends = IntArray(SPAN / HOP + 2)
    private val opens = BooleanArray(SPAN / HOP + 2)
    private var parts = 0

    /** 任何线程都可以请求；由采集线程在下一块开始时清空。 */
    fun requestReset() = reset.request()

    /** 采集线程每块调用一次，就地处理。 */
    fun process(pcm: FloatArray, count: Int) {
        if (reset.consume()) clear()
        if (!enabled) return
        var from = 0
        while (from < count) {
            val n = min(SPAN, count - from)
            judge(pcm, from, n)
            shape(pcm, from)
            from += n
        }
    }

    private fun judge(pcm: FloatArray, from: Int, count: Int) {
        parts = 0
        var at = 0
        while (at < count) {
            val take = min(HOP - hopFill, count - at)
            for (i in from + at until from + at + take) hopEnergy += pcm[i].toDouble() * pcm[i]
            hopFill += take
            at += take
            if (hopFill == HOP) {
                // 混进来的坏样本（NaN / 无穷大）不参与判断，免得把基准带坏。
                if (hopEnergy.isFinite()) decide(hopEnergy / HOP)
                hopEnergy = 0.0
                hopFill = 0
            }
            ends[parts] = at
            opens[parts] = open
            parts++
        }
    }

    private fun decide(power: Double) {
        recent[recentAt] = power
        recentAt = (recentAt + 1) and 3
        val now = db(power)
        val level = db((recent[0] + recent[1] + recent[2] + recent[3]) / 4)
        val closeBelow = max(speechDb - DROP_DB, FLOOR_DB)
        if (open) {
            if (level > speechDb) speechDb += (level - speechDb) * RISE_SHARE else speechDb -= FALL_DB_PER_HOP
            if (level >= closeBelow) {
                quietHops = 0
            } else if (++quietHops >= HOLD_HOPS) {
                open = false
                backdropDb = min(level, now)
            }
        } else if (now >= closeBelow + REOPEN_DB) {
            startSpeaking()
        } else if (now >= backdropDb + STEP_DB && now >= SOFT_FLOOR_DB) {
            // 声音不大，但比背景突然高出一截：是换成了小声说话，把基准降到它身上。
            startSpeaking()
            speechDb = min(speechDb, now + SOFT_HEADROOM_DB)
        } else {
            backdropDb += (now - backdropDb) * (if (now < backdropDb) BACKDROP_FALL else BACKDROP_RISE)
        }
    }

    private fun startSpeaking() {
        open = true
        quietHops = 0
    }

    private fun shape(pcm: FloatArray, from: Int) {
        var start = from
        for (p in 0 until parts) {
            val end = from + ends[p]
            val wanted = opens[p] || (p + 1 < parts && opens[p + 1])
            if (wanted && gain < 1f) {
                fade(pcm, start, end, if (p == 0 && opens[p]) LATE_OPEN_STEP else OPEN_STEP)
            } else if (!wanted) {
                if (gain > 0f) fade(pcm, start, end, -CLOSE_STEP) else java.util.Arrays.fill(pcm, start, end, 0f)
            }
            start = end
        }
    }

    private fun fade(pcm: FloatArray, start: Int, end: Int, step: Float) {
        for (i in start until end) {
            gain = (gain + step).coerceIn(0f, 1f)
            pcm[i] *= gain * gain * (3f - 2f * gain)
        }
    }

    private fun clear() {
        recent.fill(0.0)
        recentAt = 0
        hopEnergy = 0.0
        hopFill = 0
        open = false
        speechDb = START_SPEECH_DB
        backdropDb = START_BACKDROP_DB
        quietHops = 0
        gain = 0f
    }

    private fun db(power: Double): Double = 10.0 * log10(power + 1e-12)

    companion object {
        const val KEY = "tail_gate"

        /** 48 kHz 下的 5 ms。 */
        private const val HOP = 240
        /** 一次最多看这么长；采集线程一块不超过它。 */
        private const val SPAN = 1_440

        private const val DROP_DB = 28.0
        /** 再安静的人也不会按更低的线收：引擎自己在 −60 dBFS 以下就不推理了。 */
        private const val FLOOR_DB = -66.0
        private const val REOPEN_DB = 3.0
        private const val STEP_DB = 9.0
        private const val SOFT_FLOOR_DB = -62.0
        private const val SOFT_HEADROOM_DB = 22.0

        /** 100 ms：字与字之间、塞音憋气的停顿都比它短。 */
        private const val HOLD_HOPS = 20
        /** 说话电平：升得快，每秒只降 8 dB，长音慢慢变弱时不会被切断。 */
        private const val RISE_SHARE = .35
        private const val FALL_DB_PER_HOP = 8.0 * HOP / 48_000
        private const val BACKDROP_FALL = .5
        private const val BACKDROP_RISE = .0025

        private const val START_SPEECH_DB = -40.0
        private const val START_BACKDROP_DB = -90.0

        private const val OPEN_STEP = 1f / HOP
        /** 一块刚开头就是人声、没有前一个 5 ms 可以借时，用 2.5 ms 打开。 */
        private const val LATE_OPEN_STEP = 2f / HOP
        private const val CLOSE_STEP = 1f / (8 * HOP)
    }
}
