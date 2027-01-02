/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.BusHomeCopy
import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.RackGuidePolicy
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** 一整套调法：当前音色的五项参数，加整台机架。[pitch] 为 null 表示模型没有音高，移调不用动。 */
internal data class Tuning(
    val pitch: Int?,
    val index: Float,
    val protect: Float,
    val rms: Float,
    val formant: Float,
    val rack: EchidnaRack.Params,
    /** T-217：[formant] 就是最终的量，开发者开关「按移调自动补偿」不再往上叠。点了推荐或档位的都是。 */
    val formantExact: Boolean = false,
    /** T-217：语调活力 0–100；null = 套用时不动它。 */
    val vitality: Int? = null,
    /** T-236：AI 另外调的细处；整套换的时候没有就是没有。 */
    val pro: VoicePro = VoicePro.NONE,
) {
    /** 真正移多少半音，带着零头。 */
    val tone: Float get() = (pitch ?: 0) + pro.cents / 100f

    /** 套用之前就能看见的三个数。 */
    fun line(): String = listOfNotNull(
        pitch?.let { "移调 ${BusHomeCopy.signed(it)}" },
        "共振峰 ${BusHomeCopy.signedHundredths(formant)}",
        if (rack.gateOn) "噪声门 ${rack.gateThresholdDb.roundToInt()} dB" else "噪声门关",
    ).joinToString(" · ")
}

/**
 * 3 秒调参建议（T-135）：先安静一秒，再念三秒，算出移调、共振峰、噪声门门限和三种风味的整套参数。
 *
 * 门限不靠猜：照着机架里那扇门的包络（起音即时、40 ms 回落）看它在没人说话时会听到多高，开门线就定在那上面。
 * 底噪离说话声太近时，门只会切掉轻声，那就不开，直说原因。
 * 共振峰和三种风味是经验值，不是量出来的：点了才写入，也能撤回。
 */
internal object TuningAdvisor {
    /** 要念的那一段有多长。 */
    const val TALK_SECONDS = 3

    /** 门听到的房间和说话声，单位 dBFS。 */
    data class Hearing(
        /** 没人说话时的电平。 */
        val noiseDb: Float,
        val speechDb: Float,
        /** 门限要定在这里，安静时才不会自己打开。 */
        val openDb: Float,
        /** 底噪是一下一下的：敲键盘、关门。 */
        val bursty: Boolean,
    )

    enum class Verdict {
        /** 没量到，或者没听清说话。 */
        UNKNOWN,
        QUIET,
        /** 尾音收口已经把停顿收成静音。 */
        TAILS_CUT,
        OPEN,
        TOO_LOUD,
    }

    /** [aiDenoise] = 量的时候 AI 降噪开着：再叫人去开它就没有意义了。 */
    data class Gate(val verdict: Verdict, val thresholdDb: Float, val bursty: Boolean = false, val aiDenoise: Boolean = false) {
        val open: Boolean get() = verdict == Verdict.OPEN

        fun value(): String = when (verdict) {
            Verdict.OPEN -> "${thresholdDb.roundToInt()} dB"
            Verdict.QUIET, Verdict.TAILS_CUT -> "不用开"
            Verdict.TOO_LOUD -> "不建议开"
            Verdict.UNKNOWN -> "先不开"
        }

        fun reason(): String = when (verdict) {
            Verdict.OPEN -> if (bursty) "敲击声也在门限以下" else "底噪在门限以下，停顿时关得住"
            Verdict.QUIET -> "房间够安静"
            Verdict.TAILS_CUT -> "停顿里的底噪，尾音收口已经收掉了"
            Verdict.TOO_LOUD -> if (aiDenoise) "底噪离说话声太近，会切掉轻声" else "底噪离说话声太近，先把降噪调到 AI"
            Verdict.UNKNOWN -> "没量到房间底噪"
        }
    }

    enum class Flavor(
        val title: String,
        val note: String,
        /** 名字旁边的标记：不知道选哪个就选它。 */
        val badge: String? = null,
    ) {
        LIVELY("活人感", "适合日常聊天，保留气声和轻重", "通用推荐"),
        BRIGHT("偏亮", "声道细一点，提亮的同时收住齿音"),
        SINGING("唱歌", "只移整八度，跟伴奏不跑调；噪声门关掉，长音不断"),
    }

    class Advice(val userHz: Float, val hearing: Hearing?, val gate: Gate, val tunings: Map<Flavor, Tuning>)

    /**
     * 听一段 48 kHz 录音：前 [quiet] 个样本没人说话，后面在念词。录音要先过一遍实时变声的降噪，门听到的就是那个。
     * 听不出说话声时返回 null。
     */
    fun listen(heard: FloatArray, quiet: Int): Hearing? {
        val low = lowCut(heard)
        val talk = levels(low, quiet, low.size).apply { sort() }
        if (talk.isEmpty()) return null
        val voiced = talk.filter { it > max(SILENT_DB, talk.last() - VOICE_SPAN_DB) }
        if (voiced.size < MIN_VOICED) return null
        val speech = voiced[voiced.size / 2]
        val pauses = talk[(talk.size - 1) / 20]
        val room = levels(low, SETTLE, quiet)
        if (room.isEmpty() || longestRun(room, pauses + TALKING_DB) >= TALKING_FRAMES) {
            // 还没轮到就开口了：那一秒不能算房间，改用说话中间最静的停顿。停顿里混着尾音，门限多留一点。
            return Hearing(pauses, speech, pauses + PAUSE_HEADROOM_DB, bursty = false)
        }
        val heights = gateHeights(low, SETTLE, quiet).apply { sort() }
        val top = heights.last()
        val middle = heights[heights.size / 2]
        room.sort()
        return Hearing(room[room.size / 2], speech, max(top + 2f, middle + 8f), bursty = top - middle > BURST_DB)
    }

    /** [tailsCut] = 尾音收口开着：平稳底噪比说话低 30 dB 以上时，停顿已经是静音，不用再加一道门。 */
    fun gate(heard: Hearing?, tailsCut: Boolean, aiDenoise: Boolean = false): Gate {
        if (heard == null) return Gate(Verdict.UNKNOWN, EchidnaRack.Params().gateThresholdDb)
        val verdict = when {
            heard.noiseDb <= QUIET_DB && heard.openDb <= QUIET_OPEN_DB -> Verdict.QUIET
            tailsCut && !heard.bursty && heard.speechDb - heard.noiseDb >= TAILS_DB -> Verdict.TAILS_CUT
            heard.openDb <= min(heard.speechDb - CLEAR_DB, MAX_GATE_DB) -> Verdict.OPEN
            else -> Verdict.TOO_LOUD
        }
        // 门没开也把算出来的门限写进去：以后自己打开时，起点就是对的。
        val threshold = heard.openDb.coerceIn(MIN_GATE_DB, MAX_GATE_DB).roundToInt().toFloat()
        return Gate(verdict, threshold, heard.bursty, aiDenoise)
    }

    fun advise(
        hearing: Hearing?,
        userHz: Float,
        targetHz: Float,
        kind: ModelVoiceCard.Kind,
        pitched: Boolean,
        tailsCut: Boolean,
        aiDenoise: Boolean,
    ): Advice {
        val pitch = if (pitched) RackGuidePolicy.pitchToward(userHz, targetHz) else null
        val gate = gate(hearing, tailsCut, aiDenoise)
        return Advice(userHz, hearing, gate, Flavor.entries.associateWith { tuning(it, pitch, targetHz, kind, gate) })
    }

    /** 移调越大，原声的口腔痕迹越容易漏出来，声道跟着挪一点：每 12 半音约 0.6，5 半音以内不动。 */
    fun formantFor(pitch: Int?): Float {
        if (pitch == null || abs(pitch) < 5) return 0f
        val tenths = min((abs(pitch) * 0.5f).roundToInt(), 6)
        return (if (pitch < 0) -tenths else tenths) / 10f
    }

    /** 唱歌只移整八度，移别的就跟伴奏不在一个调上了。 */
    fun singingPitch(pitch: Int?): Int? = when {
        pitch == null -> null
        pitch >= 6 -> 12
        pitch <= -6 -> -12
        else -> 0
    }

    private fun tuning(flavor: Flavor, pitch: Int?, targetHz: Float, kind: ModelVoiceCard.Kind, gate: Gate): Tuning {
        val card = ModelVoiceCard.defaultsAt(kind, pitch)
        val doors = EchidnaRack.Params(gateOn = gate.open, gateThresholdDb = gate.thresholdDb)
        return when (flavor) {
            Flavor.LIVELY -> Tuning(
                pitch, hundredths(card.indexRate * 0.6f), min(card.protect, 0.25f), min(card.rmsMix, 0.25f), formantFor(pitch), doors, formantExact = true,
            )
            Flavor.BRIGHT -> {
                val bright = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.M2F }.params
                Tuning(
                    pitch, max(card.indexRate, 0.30f), card.protect, card.rmsMix, formantFor(pitch) + 0.4f,
                    // 目标是低音色时，高通不能切到它自己的基频。
                    bright.copy(
                        highpassHz = if (targetHz >= FEMALE_HZ) bright.highpassHz else doors.highpassHz,
                        gateOn = doors.gateOn, gateThresholdDb = doors.gateThresholdDb,
                    ),
                    formantExact = true,
                )
            }
            Flavor.SINGING -> {
                val octave = singingPitch(pitch)
                val song = ModelVoiceCard.defaultsAt(kind, octave)
                Tuning(
                    octave, min(song.indexRate, 0.40f), song.protect, min(song.rmsMix, 0.25f), formantFor(octave),
                    doors.copy(
                        gateOn = false,
                        compOn = true, compThresholdDb = -22f, compRatio = 2f, compMakeupDb = 1.5f,
                        reverbOn = true, reverbWetPercent = 10f,
                    ),
                    formantExact = true,
                )
            }
        }
    }

    private fun hundredths(v: Float) = (v * 100f).roundToInt() / 100f

    /** 机架前级的高通，和 whale_dsp_rack.hpp 的 makeHighpass 同一套系数。 */
    private fun lowCut(x: FloatArray): FloatArray {
        val w = 2 * PI * EchidnaRack.PRE_HIGHPASS_MAX_HZ / RATE
        val alpha = sin(w) / sqrt(2.0)
        val a0 = 1 + alpha
        val b0 = (1 + cos(w)) / 2 / a0
        val a1 = -2 * cos(w) / a0
        val a2 = (1 - alpha) / a0
        var s1 = 0.0
        var s2 = 0.0
        return FloatArray(x.size) {
            val v = x[it].toDouble()
            val y = b0 * v + s1
            s1 = -2 * b0 * v - a1 * y + s2
            s2 = b0 * v - a2 * y
            y.toFloat()
        }
    }

    /** 每 20 ms 一个电平。 */
    private fun levels(x: FloatArray, from: Int, to: Int): FloatArray = FloatArray(max(0, to - from) / FRAME) { f ->
        var sum = 0.0
        for (i in from + f * FRAME until from + (f + 1) * FRAME) sum += x[i].toDouble() * x[i]
        db(sqrt(sum / FRAME))
    }

    /** 噪声门的包络每 1 ms 最高到哪里。 */
    private fun gateHeights(x: FloatArray, from: Int, to: Int): FloatArray {
        val fall = exp(-1.0 / (0.04 * RATE))
        var envelope = 0.0
        var at = from
        return FloatArray((to - from) / MILLI) {
            var top = 0.0
            repeat(MILLI) {
                val v = abs(x[at++].toDouble())
                envelope = if (v >= envelope) v else v + fall * (envelope - v)
                top = max(top, envelope)
            }
            db(top)
        }
    }

    private fun longestRun(levels: FloatArray, above: Float): Int {
        var run = 0
        var best = 0
        for (v in levels) {
            run = if (v > above) run + 1 else 0
            best = max(best, run)
        }
        return best
    }

    private fun db(v: Double): Float = (20 * log10(v + 1e-9)).toFloat()

    private const val RATE = 48_000
    private const val MILLI = RATE / 1000
    private const val FRAME = 20 * MILLI
    /** 麦克风刚打开的四分之一秒不算：有的手机头几十毫秒是静音或渐入。 */
    private const val SETTLE = RATE / 4

    private const val SILENT_DB = -55f
    private const val VOICE_SPAN_DB = 30f
    /** 至少 0.3 秒有声音才算听清。 */
    private const val MIN_VOICED = 15
    /** 连着 120 ms 比停顿高 12 dB，就是有人在说话，不是房间。 */
    private const val TALKING_DB = 12f
    private const val TALKING_FRAMES = 6
    private const val PAUSE_HEADROOM_DB = 19f
    private const val BURST_DB = 8f

    private const val QUIET_DB = -60f
    private const val QUIET_OPEN_DB = -42f
    private const val TAILS_DB = 30f
    private const val CLEAR_DB = 2f
    private const val MIN_GATE_DB = -60f
    private const val MAX_GATE_DB = -20f
    private const val FEMALE_HZ = 180f
}
