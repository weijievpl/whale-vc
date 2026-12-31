/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.nativeengine.LiveDecimator

/**
 * T-220：7 秒录音 → 一份本人的声纹（纯 JVM）。每 1.5 秒一窗、每半秒一窗，共 12 窗；挑出说话够多、够清楚的，
 * 去掉和大家不像的，剩下的按说了多少话加权平均。够不够格都在这里定，不够就说清楚该怎么重录。
 */
internal object OwnerEnroll {
    /** 前 5 秒照平常说，后 2 秒轻声说。 */
    const val NATURAL_SECONDS = 5
    const val SOFT_SECONDS = 2
    const val SECONDS = NATURAL_SECONDS + SOFT_SECONDS
    const val SAMPLES = SECONDS * 48_000

    private const val WINDOWS = 12
    /** 半秒有几拍。 */
    private const val HOP_FRAMES = 25
    private const val LEAST_SPEECH_FRAMES = 225
    private const val LEAST_WINDOW_FRAMES = 45
    private const val MOST_CLIPPED = 0.005f
    private const val LEAST_MARGIN_DB = 10f
    /** 没人说话时就有这么响，多半是周围太吵。 */
    private const val LOUD_ROOM_DB = -45f
    private const val LEAST_KEPT = 6
    private const val LEAST_KEPT_SHARE = 0.75f
    /** 做好的声纹要比「算同一个人」再像一点，平时才认得出来。 */
    private const val SPARE = 0.06f

    sealed interface Result
    class Ready(val centre: FloatArray, val kept: Int, val candidates: Int) : Result
    class Again(val why: String) : Result

    /** [room] 是开口之前听的房间，[talk] 正好 7 秒，都是 48 kHz。[same] = 像到什么程度算同一个人。两段录音由调用方擦掉。 */
    fun of(room: FloatArray, talk: FloatArray, print: VoicePrint, same: Float): Result {
        require(talk.size == SAMPLES) { "录音长度不对：${talk.size}" }
        val meter = SpeechMeter()
        val floor = roomDb(room)
        if (floor != null) meter.knowFloor(floor)
        val loudRoom = floor != null && floor > LOUD_ROOM_DB
        val usable = BooleanArray(WINDOWS)
        val share = FloatArray(WINDOWS)
        var spoken = 0
        var clipped = 0f
        val frames = SAMPLES / SpeechMeter.FRAME
        for (f in 0 until frames) {
            meter.frame(talk, f * SpeechMeter.FRAME)
            if (meter.speaking) spoken++
            val ended = f + 1 - SpeechMeter.WINDOW
            if (ended < 0 || ended % HOP_FRAMES != 0) continue
            val w = ended / HOP_FRAMES
            clipped = maxOf(clipped, meter.clippedShare())
            usable[w] = meter.marginDb() >= LEAST_MARGIN_DB && meter.activeFrames() >= LEAST_WINDOW_FRAMES
            share[w] = meter.activeFrames().toFloat() / SpeechMeter.WINDOW
        }
        if (clipped >= MOST_CLIPPED) return Again("声音太大，录破了。离麦克风远一点再录一次")
        if (spoken < LEAST_SPEECH_FRAMES) return Again(if (loudRoom) NOISY else "说话的时间不够。照着念，念完接着再念，直到录完")

        val prints = Array(WINDOWS) { FloatArray(VoicePrint.SIZE) }
        var pcm16: FloatArray? = null
        val centre = FloatArray(VoicePrint.SIZE)
        var done = false
        try {
            val low = LiveDecimator().process(talk).also { pcm16 = it }
            for (w in 0 until WINDOWS) if (usable[w]) usable[w] = print.of(low, w * KaldiFbank.RATE / 2, prints[w])
            val candidates = usable.count { it }
            if (candidates < LEAST_KEPT) return Again(if (loudRoom) NOISY else "能用的声音太少。照平常的音量再录一次")
            val middle = mostTypical(prints, usable)
            val kept = BooleanArray(WINDOWS) { usable[it] && VoicePrint.likeness(prints[middle], prints[it]) >= same }
            val count = kept.count { it }
            if (count < LEAST_KEPT || count < candidates * LEAST_KEPT_SHARE) return Again(MIXED)
            // 前后两段都要有：只有一段的话，平常说话和轻声说话总有一种认不出来。
            if ((0 until WINDOWS).none { kept[it] && !soft(it) }) return Again("前 5 秒没听清。照平常的音量再录一次")
            if ((0 until WINDOWS).none { kept[it] && soft(it) }) return Again("最后 2 秒没听清。轻声说，但别太小声，再录一次")
            for (w in 0 until WINDOWS) if (kept[w]) for (i in centre.indices) centre[i] += prints[w][i] * share[w]
            if (!VoicePrint.toUnit(centre)) return Again(MIXED)
            // 拿做好的这份回头认一遍，认不出自己的不能用。
            val back = (0 until WINDOWS).filter { kept[it] }.map { VoicePrint.likeness(centre, prints[it]) }
            if (back.min() < same || back.average() < same + SPARE) return Again(MIXED)
            done = true
            return Ready(centre, count, candidates)
        } finally {
            pcm16?.fill(0f)
            for (p in prints) p.fill(0f)
            if (!done) centre.fill(0f)
        }
    }

    /** 这一窗的正中间落在后面轻声的那 2 秒里。 */
    private fun soft(window: Int): Boolean = window * HOP_FRAMES + SpeechMeter.WINDOW / 2 >= NATURAL_SECONDS * 50

    /** 和其他窗最像的那一窗：看中位数，一两窗别人的声音带不偏。 */
    private fun mostTypical(prints: Array<FloatArray>, usable: BooleanArray): Int {
        val among = usable.indices.filter { usable[it] }
        return among.maxBy { a ->
            val others = among.filter { it != a }.map { VoicePrint.likeness(prints[a], prints[it]) }.sorted()
            others[others.size / 2]
        }
    }

    /** 房间的底噪：取中间那个数，录音刚打开的一小段全零不算。 */
    private fun roomDb(room: FloatArray): Float? {
        val levels = ArrayList<Float>()
        for (f in 0 until room.size / SpeechMeter.FRAME) {
            var sum = 0.0
            for (i in f * SpeechMeter.FRAME until (f + 1) * SpeechMeter.FRAME) sum += room[i].toDouble() * room[i]
            if (sum > 0.0) levels += SpeechMeter.db(sum / SpeechMeter.FRAME)
        }
        return if (levels.size < 10) null else maxOf(levels.sorted()[levels.size / 2], -75f)
    }

    private const val NOISY = "周围太吵，听不清你。换个安静的地方再录一次"
    private const val MIXED = "前后听起来不像同一个人。旁边先别说话，自己再录一次"
}
