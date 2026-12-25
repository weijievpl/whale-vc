/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow

/**
 * 【声学 A2】F0 后处理（纯 JVM，可单测；特征线程单写者，稳态零分配）。
 *
 * RMVPE / FCPE 的逐帧解码原样进 f0ToPitch 时，八度跳变、单帧清浊抖动、气声被判浊音都会变成 NSF 激励的突变，
 * 听起来就是「电音 / 嗞嗞声 / 句中突然破音」。这里在对数域（log2 Hz）依次做：
 * 1. 八度纠错：有原声可听时由 [OctaveJudge] 听着原声裁决；没有（或开发者关掉）时按邻帧多数票——与前后
 *    ±[OCTAVE_HALF_WINDOW] 帧浊音中位数之比落在 1.8–2.2 倍（或其倒数）时折回一个八度，持续超过半个参考窗的真实变化不折；
 * 2. 清浊滞回之补洞：两侧都是浊音、相差不超过 3 半音的 ≤ [MAX_GAP] 帧清音空洞，按对数线性插值补上；
 * 3. 清浊滞回之去碎：两侧都是清音、短于 [MIN_VOICED] 帧的孤立浊音判为清音（贴着窗口末端的不动，可能是下一段的开头）；
 * 4. 孤立跳变：1–2 帧同时偏离前后两侧超过 4 半音、而两侧彼此相差不超过 2 半音时，按两侧插值；
 * 5. 浊音段内对称 3 / 5 点中值（段首段尾不动；单调滑音的中位数就是中心点，句尾降调逐位不变）。
 *
 * 跨块连续性：窗口每块右移一个 hop。上一块已经播出的帧（当前窗口的前 anchorFrames 帧）原样承接上一块的结果、
 * 只作参考不再改动，所以同一帧的音高与清浊判定前后两块完全一致；相位累进用的 pitchf 就是这份结果，口径不变。
 * 块序号不连续（静音跳过、异常）时自动放弃承接。
 */
internal class F0Refiner(private val frames: Int = NativeRvcEngine.T) {
    private val prev = FloatArray(frames)
    private var prevSeq = NO_SEQ
    private val logF = FloatArray(frames)
    private val snapshot = FloatArray(frames)
    private val touched = BooleanArray(frames)
    private val window = FloatArray(2 * OCTAVE_HALF_WINDOW + 1)
    private val judge = OctaveJudge(frames)

    /** 【T-140 #6】曲线跳了八度、去听了原声的块数；听过后认定真的跳了、原样保留的有几处。 */
    val octavesAsked: Long get() = judge.asked
    val octavesKept: Long get() = judge.kept

    @Volatile var octaveFixes = 0L
        private set
    @Volatile var gapsFilled = 0L
        private set
    @Volatile var blipsRemoved = 0L
        private set
    @Volatile var spikesSmoothed = 0L
        private set
    /** 【声学 D2】判为清音的气泡音帧数。 */
    @Volatile var fryFrames = 0L
        private set

    /** 【声学 D2】语气保留开关：气泡音判清音 + 句尾慢滑音不平滑（引擎在 start() 里按开发者开关设定）。 */
    @Volatile var prosodyGuard: Boolean = false

    /** 块序号断开（静音跳过 / 异常 / 重置）：下一块不承接。 */
    fun invalidate() { prevSeq = NO_SEQ }

    /**
     * 原地修正 [f0]（Hz，0 = 清音）的前 [frames] 帧。
     * @param seq 本块序号（每个进特征线程的块 +1）
     * @param shiftFrames 窗口相对上一块右移的帧数（= 档位 block）
     * @param anchorFrames 当前窗口里上一块已经播出的帧数（= Tier.emittedStart）
     * @param pcm16 同一个窗口的 16 kHz 原声：给了就听着原声裁决八度，不给就按邻帧多数票折（旧行为）
     */
    fun refine(f0: FloatArray, seq: Long, shiftFrames: Int, anchorFrames: Int, pcm16: FloatArray? = null) {
        val n = minOf(frames, f0.size)
        if (n <= 0) return
        var anchor = 0
        if (prevSeq != NO_SEQ && seq == prevSeq + 1 && shiftFrames in 1 until n) {
            anchor = anchorFrames.coerceIn(0, n - shiftFrames)
            for (i in 0 until anchor) f0[i] = prev[i + shiftFrames]
        }
        for (i in 0 until n) {
            val v = f0[i]
            touched[i] = false
            logF[i] = when {
                i < anchor -> if (v > 0f) log2(v) else 0f
                v.isFinite() && v >= MIN_HZ && v <= MAX_HZ -> log2(v)
                else -> {
                    if (v != 0f) touched[i] = true
                    0f
                }
            }
        }
        if (prosodyGuard) removeVocalFry(anchor, n)
        if (pcm16 == null) fixOctaves(anchor, n) else octaveFixes += judge.settle(logF, touched, anchor, n, pcm16)
        fillGaps(anchor, n)
        removeBlips(anchor, n)
        smoothSpikes(anchor, n)
        median5(anchor, n)
        for (i in anchor until n) {
            if (touched[i]) f0[i] = if (logF[i] > 0f) 2f.pow(logF[i]) else 0f
        }
        if (pcm16 != null) judge.remember(logF, anchorFrames.coerceIn(0, n), (anchorFrames + shiftFrames).coerceIn(0, n))
        System.arraycopy(f0, 0, prev, 0, n)
        prevSeq = seq
    }

    private fun set(i: Int, value: Float) {
        logF[i] = value
        touched[i] = true
    }

    private fun fixOctaves(anchor: Int, n: Int) {
        for (i in anchor until n) {
            val v = logF[i]
            if (v <= 0f) continue
            var count = 0
            var nearSelf = 0
            var nearBelow = 0
            var nearAbove = 0
            for (j in maxOf(0, i - OCTAVE_HALF_WINDOW)..minOf(n - 1, i + OCTAVE_HALF_WINDOW)) {
                val w = logF[j]
                if (j == i || w <= 0f) continue
                window[count++] = w
                if (abs(w - v) <= VOTE_TOLERANCE) nearSelf++
                if (abs(w - (v - 1f)) <= VOTE_TOLERANCE) nearBelow++
                if (abs(w - (v + 1f)) <= VOTE_TOLERANCE) nearAbove++
            }
            if (count < MIN_REFERENCE) continue
            // 中位数落在八度带里，且邻帧确实多数在目标八度（平票不动：真实八度跃变的交界帧不被提前折过去）。
            val d = v - median(window, count)
            if (d in OCTAVE_LO..OCTAVE_HI && nearBelow > nearSelf) {
                set(i, v - 1f); octaveFixes++
            } else if (d in -OCTAVE_HI..-OCTAVE_LO && nearAbove > nearSelf) {
                set(i, v + 1f); octaveFixes++
            }
        }
    }

    private fun fillGaps(anchor: Int, n: Int) {
        var i = maxOf(anchor, 1)
        while (i < n - 1) {
            if (logF[i] > 0f || logF[i - 1] <= 0f) { i++; continue }
            var e = i
            while (e < n && logF[e] <= 0f) e++
            val len = e - i
            if (e < n && len <= MAX_GAP && abs(logF[e] - logF[i - 1]) <= GAP_BRIDGE) {
                val left = logF[i - 1]
                val right = logF[e]
                for (k in 0 until len) set(i + k, left + (right - left) * (k + 1) / (len + 1))
                gapsFilled++
            }
            i = e
        }
    }

    private fun removeBlips(anchor: Int, n: Int) {
        var i = maxOf(anchor, 1)
        while (i < n) {
            if (logF[i] <= 0f || logF[i - 1] > 0f) { i++; continue }
            var e = i
            while (e < n && logF[e] > 0f) e++
            if (e < n && e - i < MIN_VOICED) {
                for (k in i until e) set(k, 0f)
                blipsRemoved++
            }
            i = e
        }
    }

    private fun smoothSpikes(anchor: Int, n: Int) {
        var i = maxOf(anchor, 1)
        while (i < n - 1) {
            val p = logF[i - 1]
            if (p <= 0f || logF[i] <= 0f) { i++; continue }
            var handled = false
            for (len in 1..MAX_SPIKE) {
                val q = i + len
                if (q >= n || logF[q] <= 0f) break
                if (abs(logF[q] - p) > SPIKE_NEIGHBOR_AGREE) continue
                var isolated = true
                for (k in i until q) {
                    val v = logF[k]
                    if (v <= 0f || abs(v - p) <= SPIKE_JUMP || abs(v - logF[q]) <= SPIKE_JUMP) { isolated = false; break }
                }
                if (isolated) {
                    for (k in 0 until len) set(i + k, p + (logF[q] - p) * (k + 1) / (len + 1))
                    spikesSmoothed++
                    i = q
                    handled = true
                    break
                }
            }
            if (!handled) i++
        }
    }

    /**
     * 【声学 D2】气泡音：低于 [FRY_MAX_HZ] 且不规则（与相邻浊音帧相差超过 2 半音，或前后都是清音的孤立低频帧）
     * 判为清音。放在八度纠错之前：不规则的低频脉冲不会被翻倍成乱跳的八度。规则的低音（稳定 65Hz）不受影响。
     */
    private fun removeVocalFry(anchor: Int, n: Int) {
        for (i in anchor until n) {
            val v = logF[i]
            if (v <= 0f || v >= FRY_MAX_LOG2) continue
            val prev = if (i > 0) logF[i - 1] else 0f
            val next = if (i < n - 1) logF[i + 1] else 0f
            val irregular = (prev > 0f && abs(v - prev) > FRY_JITTER) || (next > 0f && abs(v - next) > FRY_JITTER) ||
                (prev <= 0f && next <= 0f)
            // 恰好比相邻浊音帧低一个八度：多半是男低音（98Hz → 49Hz）的半频误判，留给八度纠错折回去，不当气泡音删成清音。
            val octaveBelow = (prev > 0f && prev - v in OCTAVE_LO..OCTAVE_HI) || (next > 0f && next - v in OCTAVE_LO..OCTAVE_HI)
            if (irregular && !octaveBelow) {
                set(i, 0f)
                fryFrames++
            }
        }
    }

    /** 【声学 D2】句尾慢滑音：前后两步同方向且每帧不超过 [SLOW_GLIDE] 时整段原样保留，不做任何平滑。 */
    private fun isSlowGlide(i: Int, n: Int): Boolean {
        if (i <= 0 || i >= n - 1) return false
        val a = snapshot[i - 1]
        val b = snapshot[i]
        val c = snapshot[i + 1]
        if (a <= 0f || c <= 0f) return false
        val d1 = b - a
        val d2 = c - b
        return d1 * d2 > 0f && abs(d1) <= SLOW_GLIDE && abs(d2) <= SLOW_GLIDE
    }

    private fun median5(anchor: Int, n: Int) {
        System.arraycopy(logF, 0, snapshot, 0, n)
        for (i in anchor until n) {
            if (snapshot[i] <= 0f) continue
            if (prosodyGuard && isSlowGlide(i, n)) continue
            var lo = i
            while (lo > i - 2 && lo > 0 && snapshot[lo - 1] > 0f) lo--
            var hi = i
            while (hi < i + 2 && hi < n - 1 && snapshot[hi + 1] > 0f) hi++
            // 对称窗（3 或 5 点）：单调滑音的中位数恰好是中心点本身，句尾自然降调逐位不变。
            val r = minOf(i - lo, hi - i)
            if (r == 0) continue
            val count = 2 * r + 1
            for (k in 0 until count) window[k] = snapshot[i - r + k]
            val m = median(window, count)
            if (m != snapshot[i]) set(i, m)
        }
    }

    companion object {
        private const val NO_SEQ = Long.MIN_VALUE
        const val MIN_HZ = 30f
        const val MAX_HZ = 2_000f
        const val OCTAVE_HALF_WINDOW = 15
        private const val MIN_REFERENCE = 4
        /** log2(1.8) .. log2(2.2) */
        const val OCTAVE_LO = 0.8479969f
        const val OCTAVE_HI = 1.1375035f
        /** 多数票的容差：±3 半音（log2 单位）。 */
        const val VOTE_TOLERANCE = 0.25f
        const val MAX_GAP = 2
        /** 3 半音（log2 单位）。 */
        const val GAP_BRIDGE = 0.25f
        const val MIN_VOICED = 3
        const val MAX_SPIKE = 2
        /** 4 半音。 */
        const val SPIKE_JUMP = 1f / 3f
        /** 2 半音。 */
        const val SPIKE_NEIGHBOR_AGREE = 1f / 6f
        /** 【声学 D2】气泡音上限 70Hz（log2）。 */
        val FRY_MAX_LOG2: Float = kotlin.math.log2(70f)
        const val FRY_MAX_HZ = 70f
        /** 2 半音（log2 单位）。 */
        const val FRY_JITTER = 1f / 6f
        /** 3 半音 / 100ms = 每帧 0.3 半音（log2 单位 0.025）。 */
        const val SLOW_GLIDE = 0.3f / 12f

        /** 原地插入排序后取中位数（count 为偶数时取上中位）；只排前 count 个。 */
        fun median(values: FloatArray, count: Int): Float {
            for (i in 1 until count) {
                val v = values[i]
                var j = i - 1
                while (j >= 0 && values[j] > v) { values[j + 1] = values[j]; j-- }
                values[j + 1] = v
            }
            return values[count / 2]
        }
    }
}
