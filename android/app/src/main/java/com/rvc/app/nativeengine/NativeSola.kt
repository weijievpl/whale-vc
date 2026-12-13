package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 WhaleVC Contributors.
 * SOLA2 is calibrated for 48 kHz by the M2/M3 asset archive. Output length is fixed per hop;
 * FIXED_FADE remains the default until device-side listening approves SOLA2.
 * This project is distributed under GNU General Public License v3.0.
 */

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/** Fixed-hop SOLA2. F=1920, S=480 and XF=2400 at 48 kHz. */
internal class NativeSola(
    val fadeSamples: Int = 1920,
    val searchSamples: Int = 480,
    val overlap: Int = NativeRvcEngine.XF,
) {
    init {
        require(fadeSamples > 0 && searchSamples >= 0 && overlap > 0) { "SOLA 参数非法" }
        require(fadeSamples + searchSamples <= overlap) { "F+S 必须 ≤ 重叠区 XF（当前 F=$fadeSamples S=$searchSamples XF=$overlap）" }
        require(searchSamples % 2 == 0) { "S 须为偶数（搜索区间对称）" }
    }

    private var previousY: FloatArray? = null
    private var previousD = 0

    data class Spliced(val pcm: FloatArray, val nextTail: FloatArray, val shift: Int)

    /**
     * Compare and fade against the same continuation of the previous generator block:
     * previousY[BLOCK_S + previousD + i]. Current reads use curAt so negative search offsets
     * map to the already buffered previous tail instead of indexing y[-n].
     */
    fun splice(prevTail: FloatArray?, y: FloatArray, blockSamples: Int): Spliced {
        require(prevTail == null || prevTail.size == overlap) { "prevTail 长度须 == XF=$overlap" }
        require(y.size >= blockSamples + overlap) { "生成器输出长度不足：${y.size} < ${blockSamples + overlap}" }
        val prior = previousY
        if (prior == null) {
            previousY = y.copyOf()
            previousD = 0
            return Spliced(y.copyOfRange(0, blockSamples), y.copyOfRange(blockSamples, blockSamples + overlap), 0)
        }
        val f = fadeSamples
        val half = searchSamples / 2
        val refStart = blockSamples + previousD
        require(refStart >= 0 && refStart + f <= prior.size) { "SOLA2 previous continuation 越界" }
        var refEnergy = 0.0
        for (i in 0 until f) { val v = prior[refStart + i].toDouble(); refEnergy += v * v }
        var bestD = 0
        var bestCorr = -2.0
        if (refEnergy > 1e-12) {
            for (d in -half..half) {
                var dot = 0.0
                var curEnergy = 0.0
                for (i in 0 until f) {
                    val value = curAt(prevTail, y, i + d).toDouble()
                    val reference = prior[refStart + i].toDouble()
                    dot += reference * value
                    curEnergy += value * value
                }
                if (curEnergy <= 1e-12) continue
                val corr = dot / sqrt(refEnergy * curEnergy)
                if (corr > bestCorr) { bestCorr = corr; bestD = d }
            }
        }
        val out = FloatArray(blockSamples)
        for (i in 0 until blockSamples) {
            val current = curAt(prevTail, y, i + bestD)
            if (i < f) {
                val reference = prior[refStart + i]
                val fadeIn = (0.5 - 0.5 * cos(PI * (i + 0.5) / f)).toFloat()
                out[i] = reference * (1f - fadeIn) + current * fadeIn
            } else out[i] = current
        }
        // Keep only the generator's pure lookahead. Do not cache the crossfaded output here.
        val nextTail = y.copyOfRange(blockSamples, blockSamples + overlap)
        previousY = y.copyOf()
        previousD = bestD
        return Spliced(out, nextTail, bestD)
    }

    /** k<0 samples come from the preceding block's already-buffered tail. */
    private fun curAt(prevTail: FloatArray?, y: FloatArray, k: Int): Float = when {
        k >= 0 -> y[k]
        prevTail != null -> {
            val at = overlap + k
            require(at in prevTail.indices) { "SOLA2 current sample is outside previous tail" }
            prevTail[at]
        }
        else -> y[0]
    }

    /** Fixed 50 ms cosine fade. */
    fun fixedFade(prevTail: FloatArray, y: FloatArray, blockSamples: Int, fadeIn: FloatArray): Spliced {
        require(prevTail.size == overlap && fadeIn.size == overlap)
        require(y.size >= blockSamples + overlap)
        val out = FloatArray(blockSamples)
        for (i in out.indices) {
            var value = y[i]
            if (i < overlap) value = prevTail[i] * (1f - fadeIn[i]) + value * fadeIn[i]
            out[i] = value
        }
        return Spliced(out, y.copyOfRange(blockSamples, blockSamples + overlap), 0)
    }

    fun reset() { previousY = null; previousD = 0 }

    companion object {
        const val SILENCE_FADE_SAMPLES = 240 // 5 ms @48 kHz

        /** Fade the pending model lookahead into exact zero; unused output samples stay silent. */
        fun fadeOutToSilence(previousTail: FloatArray?, outputSamples: Int, fadeSamples: Int): FloatArray {
            require(outputSamples >= 0 && fadeSamples >= 0) { "淡出长度不能为负数" }
            val output = FloatArray(outputSamples)
            if (previousTail == null || outputSamples == 0 || fadeSamples == 0) return output
            val count = minOf(previousTail.size, outputSamples, fadeSamples)
            for (i in 0 until count) {
                val gain = (0.5 + 0.5 * cos(PI * (i + 1.0) / count)).toFloat()
                output[i] = previousTail[i] * gain
            }
            return output
        }
    }
}
