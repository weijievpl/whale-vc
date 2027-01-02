/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.Prosody
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 五个音色参数的统一默认值（PR-D2a / P2-13，共振峰是 T-133 加的）。UI、ViewModel、预设与引擎都只引用这里。
 *  - rmsMix = 1：RVC rms_mix_rate 的“完全保留模型包络”，即默认不改变既有听感；
 *  - indexRate = 0.3：此前引擎实际一直写死使用的检索率；
 *  - protect = 0.33：RVC 官方口径，0.5 为关闭；
 *  - formantShift = 0：不动共振峰，合成输出逐点原样。
 */
object VoiceParamDefaults {
    const val PITCH: Float = 0f
    const val INDEX_RATE: Float = 0.3f
    const val RMS_MIX: Float = 1f
    const val PROTECT: Float = 0.33f
    const val FORMANT: Float = 0f
    /** 音调的量程：±24 半音。低沉男声对准女声常常要十三四个半音，滑杆够不着就拖不回来。 */
    const val PITCH_LIMIT: Float = 24f
    /** 共振峰滑杆的量程：±2 半音。再大就不像人声了。 */
    const val FORMANT_LIMIT: Float = 2f
}

/** 实时参数快照：不可变；引擎每块开头读一次引用，块内不会被改到一半。 */
data class LiveVoiceParams(
    val pitchShift: Float,
    val indexRate: Float,
    val rmsMix: Float,
    val protect: Float,
    /** T-133：共振峰偏移（半音），与音高无关；没有音高的模型同样有效。 */
    val formantShift: Float = VoiceParamDefaults.FORMANT,
    /** T-217：语调活力 0–100，见 [com.rvc.app.audio.VitalityCurve]；0 = 关。 */
    val vitality: Int = 0,
    /** T-217：[formantShift] 就是最终的量，C3 不再按移调往上叠。 */
    val formantExact: Boolean = false,
    /** T-236：韵律的细杆；默认什么都不动。 */
    val prosody: Prosody = Prosody.PLAIN,
    /** T-236：这个音色用哪个音高算法。换模型要加载，由引擎在两块之间换，不算在逐块的参数里。 */
    val pitchBy: PitchBy = PitchBy.INHERIT,
) {
    /** 这一块真正要偏移多少半音。[auto] = 开发者开关 C3 开着。 */
    fun formant(auto: Boolean): Float =
        formantShift + if (auto && !formantExact) com.rvc.app.audio.FormantShifter.autoShiftSt(pitchShift) else 0f

    companion object {
        private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

        fun clamped(
            pitchShift: Float,
            indexRate: Float,
            rmsMix: Float,
            protect: Float,
            formantShift: Float = VoiceParamDefaults.FORMANT,
            vitality: Int = 0,
            formantExact: Boolean = false,
            prosody: Prosody = Prosody.PLAIN,
            pitchBy: PitchBy = PitchBy.INHERIT,
        ): LiveVoiceParams = LiveVoiceParams(
            pitchShift = pitchShift.finiteOr(VoiceParamDefaults.PITCH).coerceIn(-VoiceParamDefaults.PITCH_LIMIT, VoiceParamDefaults.PITCH_LIMIT),
            indexRate = indexRate.finiteOr(VoiceParamDefaults.INDEX_RATE).coerceIn(0f, 1f),
            rmsMix = rmsMix.finiteOr(VoiceParamDefaults.RMS_MIX).coerceIn(0f, 1f),
            protect = protect.finiteOr(VoiceParamDefaults.PROTECT).coerceIn(0f, 0.5f),
            formantShift = formantShift.finiteOr(VoiceParamDefaults.FORMANT).coerceIn(-VoiceParamDefaults.FORMANT_LIMIT, VoiceParamDefaults.FORMANT_LIMIT),
            vitality = vitality.coerceIn(0, com.rvc.app.audio.VitalityCurve.FULL),
            formantExact = formantExact,
            prosody = prosody.clamped(),
            pitchBy = pitchBy,
        )

        fun from(config: NativeEngineConfig): LiveVoiceParams =
            clamped(config.pitchShift, config.indexRate, config.rmsMix, config.protect, config.formantShift, config.vitality, config.formantExact, config.prosody, config.pitchBy)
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
     * 降低 rmsMix 时起音会「先压后冲」。返回 win48 内的起点采样。档位在末尾多解的帧（Tier.ahead）一并算进 [xfFrames]。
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
        // T-122：逐样本部分优先整块交给 C++（逐位一致），没启用或被拒时照常往下算；本文件另两处同理。
        if (count > 0 && WhaleHotPath.frameRms(src, offset, length, frame, out) != WhaleHotPath.REJECTED) return out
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
    fun gains(inputEnvelope: FloatArray, outputEnvelope: FloatArray, rate: Float): FloatArray =
        FloatArray(min(inputEnvelope.size, outputEnvelope.size)).also { gainsInto(inputEnvelope, outputEnvelope, rate, it) }

    /** T-107 A2：同 [gains]，写进调用方缓冲（长度 ≥ 帧数），返回有效帧数；稳态零分配。 */
    fun gainsInto(inputEnvelope: FloatArray, outputEnvelope: FloatArray, rate: Float, out: FloatArray): Int {
        val r = rate.coerceIn(0f, 1f)
        val n = min(inputEnvelope.size, outputEnvelope.size)
        require(out.size >= n) { "增益缓冲不足：${out.size} < $n" }
        for (i in 0 until n) {
            val gin = max(inputEnvelope[i], EPS).toDouble().pow((1f - r).toDouble())
            val gout = max(outputEnvelope[i], EPS).toDouble().pow((r - 1f).toDouble())
            out[i] = (gin * gout).toFloat().coerceIn(0f, MAX_GAIN)
        }
        return n
    }

    /** 原地混合并返回 [out]；直通或数据不足时不做任何改动。 */
    fun apply(out: FloatArray, inputEnvelope: FloatArray?, rate: Float, frame: Int = FRAME): FloatArray {
        if (isBypass(rate) || inputEnvelope == null || inputEnvelope.isEmpty() || out.isEmpty()) return out
        val count = frames(out.size, frame)
        return applyWith(out, inputEnvelope, rate, FloatArray(count), FloatArray(count), frame)
    }

    /**
     * T-107 A2：与 [apply] 逐点相同，但输出包络与增益写进合成线程自有的缓冲（长度 ≥ 帧数），每块零分配。
     */
    fun applyWith(out: FloatArray, inputEnvelope: FloatArray?, rate: Float, outEnvScratch: FloatArray, gainScratch: FloatArray, frame: Int = FRAME): FloatArray {
        if (isBypass(rate) || inputEnvelope == null || inputEnvelope.isEmpty() || out.isEmpty()) return out
        val count = frames(out.size, frame)
        require(outEnvScratch.size >= count && gainScratch.size >= count) { "包络缓冲不足" }
        val outEnv = if (outEnvScratch.size == count) outEnvScratch else outEnvScratch.copyOf(count)
        envelopeInto(out, 0, out.size, outEnv, frame)
        val n = gainsInto(inputEnvelope, outEnv, rate, gainScratch)
        if (n == 0) return out
        val g = gainScratch
        if (WhaleHotPath.frameGains(out, g, n, frame) != WhaleHotPath.REJECTED) return out
        val half = frame / 2f
        for (s in out.indices) {
            val pos = (s - half) / frame
            val i0 = kotlin.math.floor(pos).toInt()
            val gain = when {
                i0 < 0 -> g[0]
                i0 >= n - 1 -> g[n - 1]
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

/**
 * T-107 A2（Astra v0.9.6 规格 2C · A4）：D1 的动态 rmsMix 只在 A4 对齐开启时、按帧、单向（只往直通方向）
 * 有限地叠到用户值上：rEff = r0 + clamp(rD1 − r0, 0, min(0.10, max(0, 0.65 − r0)))。
 * r0 高于 0.65 不往下拉；用户直通（≥ 0.999）优先；非有限值按用户值。
 */
object EnvelopeRate {
    const val MAX_PULL = 0.10f
    const val CEILING = 0.65f

    fun effective(r0: Float, rD1: Float, aligned: Boolean): Float {
        val user = if (r0.isFinite()) r0.coerceIn(0f, 1f) else 1f
        if (!aligned || RmsEnvelopeMix.isBypass(user) || !rD1.isFinite()) return user
        val room = min(MAX_PULL, max(0f, CEILING - user))
        return user + (rD1 - user).coerceIn(0f, room)
    }
}

/**
 * T-107 A2（规格 2C · A4 第三条）：实验的 dB 域平滑包络增益，合成线程单写者，稳态零分配。
 *
 * 每 10 ms 帧以 `(1 − rEff)·(Lin − Lout)` 为目标，限 [MIN_DB, MAX_DB]；压低用 30 ms、抬高用 180 ms 一阶平滑，
 * 每帧最多变 0.5 dB；块间保留末值并插值到样本。输入无声 / 非有限 / 近零分母不追增益（目标 0 dB）；
 * 复位后从 0 dB 接入；用户直通（rEff 全 ≥ 0.999）时逐点原样返回。
 */
class SmoothedEnvelopeGain(private val frame: Int = RmsEnvelopeMix.FRAME, maxFrames: Int) {
    private val outEnv = FloatArray(maxFrames)
    private val frameDb = FloatArray(maxFrames)
    /** 上一帧（跨块）的增益，dB。 */
    var lastDb = 0f
        private set
    /** 上一块所属的生成器会话序号：换了角色就从 0 dB 重新接入。 */
    private var owner = NO_OWNER

    fun reset() { lastDb = 0f }

    /**
     * T-116 P2-A2：合成线程每块调一次，三种情况都从 0 dB 重新接入，不带着旧增益跳一下：
     * 换了角色（[roleSerial] 变了）、这一块走旁路（[rates] 为 null 或全部直通）、静音块（调用方直接 [reset]）。
     * @return true = 本块已由平滑增益处理；false = 旁路，由调用方走普通混合。
     */
    fun applyBlock(out: FloatArray, inputEnvelope: FloatArray?, rates: FloatArray?, roleSerial: Long): Boolean {
        if (roleSerial != owner) {
            owner = roleSerial
            reset()
        }
        if (rates == null) {
            reset()
            return false
        }
        apply(out, inputEnvelope, rates)
        return true
    }

    /**
     * @param rates 本块逐帧 rEff（长度 ≥ 帧数）
     */
    fun apply(out: FloatArray, inputEnvelope: FloatArray?, rates: FloatArray): FloatArray {
        val count = RmsEnvelopeMix.frames(out.size, frame)
        if (inputEnvelope == null || out.isEmpty()) {
            reset()
            return out
        }
        require(count <= frameDb.size && rates.size >= count) { "包络帧数超出预分配" }
        var allBypass = true
        for (f in 0 until count) if (!RmsEnvelopeMix.isBypass(rates[f])) { allBypass = false; break }
        if (allBypass) {
            reset()
            return out
        }
        val env = if (outEnv.size == count) outEnv else outEnv.copyOf(count)
        RmsEnvelopeMix.envelopeInto(out, 0, out.size, env, frame)
        var db = lastDb
        for (f in 0 until count) {
            val lin = inputEnvelope.getOrElse(f) { 0f }
            val lout = env[f]
            val r = rates[f]
            val target = if (RmsEnvelopeMix.isBypass(r) || !lin.isFinite() || !lout.isFinite() || lin < SILENCE || lout < SILENCE) {
                0f
            } else {
                ((1f - r.coerceIn(0f, 1f)) * (toDb(lin) - toDb(lout))).coerceIn(MIN_DB, MAX_DB)
            }
            val alpha = if (target < db) ATTACK_ALPHA else RELEASE_ALPHA
            val step = (alpha * (target - db)).coerceIn(-MAX_STEP_DB, MAX_STEP_DB)
            db += step
            frameDb[f] = db
        }
        if (WhaleHotPath.decibelRamp(out, frameDb, count, frame, lastDb) == WhaleHotPath.REJECTED) {
            ramp(out, frameDb, count, frame, lastDb)
        }
        lastDb = db
        return out
    }

    companion object {
        private const val NO_OWNER = Long.MIN_VALUE
        const val MIN_DB = -6f
        const val MAX_DB = 3f
        const val ATTACK_MS = 30f
        const val RELEASE_MS = 180f
        const val MAX_STEP_DB = 0.5f
        /** 约 −72 dBFS：再低视为无声，不追增益。 */
        const val SILENCE = 2.5e-4f
        private const val FRAME_S = 0.01
        val ATTACK_ALPHA = (1.0 - kotlin.math.exp(-FRAME_S / (ATTACK_MS / 1000.0))).toFloat()
        val RELEASE_ALPHA = (1.0 - kotlin.math.exp(-FRAME_S / (RELEASE_MS / 1000.0))).toFloat()

        /** 逐样本增益（参考实现）：每帧从上一帧末值线性（dB 域）走到本帧值，块间连续、无台阶。 */
        internal fun ramp(out: FloatArray, frameDb: FloatArray, count: Int, frame: Int, previousDb: Float) {
            var prev = previousDb
            for (f in 0 until count) {
                val start = f * frame
                val end = min(out.size, start + frame)
                val next = frameDb[f]
                val len = (end - start).coerceAtLeast(1)
                for (s in start until end) {
                    val t = (s - start + 1).toFloat() / len
                    out[s] *= fromDb(prev + (next - prev) * t)
                }
                prev = next
            }
        }

        private fun toDb(v: Float): Float = 20f * kotlin.math.log10(max(v, 1e-9f))
        private fun fromDb(db: Float): Float = 10f.pow(db / 20f)
    }
}
