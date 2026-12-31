/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 【声学 A5】按帧的检索比例与保护权重（纯 JVM，可单测；特征线程单写者，全部写进调用方给的缓冲，零分配）。
 *
 * 检索（index）在气声、换气、尾音这些低能量段会把训练集里最近的「音色碎片」硬贴上来，听起来是金属杂音；
 * 清辅音段则需要保护原特征才咬字清楚。规则：
 * - 低能量帧（比本窗口说话电平 p90 低 [LOW_ENERGY_DB] 以上）：检索比例 × [LOW_ENERGY_INDEX_FACTOR]；
 * - 清音帧：沿用用户的 protect（数值越小保护越强，0.5 = 关闭）；
 * - 清音且低能量（换气、气口、字间底噪）：保护拉满，完全用原特征。
 */
internal object FrameWeights {
    const val LOW_ENERGY_DB = -30f
    const val LOW_ENERGY_INDEX_FACTOR = 0.3f
    /** 绝对静音线（约 −70dBFS 的均方）：整窗都很轻时也按低能量处理。 */
    private const val SILENT_MEAN_SQUARE = 1e-7f

    /** 窗口帧 j 的均方能量（win 从 j·upp 起的 upp 个采样）。 */
    fun frameEnergies(win: FloatArray, frames: Int, upp: Int, out: FloatArray) {
        for (j in 0 until frames) {
            val start = j * upp
            val end = minOf(win.size, start + upp)
            var acc = 0.0
            for (i in start until end) acc += win[i].toDouble() * win[i]
            out[j] = if (end > start) (acc / (end - start)).toFloat() else 0f
        }
    }

    /** 低能量判定：低于本窗 p90 能量 [LOW_ENERGY_DB]，或低于绝对静音线。scratch 会被就地排序。 */
    fun lowEnergyMask(energies: FloatArray, frames: Int, scratch: FloatArray, out: BooleanArray) {
        System.arraycopy(energies, 0, scratch, 0, frames)
        java.util.Arrays.sort(scratch, 0, frames)
        val p90 = scratch[((frames - 1) * 9) / 10]
        val threshold = maxOf(p90 * DB_TO_POWER_LOW, SILENT_MEAN_SQUARE)
        for (j in 0 until frames) out[j] = energies[j] < threshold
    }

    /** 每个窗口帧的检索系数（乘在用户 indexRate 上）。 */
    fun indexFactors(lowEnergy: BooleanArray, frames: Int, out: FloatArray) {
        for (j in 0 until frames) out[j] = if (lowEnergy[j]) LOW_ENERGY_INDEX_FACTOR else 1f
    }

    /**
     * HuBERT 行（20ms）→ 系数：取映射到这一行的窗口帧里的最大值（与 packHubertPhone 的 start / 2 映射一致）。
     */
    fun rowFactor(frameFactors: FloatArray, frames: Int, rows: Int, row: Int): Float {
        val start = maxOf(0, 2 * rows - frames)
        var best = -1f
        for (k in 0..1) {
            val i = 2 * row + k - start
            if (i in 0 until frames && frameFactors[i] > best) best = frameFactors[i]
        }
        return if (best < 0f) 1f else best
    }

    /**
     * 保护权重：phone = raw + (phone − raw)·w。浊音 1；清音 = protect；清音且低能量 = 0（保护拉满）。
     * protect ≥ 0.5 表示用户关闭了保护，此时全部为 1。
     */
    fun protectWeights(f0: FloatArray, lowEnergy: BooleanArray, frames: Int, protect: Float, out: FloatArray) {
        val off = protect >= 0.5f
        val w = protect.coerceIn(0f, 0.5f)
        for (j in 0 until frames) {
            out[j] = when {
                off || f0[j] > 0f -> 1f
                lowEnergy[j] -> 0f
                else -> w
            }
        }
    }

    /** 【声学 D2】耳语 / 气声：清音、能量不低、连续至少 [WHISPER_MIN_FRAMES] 帧。 */
    const val WHISPER_MIN_FRAMES = 8

    fun whisperMask(f0: FloatArray, lowEnergy: BooleanArray, frames: Int, out: BooleanArray): Int {
        java.util.Arrays.fill(out, 0, frames, false)
        var marked = 0
        var i = 0
        while (i < frames) {
            if (f0[i] > 0f || lowEnergy[i]) { i++; continue }
            var e = i
            while (e < frames && f0[e] <= 0f && !lowEnergy[e]) e++
            if (e - i >= WHISPER_MIN_FRAMES) {
                for (k in i until e) out[k] = true
                marked += e - i
            }
            i = e
        }
        return marked
    }

    /** 与 NativeProtect.applyFlat 同口径的逐帧权重（浊音 1，清音 protect；protect ≥ 0.5 关闭保护）。 */
    fun flatWeights(f0: FloatArray, frames: Int, protect: Float, out: FloatArray) {
        val off = protect >= 0.5f
        val w = protect.coerceIn(0f, 0.5f)
        for (j in 0 until frames) out[j] = if (off || f0[j] > 0f) 1f else w
    }

    /** 【声学 D2】耳语 / 气声帧保护拉满、检索为 0（完全用原特征）。 */
    fun applyWhisper(whisper: BooleanArray, frames: Int, out: FloatArray) {
        for (j in 0 until frames) if (whisper[j]) out[j] = 0f
    }

    /** 【声学 D3】瞬态：帧能量比上一帧跳升 ≥ 6dB、且一阶差分能量占比（高频比）≥ 0.3。 */
    const val TRANSIENT_JUMP = 4f
    const val TRANSIENT_HF_RATIO = 0.3f
    /** 命中后保护 3 帧（30ms）。 */
    const val TRANSIENT_FRAMES = 3

    /**
     * 爆破音 / 清辅音瞬态：能量突增且宽带（高频比高）的帧，及其后共 [TRANSIENT_FRAMES] 帧。
     * 元音起音虽然也跳升，但能量集中在低频（高频比低），不算瞬态。返回命中次数。
     */
    fun transientMask(win: FloatArray, energies: FloatArray, lowEnergy: BooleanArray, frames: Int, upp: Int, out: BooleanArray): Int {
        java.util.Arrays.fill(out, 0, frames, false)
        var hits = 0
        for (j in 1 until frames) {
            if (lowEnergy[j]) continue
            val previous = maxOf(energies[j - 1], 1e-9f)
            if (energies[j] < previous * TRANSIENT_JUMP) continue
            val start = j * upp
            val end = minOf(win.size, start + upp)
            var diff = 0.0
            for (i in maxOf(start, 1) until end) {
                val d = win[i] - win[i - 1]
                diff += d.toDouble() * d
            }
            val hf = (diff / maxOf(1, end - start)) / (2.0 * energies[j] + 1e-12)
            if (hf < TRANSIENT_HF_RATIO) continue
            hits++
            for (k in j until minOf(frames, j + TRANSIENT_FRAMES)) out[k] = true
        }
        return hits
    }

    /** 瞬态帧保护拉满、检索为 0。 */
    fun applyTransient(mask: BooleanArray, frames: Int, out: FloatArray) {
        for (j in 0 until frames) if (mask[j]) out[j] = 0f
    }

    /** 10^(LOW_ENERGY_DB/10) */
    private const val DB_TO_POWER_LOW = 0.001f
}

/** 【声学 D2】语气保留计数（特征线程写、报告读）。 */
internal class ProsodyCounters {
    @Volatile var whisperFrames: Long = 0L
    /** 【声学 D3】瞬态保护命中次数。 */
    @Volatile var transients: Long = 0L
}

/**
 * T-116 P2-A3：本窗的耳语 / 瞬态掩码（特征线程独占，零分配）。只看声音与音高，和有没有检索索引无关：
 * 有原特征时用来调检索与保护，开了 C3 时用来让爆破与气声走干声。旧版只在有原特征时才算，
 * 没有索引（或检索率为 0）的角色开 C3 会把爆破当浊音做偏移。
 */
internal class SpeechMasks(private val frames: Int) {
    val whisper = BooleanArray(frames)
    val transient = BooleanArray(frames)

    fun update(
        prosody: Boolean,
        transientGuard: Boolean,
        f0: FloatArray,
        lowEnergy: BooleanArray,
        energies: FloatArray,
        win: FloatArray,
        upp: Int,
        counters: ProsodyCounters,
    ) {
        if (prosody) counters.whisperFrames += FrameWeights.whisperMask(f0, lowEnergy, frames, whisper)
        if (transientGuard) counters.transients += FrameWeights.transientMask(win, energies, lowEnergy, frames, upp, transient)
    }
}

/**
 * T-107 A3（Astra v0.9.6 规格 2C · C3）：共振峰偏移的逐帧清浊判定（特征线程，零分配，纯 JVM）。
 *
 * 只有「原始与精修 F0 都有声、能量有效、不是耳语 / 爆破、峰值置信度达标」的帧才允许湿声；
 * 置信度按 RMVPE / FCPE 各自的解码阈值标定双阈：进入 ≥ 1.5 倍且连续 2 帧，退出 ≤ 1 倍；
 * 没有置信度（未计算 / NaN）的帧一律走干声。结果写成每帧目标：1 浊音、0 清音 / 无效、−1 爆破（提前归零）。
 */
internal object FormantVoicing {
    const val PLOSIVE = -1f
    const val ENTER_RATIO = 1.5f
    const val ENTER_FRAMES = 2

    /**
     * @param start 本块第一个播出帧在窗口里的下标；写出 [count] 个帧（含前瞻帧）
     * @param confidence 逐帧峰值（null = 未计算 → 全干声）
     */
    fun targets(
        f0Refined: FloatArray,
        f0Raw: FloatArray,
        lowEnergy: BooleanArray?,
        whisper: BooleanArray?,
        transient: BooleanArray?,
        confidence: FloatArray?,
        threshold: Float,
        start: Int,
        count: Int,
        out: FloatArray,
    ): Int {
        // 四个一起比会临时建一个数组，分两次。
        val n = minOf(minOf(count, out.size), f0Refined.size - start, f0Raw.size - start).coerceAtLeast(0)
        val thr = if (threshold.isFinite() && threshold > 0f) threshold else 0.03f
        // 进入需要连续 ENTER_FRAMES 帧高置信：从窗口里本块之前的帧开始累计，不跨块存状态。
        var run = 0
        var voiced = false
        val from = (start - ENTER_FRAMES).coerceAtLeast(0)
        for (i in from until start + n) {
            // 不用 getOrNull：它把每个数都包成对象，每块要多出上百个。
            val c = if (confidence != null && i < confidence.size) confidence[i] else Float.NaN
            val basic = f0Refined[i] > 0f && f0Raw[i] > 0f &&
                lowEnergy?.getOrNull(i) != true && whisper?.getOrNull(i) != true && c.isFinite()
            if (!basic || c <= thr) {
                run = 0
                voiced = false
            } else {
                if (c >= thr * ENTER_RATIO) run++ else run = 0
                if (!voiced && run >= ENTER_FRAMES) voiced = true
            }
            if (i >= start) {
                out[i - start] = when {
                    transient?.getOrNull(i) == true -> PLOSIVE
                    voiced -> 1f
                    else -> 0f
                }
            }
        }
        return n
    }
}
