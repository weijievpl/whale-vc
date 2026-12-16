/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.ResetRequest
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.tanh

/**
 * 【声学 A1】播放端拐点限幅器，替换恒开的 `0.95·tanh(x/0.95)`（纯 JVM，可单测）。
 *
 * 旧的 BgmSoftLimiter 对每个采样都做 tanh：−6dBFS 正弦就有约 2% 的谐波失真，峰值 0.8 时约 5%，
 * 响亮元音 / 大笑会带「沙砾感」，且同时作用于本地播放与注入。
 *
 * 新做法：
 * - 包络（起音 [ATTACK_MS] / 释放 [RELEASE_MS] 的峰值跟随）不超过 −3dBFS 时**逐位透明**（输出 == 输入）；
 * - 超过时按软拐点把包络电平映射到不超过 [KNEE_CEILING] 的电平，求出整段平滑的增益；
 * - 包络来不及跟上的瞬态（前几毫秒）由一级只在 [SAFETY_KNEE] 以上起作用的安全软拐点兜住，输出绝不超过 −1dBFS。
 *
 * 只由 rvc-playback 线程调用 [process]：零分配、无锁；会话重置走 [requestReset]，由播放线程在块边界应用。
 */
class PlaybackKneeLimiter(sampleRate: Int = 48_000) {
    private val attack = coefficient(ATTACK_MS, sampleRate)
    private val release = coefficient(RELEASE_MS, sampleRate)
    private var envelope = 0f
    private val reset = ResetRequest()

    /** 开发者 A/B 开关：关闭时 AudioMixBus 走旧的 tanh 全程软削。 */
    @Volatile var enabled: Boolean = true
        set(value) {
            field = value
            PlaybackLimiterStats.enabled = value
        }

    fun requestReset() = reset.request()

    /** 原地处理前 [length] 个采样。 */
    fun process(buffer: FloatArray, length: Int) {
        if (reset.consume()) {
            envelope = 0f
            PlaybackLimiterStats.clear()
        }
        val n = length.coerceIn(0, buffer.size)
        var env = envelope
        var minGain = 1f
        for (i in 0 until n) {
            val x = buffer[i]
            if (!x.isFinite()) {
                buffer[i] = 0f
                continue
            }
            val magnitude = abs(x)
            env = if (magnitude > env) magnitude + attack * (env - magnitude) else magnitude + release * (env - magnitude)
            var y = x
            if (env > THRESHOLD) {
                val gain = kneeLevel(env) / env
                y *= gain
                if (gain < minGain) minGain = gain
            }
            buffer[i] = safety(y)
        }
        envelope = env
        if (minGain < 1f) PlaybackLimiterStats.record(minGain)
    }

    companion object {
        /** −3dBFS：包络在它以下完全透明。 */
        const val THRESHOLD = 0.70794578f
        /** 稳态限幅后的电平上限（约 −1.5dBFS），给安全级留余量，稳态信号碰不到安全级。 */
        const val KNEE_CEILING = 0.84f
        /** 安全级只在样本超过它时才起作用（只有包络还没跟上的瞬态会走到这里）。 */
        const val SAFETY_KNEE = 0.87f
        /** −1dBFS：输出的绝对上限。 */
        const val CEILING = 0.89125094f
        const val ATTACK_MS = 5f
        const val RELEASE_MS = 80f

        /** 包络电平 → 限幅后的目标电平（阈值以下恒等，以上平滑趋近 [KNEE_CEILING]）。 */
        fun kneeLevel(level: Float): Float =
            if (level <= THRESHOLD) level
            else THRESHOLD + (KNEE_CEILING - THRESHOLD) * tanh((level - THRESHOLD) / (KNEE_CEILING - THRESHOLD))

        fun safety(sample: Float): Float {
            val magnitude = abs(sample)
            if (magnitude <= SAFETY_KNEE) return sample
            val limited = SAFETY_KNEE + (CEILING - SAFETY_KNEE) * tanh((magnitude - SAFETY_KNEE) / (CEILING - SAFETY_KNEE))
            return if (sample < 0f) -limited else limited
        }

        private fun coefficient(ms: Float, sampleRate: Int): Float =
            exp(-1.0 / (ms * 0.001 * sampleRate.coerceAtLeast(1))).toFloat()
    }
}

/** 【声学 A1】限幅统计（播放线程单写者；报告生成时读取）。 */
object PlaybackLimiterStats {
    @Volatile var enabled: Boolean = true
        internal set
    /** 发生过压缩的播放块数。 */
    @Volatile var limitedBlocks: Long = 0L
        private set
    /** 最大压缩量（dB，正数）。 */
    @Volatile var maxReductionDb: Float = 0f
        private set

    internal fun record(minGain: Float) {
        limitedBlocks += 1
        val db = -20f * log10(minGain.coerceIn(1e-6f, 1f))
        if (db > maxReductionDb) maxReductionDb = db
    }

    internal fun clear() {
        limitedBlocks = 0L
        maxReductionDb = 0f
    }

    fun summary(): String =
        if (!enabled) "关（对照：旧的全程 tanh 软削）"
        else "开 | 压缩块 $limitedBlocks | 最大压缩 ${String.format(java.util.Locale.US, "%.1f", maxReductionDb)} dB"
}
