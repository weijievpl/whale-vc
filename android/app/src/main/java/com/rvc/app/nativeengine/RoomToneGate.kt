/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 认房间底噪（T-140 #13）。停顿里只剩风扇、空调这类平稳的声音时不跑模型：整块推理省下来，底噪也不会被变成怪声。
 *
 * 低于 −60 dBFS、或被尾音收口清成零的停顿，引擎本来就会跳过；底噪比说话低不到 28 dB 时那两道都不起作用，这里补上。
 * - 分两段听：低段（180–1500 Hz，元音在这里）和高段（2.5 kHz 以上，s、sh、气声在这里）。
 * - 学：连续 0.6 秒都平稳、又没有周期（不是长音、哼唱）才当它是底噪。比原来的底噪响一大截的，要平稳 3 秒才认，
 *   拖长的「嘘」不会被当成风扇。
 * - 跳过：往前至少 0.4 秒，每 10 ms 都不比底噪响、也没有周期。只要有一小段像人声，整块照常推理，所以不丢字头。
 * - 底噪变小就作废重学，免得把后面的轻声当成原来的底噪。
 *
 * 只看不改：音频原样进历史窗口，醒来那一块的前文是真实的。特征线程独占，零分配。
 */
internal class RoomToneGate(private val blockFrames: Int, aheadFrames: Int = 0) {
    init { require(blockFrames >= WINDOW / HOP && aheadFrames >= 0) }

    /** 这一块播出的声音，加上淡化和前瞻用到的那一点，都得是底噪。 */
    private val quietFrames = max(HOLD_FRAMES, blockFrames + NativeRvcEngine.XF_FR + aheadFrames)

    private val levelLow = DoubleArray(blockFrames)
    private val levelHigh = DoubleArray(blockFrames)
    /** 低段降到 8 kHz 后的样本，只给周期判断用。 */
    private val slow = DoubleArray(blockFrames * HOP / STEP)

    private var hp1 = 0.0
    private var hp2 = 0.0
    private var lowState = 0.0
    private var midState = 0.0
    private var lastLowEnergy = 0.0
    private var lastHighEnergy = 0.0

    /** 学到的底噪电平；没学到时为 NaN。 */
    private var roomLow = Double.NaN
    private var roomHigh = Double.NaN
    private var candidateLow = 0.0
    private var candidateHigh = 0.0
    private var steadyFrames = 0
    private var run = 0
    private var speech = START_SPEECH_DB

    val known: Boolean get() = !roomLow.isNaN()

    fun reset() {
        hp1 = 0.0
        hp2 = 0.0
        lowState = 0.0
        midState = 0.0
        lastLowEnergy = 0.0
        lastHighEnergy = 0.0
        forget()
        speech = START_SPEECH_DB
    }

    private fun forget() {
        roomLow = Double.NaN
        roomHigh = Double.NaN
        steadyFrames = 0
        run = 0
    }

    /** 每块都要调用一次，才跟得上房间的变化。[pcm] 末尾 [samples] 个是新的一块。返回 true = 这一块只有底噪，可以不推理。 */
    fun hear(pcm: FloatArray, samples: Int): Boolean {
        require(samples == blockFrames * HOP && samples <= pcm.size)
        var totalLow = 0.0
        var totalHigh = 0.0
        var peakLow = NOTHING_DB
        var peakHigh = NOTHING_DB
        var sounding = 0
        var at = pcm.size - samples
        for (frame in 0 until blockFrames) {
            var low = 0.0
            var high = 0.0
            for (k in 0 until HOP / STEP) {
                var sum = 0.0
                for (j in 0 until STEP) {
                    val x = pcm[at++].toDouble()
                    val y = B0 * x + hp1
                    hp1 = B1 * x - A1 * y + hp2
                    hp2 = B0 * x - A2 * y
                    lowState += LOW_SHARE * (y - lowState)
                    midState += MID_SHARE * (y - midState)
                    val top = y - midState
                    low += lowState * lowState
                    high += top * top
                    sum += lowState
                }
                slow[frame * (HOP / STEP) + k] = sum / STEP
            }
            levelLow[frame] = db((low + lastLowEnergy) / (2 * HOP))
            levelHigh[frame] = db((high + lastHighEnergy) / (2 * HOP))
            lastLowEnergy = low
            lastHighEnergy = high
            totalLow += low
            totalHigh += high
            peakLow = max(peakLow, levelLow[frame])
            peakHigh = max(peakHigh, levelHigh[frame])
            if (levelHigh[frame] > NOTHING_DB) sounding++
        }
        // 坏样本（NaN / 无穷大）会一直留在滤波器里：清掉重来，这一块照常推理。
        if (!(totalLow + totalHigh).isFinite()) {
            reset()
            return false
        }
        val meanLow = db(totalLow / samples)
        val meanHigh = db(totalHigh / samples)
        speech = max(max(peakLow, peakHigh), speech - SPEECH_FALL_DB * blockFrames)
        // 尾音收口会把停顿清成零：那几段没有房间的声音，不拿来学，也不当成「变安静了」。
        val steady = sounding == blockFrames && peakLow - meanLow <= STEADY_LOW_DB && peakHigh - meanHigh <= STEADY_HIGH_DB
        // 周期判断要多算一点，只在有可能是底噪时才做。
        val hum = (steady || within(peakLow, peakHigh)) && periodicity() > PERIODIC
        if (known && sounding >= HEARD_FRAMES && db(totalHigh / (sounding * HOP)) < roomHigh - DROPPED_DB) forget()
        if (steady && !hum) learn(meanLow, meanHigh) else steadyFrames = 0
        for (frame in 0 until blockFrames) run = if (!hum && within(levelLow[frame], levelHigh[frame])) run + 1 else 0
        if (sounding == blockFrames && !hum && within(peakLow, peakHigh)) {
            roomLow += (meanLow - roomLow) * (if (meanLow < roomLow) FALL_SHARE else RISE_SHARE)
            roomHigh += (meanHigh - roomHigh) * (if (meanHigh < roomHigh) FALL_SHARE else RISE_SHARE)
        }
        return run >= quietFrames
    }

    private fun within(low: Double, high: Double) = known && low <= roomLow + OVER_LOW_DB && high <= roomHigh + OVER_HIGH_DB

    private fun learn(low: Double, high: Double) {
        if (steadyFrames > 0 && abs(low - candidateLow) <= SAME_LOW_DB && abs(high - candidateHigh) <= SAME_HIGH_DB) {
            val share = blockFrames.toDouble() / (steadyFrames + blockFrames)
            candidateLow += (low - candidateLow) * share
            candidateHigh += (high - candidateHigh) * share
            steadyFrames += blockFrames
        } else {
            candidateLow = low
            candidateHigh = high
            steadyFrames = blockFrames
        }
        if (known && low <= roomLow + LOUDER_DB && high <= roomHigh + LOUDER_DB) return
        val confirm = when {
            known -> if (low <= roomLow + DRIFT_DB && high <= roomHigh + DRIFT_DB) CONFIRM_DRIFT else CONFIRM_LOUDER
            max(low, high) <= speech - CLEARLY_QUIET_DB -> CONFIRM
            else -> CONFIRM_NEAR_SPEECH
        }
        if (steadyFrames < confirm) return
        roomLow = candidateLow
        roomHigh = candidateHigh
        run = max(run, steadyFrames - blockFrames)
    }

    /** 每 60 ms 一段，55–500 Hz 里最强的归一化自相关：人声和哼唱在 0.6 以上，风声、雨声、风扇在 0.35 以下。 */
    private fun periodicity(): Double {
        val size = WINDOW / STEP
        var best = 0.0
        // 从块尾往前排：开口常在块尾，最后几十毫秒一定要听到；块头不够一段时，和后一段重叠。
        var to = slow.size
        while (to > 0) {
            val from = max(0, to - size)
            var mean = 0.0
            for (i in from until from + size) mean += slow[i]
            mean /= size
            // 两头的能量随位移一点点减掉，不用每个位移重算。
            var head = 0.0
            for (i in from until from + size) head += (slow[i] - mean) * (slow[i] - mean)
            var tail = head
            for (lag in 1..MAX_LAG) {
                val end = slow[from + size - lag] - mean
                val start = slow[from + lag - 1] - mean
                head -= end * end
                tail -= start * start
                if (lag < MIN_LAG) continue
                var dot = 0.0
                for (i in from until from + size - lag) dot += (slow[i] - mean) * (slow[i + lag] - mean)
                val scale = sqrt(max(head, 0.0) * max(tail, 0.0))
                if (scale > 1e-12) best = max(best, dot / scale)
            }
            to -= size
        }
        return best
    }

    private fun db(power: Double) = 10.0 * log10(power + 1e-12)

    companion object {
        const val HOP = 480
        private const val STEP = 6
        private const val WINDOW = 2_880
        private const val MIN_LAG = 16
        private const val MAX_LAG = 145

        /** 至少连续 0.4 秒都是底噪才跳过。 */
        const val HOLD_FRAMES = 40
        /** 一块里至少有 0.1 秒听得到房间，才判断它是不是变安静了。 */
        private const val HEARD_FRAMES = 10
        /** 一块之内，峰值不比均值高出这么多才算平稳。说话时高段至少高出 3.4 dB，平稳底噪不到 1 dB。 */
        private const val STEADY_LOW_DB = 4.0
        private const val STEADY_HIGH_DB = 2.0
        private const val OVER_LOW_DB = 4.5
        private const val OVER_HIGH_DB = 3.0
        private const val SAME_LOW_DB = 2.5
        private const val SAME_HIGH_DB = 1.5
        private const val PERIODIC = .45
        private const val LOUDER_DB = 3.0
        private const val DRIFT_DB = 8.0
        private const val DROPPED_DB = 4.0
        private const val CLEARLY_QUIET_DB = 20.0
        private const val NOTHING_DB = -100.0

        /** 平稳多久才认，单位是 10 ms 的帧。 */
        private const val CONFIRM = 60
        private const val CONFIRM_DRIFT = 90
        private const val CONFIRM_NEAR_SPEECH = 150
        private const val CONFIRM_LOUDER = 300

        private const val START_SPEECH_DB = -25.0
        private const val SPEECH_FALL_DB = .02
        private const val FALL_SHARE = .5
        private const val RISE_SHARE = .3

        private val W = 2 * PI * 180 / 48_000
        private val ALPHA = sin(W) / sqrt(2.0)
        private val B0 = (1 + cos(W)) / 2 / (1 + ALPHA)
        private val B1 = -(1 + cos(W)) / (1 + ALPHA)
        private val A1 = -2 * cos(W) / (1 + ALPHA)
        private val A2 = (1 - ALPHA) / (1 + ALPHA)
        private val LOW_SHARE = 1 - exp(-2 * PI * 1_500 / 48_000)
        private val MID_SHARE = 1 - exp(-2 * PI * 2_500 / 48_000)
    }
}
