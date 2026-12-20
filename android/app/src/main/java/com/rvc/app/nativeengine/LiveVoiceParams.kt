/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 四个音色参数的统一默认值（PR-D2a / P2-13）。UI、ViewModel、预设与引擎都只引用这里。
 *  - rmsMix = 1：RVC rms_mix_rate 的“完全保留模型包络”，即默认不改变既有听感；
 *  - indexRate = 0.3：此前引擎实际一直写死使用的检索率；
 *  - protect = 0.33：RVC 官方口径，0.5 为关闭。
 */
object VoiceParamDefaults {
    const val PITCH: Float = 0f
    const val INDEX_RATE: Float = 0.3f
    const val RMS_MIX: Float = 1f
    const val PROTECT: Float = 0.33f
}

/** 实时参数快照：不可变；引擎每块开头读一次引用，块内不会被改到一半。 */
data class LiveVoiceParams(
    val pitchShift: Float,
    val indexRate: Float,
    val rmsMix: Float,
    val protect: Float,
) {
    companion object {
        private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

        fun clamped(pitchShift: Float, indexRate: Float, rmsMix: Float, protect: Float): LiveVoiceParams = LiveVoiceParams(
            pitchShift = pitchShift.finiteOr(VoiceParamDefaults.PITCH).coerceIn(-24f, 24f),
            indexRate = indexRate.finiteOr(VoiceParamDefaults.INDEX_RATE).coerceIn(0f, 1f),
            rmsMix = rmsMix.finiteOr(VoiceParamDefaults.RMS_MIX).coerceIn(0f, 1f),
            protect = protect.finiteOr(VoiceParamDefaults.PROTECT).coerceIn(0f, 0.5f),
        )

        fun from(config: NativeEngineConfig): LiveVoiceParams =
            clamped(config.pitchShift, config.indexRate, config.rmsMix, config.protect)
    }
}

/**
 * RVC change_rms 的流式实现：output *= rmsIn^(1-rate) · rmsOut^(rate-1)。
 *
 * 只在合成工作线程（synExec）上、交给 onOutput 之前调用；不进入 Oboe 回调线程，也不改变
 * 输出环的唯一写者。rate ≥ [BYPASS_AT] 时原样返回（直通快路径，零运算）。
 * 每 10 ms 一帧求 RMS，增益在帧中心之间线性插值，避免块内台阶噪声。
 */
object RmsEnvelopeMix {
    const val FRAME: Int = 480
    const val BYPASS_AT: Float = 0.999f
    const val MAX_GAIN: Float = 4f
    private const val EPS: Float = 1e-6f

    fun isBypass(rate: Float): Boolean = !rate.isFinite() || rate >= BYPASS_AT

    /**
     * 【声学 A4】本块播出的输出对应输入窗口里的哪段：窗口帧 T − XF_FR − block 到 T − XF_FR（左闭右开，与相位累进同一口径；
     * 窗口帧 j 对应 win48 从 j·UPP 起的 UPP 个采样，末尾 960 个采样只给 HuBERT 补感受野）。
     * 旧取法是 win48 末尾 block 个采样，比输出晚 XF_FR 帧 + 960 采样（标准档约 70ms），
     * 降低 rmsMix 时起音会「先压后冲」。返回 win48 内的起点采样。
     */
    fun emittedInputOffset(tFrames: Int, blockFrames: Int, xfFrames: Int, upp: Int): Int =
        ((tFrames - xfFrames - blockFrames) * upp).coerceAtLeast(0)

    /** [length] 个采样按 [frame] 分帧的帧数（末帧可不满）。 */
    fun frames(length: Int, frame: Int = FRAME): Int {
        require(frame > 0 && length >= 0)
        return (length + frame - 1) / frame
    }

    /** src[offset, offset+length) 的逐帧 RMS；末帧可不满。 */
    fun envelope(src: FloatArray, offset: Int, length: Int, frame: Int = FRAME): FloatArray =
        envelopeInto(src, offset, length, FloatArray(frames(length, frame)), frame)

    /** 审查 B07：同 [envelope]，写进调用方给的缓冲（长度须恰为帧数）并返回它；稳态零分配。 */
    fun envelopeInto(src: FloatArray, offset: Int, length: Int, out: FloatArray, frame: Int = FRAME): FloatArray {
        require(frame > 0) { "frame 须为正" }
        require(offset >= 0 && length >= 0 && offset + length <= src.size) { "envelope 越界" }
        val count = frames(length, frame)
        require(out.size == count) { "包络缓冲长度 ${out.size} != $count" }
        val env = out
        for (f in 0 until count) {
            val start = offset + f * frame
            val end = min(offset + length, start + frame)
            var acc = 0.0
            for (i in start until end) {
                val s = src[i].toDouble()
                acc += s * s
            }
            env[f] = sqrt(acc / max(1, end - start)).toFloat()
        }
        return env
    }

    /** 每帧增益：rmsIn^(1-rate) · rmsOut^(rate-1)，夹到 [0, MAX_GAIN]。 */
    fun gains(inputEnvelope: FloatArray, outputEnvelope: FloatArray, rate: Float): FloatArray {
        val r = rate.coerceIn(0f, 1f)
        val n = min(inputEnvelope.size, outputEnvelope.size)
        return FloatArray(n) { i ->
            val gin = max(inputEnvelope[i], EPS).toDouble().pow((1f - r).toDouble())
            val gout = max(outputEnvelope[i], EPS).toDouble().pow((r - 1f).toDouble())
            (gin * gout).toFloat().coerceIn(0f, MAX_GAIN)
        }
    }

    /** 原地混合并返回 [out]；直通或数据不足时不做任何改动。 */
    fun apply(out: FloatArray, inputEnvelope: FloatArray?, rate: Float, frame: Int = FRAME): FloatArray {
        if (isBypass(rate) || inputEnvelope == null || inputEnvelope.isEmpty() || out.isEmpty()) return out
        val g = gains(inputEnvelope, envelope(out, 0, out.size, frame), rate)
        if (g.isEmpty()) return out
        val half = frame / 2f
        for (s in out.indices) {
            val pos = (s - half) / frame
            val i0 = kotlin.math.floor(pos).toInt()
            val gain = when {
                i0 < 0 -> g[0]
                i0 >= g.size - 1 -> g[g.size - 1]
                else -> {
                    val t = pos - i0
                    g[i0] * (1f - t) + g[i0 + 1] * t
                }
            }
            out[s] *= gain
        }
        return out
    }
}
