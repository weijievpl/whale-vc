/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * 前端与解码按 AstraF0 的 mel.py、model.py 改写：https://github.com/KdaiP/AstraF0
 * （commit f1b4d62dc9e71cae825133b83aad1dfa58d81478，MIT，Copyright (c) 2026 AstraF0 contributors，全文见 THIRD_PARTY_NOTICES.md）。
 */
package com.rvc.app.nativeengine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * T-218：AstraF0 的固定接口，前端版本 astra-mel-v1。
 * 模型只收一窗 1.02 秒：`mel float32[1,128,103]` 进，`logits float32[1,103,360]` 出，频谱和解码都在端上做。
 */
internal object AstraF0 {
    const val INPUT = "mel"
    const val OUTPUT = "logits"
    const val SAMPLE_RATE = 16_000
    const val HOP = 160
    const val N_FFT = 1024
    const val MELS = 128
    const val FRAMES = 103
    const val BINS = Fcpe.N_CLASS
    const val THRESHOLD = 0.06f

    fun frames(samples: Int): Int = samples / HOP + 1
}

/**
 * 对数梅尔谱。和 [FcpeMel] 有三处不同，不能互相顶替：频带从 20 Hz 起、窗居中（两侧各镜像 512）、按「频带在前」铺。
 * 缓冲建好就不再分配；一个会话一份，不能两条线程同时用。
 * T-226 起平时由 C++ 算（[AstraFront]），这一份是对照，也是 C++ 用不了时的后备。
 */
internal class AstraMel {
    private val hann = DoubleArray(N) { 0.5 - 0.5 * cos(2.0 * PI * it / N) }
    private val bank = SlaneyBank(LOW_HZ)
    private val turns = NativeFft.twiddles(N)
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    private val one = DoubleArray(N / 2 + 1)
    private val other = DoubleArray(N / 2 + 1)

    /** [pcm] 是 16 kHz 单声道。第 m 个频带、第 j 帧写在 `out[m * stride + j]`，返回帧数；第 j 帧的中心在第 160j 个样本。 */
    fun logMel(pcm: FloatArray, out: FloatArray, stride: Int): Int {
        val total = AstraF0.frames(pcm.size)
        require(stride >= total && out.size >= AstraF0.MELS * stride) { "梅尔谱的位置不够：$total 帧" }
        var frame = 0
        while (frame < total) {
            // 两帧实数信号拼成一次复数变换，省一半。
            val pair = frame + 1 < total
            load(pcm, frame, re)
            if (pair) load(pcm, frame + 1, im) else im.fill(0.0)
            NativeFft.fft(re, im, turns)
            split()
            project(one, out, frame, stride)
            if (pair) project(other, out, frame + 1, stride)
            frame += 2
        }
        return total
    }

    private fun load(pcm: FloatArray, frame: Int, into: DoubleArray) {
        // 太短的先在后面补零到 513 个样本，再镜像。
        val n = max(pcm.size, N / 2 + 1)
        val from = frame * AstraF0.HOP - N / 2
        for (i in 0 until N) {
            val at = from + i
            val k = if (at < 0) -at else if (at >= n) 2 * (n - 1) - at else at
            into[i] = if (k in 0 until pcm.size) pcm[k] * hann[i] else 0.0
        }
    }

    private fun split() {
        for (k in 0..N / 2) {
            val m = (N - k) and (N - 1)
            val ar = (re[k] + re[m]) / 2
            val ai = (im[k] - im[m]) / 2
            val br = (im[k] + im[m]) / 2
            val bi = (re[m] - re[k]) / 2
            one[k] = sqrt(ar * ar + ai * ai + POWER_FLOOR)
            other[k] = sqrt(br * br + bi * bi + POWER_FLOOR)
        }
    }

    private fun project(magnitude: DoubleArray, out: FloatArray, frame: Int, stride: Int) {
        for (m in 0 until AstraF0.MELS) {
            val row = bank.weights[m]
            val first = bank.start[m]
            var sum = 0.0
            for (k in row.indices) sum += row[k] * magnitude[first + k]
            out[m * stride + frame] = ln(max(sum, MEL_FLOOR)).toFloat()
        }
    }

    private companion object {
        const val N = AstraF0.N_FFT
        const val LOW_HZ = 20.0
        const val POWER_FLOOR = 1e-6
        const val MEL_FLOOR = 1e-5
    }
}

/** 360 格打分 → 音高。每格只过一次 sigmoid；最高的那格左右各 4 格按概率加权，超出两头的不算。 */
internal object AstraDecode {
    private const val SIDE = 4
    private const val WEIGHT_FLOOR = 1e-8
    /** 再大的分数，变成单精度概率以后也分不出高低了。 */
    private const val SATURATED = 16f
    private const val NEAR = 0.5f

    /** [logits] 的第 [row] 行 → `hz[to]`（0 = 清音）和 `peak[to]`（最高那格的概率）。有一格不是正常数字就抛错。 */
    fun row(logits: FloatArray, row: Int, hz: FloatArray, peak: FloatArray, to: Int) {
        val o = row * AstraF0.BINS
        var top = Float.NEGATIVE_INFINITY
        for (i in 0 until AstraF0.BINS) {
            val v = logits[o + i]
            if (!v.isFinite()) throw IllegalStateException("AstraF0 第 $row 帧的输出无效")
            if (v > top) top = v
        }
        val q = sigmoid(top)
        peak[to] = q
        if (q <= AstraF0.THRESHOLD) {
            hz[to] = 0f
            return
        }
        // 概率一样高时取最低的那格。概率相等的，分数一定挨得很近，所以只算那几格。
        val near = min(top, SATURATED) - NEAR
        var best = 0
        while (logits[o + best] < near || sigmoid(logits[o + best]) != q) best++
        val cents = Fcpe.cents
        var sum = 0.0
        var weight = 0.0
        for (i in max(0, best - SIDE)..min(AstraF0.BINS - 1, best + SIDE)) {
            val p = sigmoid(logits[o + i]).toDouble()
            sum += p * cents[i]
            weight += p
        }
        hz[to] = (10.0 * 2.0.pow(sum / max(weight, WEIGHT_FLOOR) / 1200.0)).toFloat()
    }

    fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()
}

/** 跑一次模型：[AstraF0.MELS]×[AstraF0.FRAMES] 的谱进，[AstraF0.FRAMES]×[AstraF0.BINS] 的打分出。要么整窗写满，要么抛错。 */
internal fun interface AstraNet {
    fun run(mel: FloatArray, logits: FloatArray)
}

/** 前端、模型、解码串成一条。缓冲建好就不再分配；同一时间只许一条线程用。 */
internal class AstraPitch(private val front: AstraFront, private val net: AstraNet) : AutoCloseable {
    constructor(net: AstraNet) : this(AstraFront(), net)

    private val mel = FloatArray(AstraF0.MELS * AstraF0.FRAMES)
    private val logits = FloatArray(AstraF0.FRAMES * AstraF0.BINS)
    val hz = FloatArray(AstraF0.FRAMES)
    val peak = FloatArray(AstraF0.FRAMES)

    /**
     * 实时的一窗，正好 103 帧，结果在 [hz]、[peak] 里，返回的就是 [hz]。
     * 有一帧不对就整窗作废：不拿最后一帧去补，也不留上一窗的。
     */
    fun window(pcm: FloatArray): FloatArray {
        require(AstraF0.frames(pcm.size) == AstraF0.FRAMES) { "AstraF0 一窗要 ${AstraF0.FRAMES} 帧，来了 ${AstraF0.frames(pcm.size)} 帧" }
        front.logMel(pcm, mel, AstraF0.FRAMES)
        net.run(mel, logits)
        for (f in 0 until AstraF0.FRAMES) AstraDecode.row(logits, f, hz, peak, f)
        return hz
    }

    /**
     * 一整段录音（校准用）。谱先按整段算好，再一窗一窗喂；每窗只取中间 51 帧，两头各 26 帧只给模型当前后文，
     * 录音两端不够的重复最边上那一帧。帧号和原录音一一对应。
     */
    fun whole(pcm: FloatArray): FloatArray {
        val total = AstraF0.frames(pcm.size)
        val all = FloatArray(AstraF0.MELS * total)
        front.logMel(pcm, all, total)
        val out = FloatArray(total)
        val peaks = FloatArray(total)
        for (start in 0 until total step CORE) {
            for (c in 0 until AstraF0.FRAMES) {
                val j = (start - EDGE + c).coerceIn(0, total - 1)
                for (m in 0 until AstraF0.MELS) mel[m * AstraF0.FRAMES + c] = all[m * total + j]
            }
            net.run(mel, logits)
            // 只取中间的，两头也得是正常数字：有一格不对，这一窗就不可信。
            for (v in logits) if (!v.isFinite()) throw IllegalStateException("AstraF0 有一窗的输出无效")
            for (f in 0 until min(CORE, total - start)) AstraDecode.row(logits, EDGE + f, out, peaks, start + f)
        }
        return out
    }

    /** 频谱是谁算的，给报告看。 */
    fun spectrum(): String = front.verdict()

    /** 只放掉频谱那块内存，模型由开它的人关。 */
    override fun close() = front.close()

    companion object {
        const val EDGE = 26
        const val CORE = AstraF0.FRAMES - 2 * EDGE
    }
}

/** 装上之前真的算两遍：全零的一窗，和 200 Hz 带泛音的一窗。只看算不算得出、对声音有没有反应，不拿音高准不准卡人。 */
internal object AstraCheck {
    /** null = 能用。[heard] 是那段 200 Hz 听成了多少（中位，0 = 没听出音高），只记日志。 */
    fun problem(net: AstraNet, heard: (Float) -> Unit = {}): String? = AstraPitch(net).use { problem(it, heard) }

    private fun problem(pitch: AstraPitch, heard: (Float) -> Unit): String? {
        val quiet = runCatching { pitch.window(FloatArray(SAMPLES)); pitch.peak.copyOf() }
            .getOrElse { return "没有声音的一段算不出来：${it.message}" }
        val hz = runCatching { pitch.window(tone()).copyOf() }
            .getOrElse { return "有声音的一段算不出来：${it.message}" }
        if (quiet.indices.all { abs(quiet[it] - pitch.peak[it]) < SAME }) return "有没有声音，算出来都一样"
        hz.sort()
        heard(hz[hz.size / 2])
        return null
    }

    fun tone(): FloatArray = FloatArray(SAMPLES) { i ->
        var v = 0.0
        for (h in 1..8) v += sin(2 * PI * TONE_HZ * h * i / AstraF0.SAMPLE_RATE) / h
        (v * 0.15).toFloat()
    }

    const val TONE_HZ = 200.0
    const val SAMPLES = (AstraF0.FRAMES - 1) * AstraF0.HOP
    private const val SAME = 1e-4f
}
