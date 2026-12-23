package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 WhaleVC Contributors.
 * SOLA2 is calibrated for 48 kHz by the M2/M3 asset archive. Output length is fixed per hop.
 * 【声学 A3】默认拼接为 AUTO：相位锁定真正生效的模型用固定淡化，没有相位锁定的模型用 SOLA2（见 SplicePolicy）。
 * This project is distributed under GNU General Public License v3.0.
 */

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fixed-hop SOLA2 at 48 kHz: F=1584（33ms 淡化）, S=816（±408 样本 = ±8.5ms，覆盖 60Hz 低沉男声一个周期）, XF=2400。
 *
 * 【声学 A3】淡化按相关度自适应：两段越相关越接近等增益（同相信号不鼓包），越不相关越接近等功率
 * （气声 / 齿音等不相关内容在块边界不再凹陷约 3dB）。adaptive=false 时退回纯等增益（旧行为）。
 *
 * T-122：搜索与逐样本拼接优先整块交给 C++（[WhaleHotPath]），结果与这里的参考实现逐位一致；
 * 跨块状态（上一块、尾巴、位移）始终由本类持有，所以任何一块都可以改由参考实现计算。
 */
internal class NativeSola(
    val fadeSamples: Int = 1584,
    val searchSamples: Int = 816,
    val overlap: Int = NativeRvcEngine.XF,
    /**
     * 审查 B07：true = 输出、下一块尾巴与「上一块生成器输出」都写进本实例的复用缓冲（引擎合成线程用，稳态零数组分配）。
     * 所有权约定：返回的 [Spliced.pcm] / [Spliced.nextTail] 只在下一次调用本实例之前有效——
     * 引擎在 onOutput 里同步拷进输出环后才进入下一块；尾巴作为下一块的 prevTail 传回时先读完再覆写。
     * false（默认）= 每次新分配，行为与旧版逐点一致（单测对照用）。
     */
    private val reuseBuffers: Boolean = false,
) {
    init {
        require(fadeSamples > 0 && searchSamples >= 0 && overlap > 0) { "SOLA 参数非法" }
        require(fadeSamples + searchSamples <= overlap) { "F+S 必须 ≤ 重叠区 XF（当前 F=$fadeSamples S=$searchSamples XF=$overlap）" }
        require(searchSamples % 2 == 0) { "S 须为偶数（搜索区间对称）" }
    }

    private var previousY: FloatArray? = null
    /** 上一块生成器输出的有效长度（复用模式下缓冲可能比它长）。 */
    private var previousLen = 0
    private var previousD = 0
    private var outBuf = FloatArray(0)
    private val tailBuf = FloatArray(overlap)
    private var priorBuf = FloatArray(0)
    private val solaGainIn = equalGainIn(fadeSamples)
    private val solaPowerIn = equalPowerIn(fadeSamples)
    private val solaPowerOut = equalPowerOut(fadeSamples)
    private val fixedPowerIn = equalPowerIn(overlap)
    private val fixedPowerOut = equalPowerOut(overlap)

    /** SOLA 是否已有上一块（模式刚切到 SOLA 时没有，需要先 [prime]）。 */
    fun hasPrior(): Boolean = previousY != null

    /** 模式切到 SOLA 的那一块走固定淡化，同时把本块记成 SOLA 的上一块。 */
    fun prime(y: FloatArray) {
        rememberPrior(y)
        previousD = 0
    }

    /** 没有上一块尾巴时的直通：前 blockSamples 播出，后 overlap 留作下一块的尾巴。 */
    fun passthrough(y: FloatArray, blockSamples: Int): Spliced {
        require(y.size >= blockSamples + overlap) { "生成器输出长度不足：${y.size} < ${blockSamples + overlap}" }
        val out = output(blockSamples)
        System.arraycopy(y, 0, out, 0, blockSamples)
        return Spliced(out, tailOf(y, blockSamples), 0)
    }

    private fun output(n: Int): FloatArray {
        if (!reuseBuffers) return FloatArray(n)
        if (outBuf.size != n) outBuf = FloatArray(n)
        return outBuf
    }

    /** 调用方必须已读完旧尾巴（它可能就是 [tailBuf]）后再调用。 */
    private fun tailOf(y: FloatArray, blockSamples: Int): FloatArray {
        if (!reuseBuffers) return y.copyOfRange(blockSamples, blockSamples + overlap)
        System.arraycopy(y, blockSamples, tailBuf, 0, overlap)
        return tailBuf
    }

    private fun rememberPrior(y: FloatArray) {
        if (reuseBuffers) {
            if (priorBuf.size < y.size) priorBuf = FloatArray(y.size)
            System.arraycopy(y, 0, priorBuf, 0, y.size)
            previousY = priorBuf
        } else {
            previousY = y.copyOf()
        }
        previousLen = y.size
    }

    data class Spliced(val pcm: FloatArray, val nextTail: FloatArray, val shift: Int)

    /**
     * Compare and fade against the same continuation of the previous generator block:
     * previousY[BLOCK_S + previousD + i]. Current reads use curAt so negative search offsets
     * map to the already buffered previous tail instead of indexing y[-n].
     */
    fun splice(prevTail: FloatArray?, y: FloatArray, blockSamples: Int, adaptive: Boolean = true): Spliced {
        require(prevTail == null || prevTail.size == overlap) { "prevTail 长度须 == XF=$overlap" }
        require(y.size >= blockSamples + overlap) { "生成器输出长度不足：${y.size} < ${blockSamples + overlap}" }
        val prior = previousY
        if (prior == null) {
            rememberPrior(y)
            previousD = 0
            val head = output(blockSamples)
            System.arraycopy(y, 0, head, 0, blockSamples)
            return Spliced(head, tailOf(y, blockSamples), 0)
        }
        val f = fadeSamples
        val half = searchSamples / 2
        val refStart = blockSamples + previousD
        require(refStart >= 0 && refStart + f <= previousLen) { "SOLA2 previous continuation 越界" }
        val out = output(blockSamples)
        val shift = WhaleHotPath.solaSplice(
            prior, refStart, prevTail, y, out, solaGainIn, solaPowerIn, solaPowerOut, blockSamples, overlap, half, adaptive,
        )
        if (shift != WhaleHotPath.REJECTED) return finish(out, y, blockSamples, shift)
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
        val alpha = if (adaptive) adaptiveAlpha(bestCorr) else 1f
        for (i in 0 until blockSamples) {
            val current = curAt(prevTail, y, i + bestD)
            if (i < f) {
                val reference = prior[refStart + i]
                val gainIn = (0.5 - 0.5 * cos(PI * (i + 0.5) / f)).toFloat()
                val wIn = alpha * gainIn + (1f - alpha) * solaPowerIn[i]
                val wOut = alpha * (1f - gainIn) + (1f - alpha) * solaPowerOut[i]
                out[i] = reference * wOut + current * wIn
            } else out[i] = current
        }
        return finish(out, y, blockSamples, bestD)
    }

    private fun finish(pcm: FloatArray, y: FloatArray, blockSamples: Int, shift: Int): Spliced {
        // Keep only the generator's pure lookahead. Do not cache the crossfaded output here.
        // 复用模式：prevTail 可能就是 tailBuf，拼接已读完它，这里才覆写。
        val nextTail = tailOf(y, blockSamples)
        rememberPrior(y)
        previousD = shift
        return Spliced(pcm, nextTail, shift)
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

    /** Fixed 50 ms cosine fade（adaptive 时按两段相关度在等增益与等功率之间插值）。 */
    fun fixedFade(prevTail: FloatArray, y: FloatArray, blockSamples: Int, fadeIn: FloatArray, adaptive: Boolean = true): Spliced {
        require(prevTail.size == overlap && fadeIn.size == overlap)
        require(y.size >= blockSamples + overlap)
        val out = output(blockSamples)
        if (WhaleHotPath.fixedFade(prevTail, y, out, fadeIn, fixedPowerIn, fixedPowerOut, blockSamples, adaptive) != WhaleHotPath.REJECTED) {
            return Spliced(out, tailOf(y, blockSamples), 0)
        }
        val alpha = if (adaptive) adaptiveAlpha(correlation(prevTail, y, overlap)) else 1f
        for (i in out.indices) {
            var value = y[i]
            if (i < overlap) {
                val wIn = alpha * fadeIn[i] + (1f - alpha) * fixedPowerIn[i]
                val wOut = alpha * (1f - fadeIn[i]) + (1f - alpha) * fixedPowerOut[i]
                value = prevTail[i] * wOut + value * wIn
            }
            out[i] = value
        }
        return Spliced(out, tailOf(y, blockSamples), 0)
    }

    fun reset() { previousY = null; previousLen = 0; previousD = 0 }

    companion object {
        const val SILENCE_FADE_SAMPLES = 240 // 5 ms @48 kHz

        /** 淡化权重表：Kotlin 与 C++ 用同一张，两边就不会因三角函数末位不同而有出入。 */
        fun equalGainIn(n: Int): FloatArray = FloatArray(n) { (0.5 - 0.5 * cos(PI * (it + 0.5) / n)).toFloat() }
        fun equalPowerIn(n: Int): FloatArray = FloatArray(n) { (sin(0.5 * PI * (it + 0.5) / n)).toFloat() }
        fun equalPowerOut(n: Int): FloatArray = FloatArray(n) { (cos(0.5 * PI * (it + 0.5) / n)).toFloat() }

        /** 相关度 → 等增益权重 α：≤ 0 全等功率，≥ 1 全等增益。两段都近乎静音时按等增益（无所谓）。 */
        fun adaptiveAlpha(correlation: Double): Float = correlation.coerceIn(0.0, 1.0).toFloat()

        /** a 与 b 前 n 个样本的归一化互相关；能量近零时返回 1。 */
        fun correlation(a: FloatArray, b: FloatArray, n: Int): Double {
            var dot = 0.0
            var ea = 0.0
            var eb = 0.0
            for (i in 0 until n) {
                val x = a[i].toDouble()
                val z = b[i].toDouble()
                dot += x * z; ea += x * x; eb += z * z
            }
            if (ea <= 1e-12 || eb <= 1e-12) return 1.0
            return dot / sqrt(ea * eb)
        }

        /** Fade the pending model lookahead into exact zero; unused output samples stay silent. */
        fun fadeOutToSilence(
            previousTail: FloatArray?,
            outputSamples: Int,
            fadeSamples: Int,
            /** 审查 B07：长度恰为 outputSamples 时清零后复用（引擎静音块），否则新分配。 */
            into: FloatArray? = null,
        ): FloatArray {
            require(outputSamples >= 0 && fadeSamples >= 0) { "淡出长度不能为负数" }
            val output = if (into != null && into.size == outputSamples) into.also { it.fill(0f) } else FloatArray(outputSamples)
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
