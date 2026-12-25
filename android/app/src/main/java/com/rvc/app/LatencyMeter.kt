/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.LoopbackKernel
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * 量出来的一次结果，毫秒。
 *
 * [phoneMs] 是手机本身：从系统把声音从我们的播放缓冲里取走，到麦克风把它送回我们手上——含系统混音、数模转换、
 * 喇叭到麦克风那一小段空气、模数转换。[queuedMs] 是声音在我们自己的播放缓冲里排的队，不算手机的。
 */
internal data class LoopReading(
    val phoneMs: Float,
    val queuedMs: Float,
    val likeness: Float,
    val lead: Float,
    val spreadMs: Float,
) {
    val loopMs: Float get() = phoneMs + queuedMs

    /** 相似度换成分贝：提示音比混进来的其它声音（含房间回声）响多少。 */
    val snrDb: Int get() = (10f * log10(likeness * likeness / (1.0001f - likeness * likeness))).roundToInt()

    /** 诊断报告里的一行。 */
    fun describe(): String = String.format(
        Locale.US, "手机本身 %.1f ms，自己的播放缓冲 %.1f ms，合计 %.1f ms（提示音信噪比 %d dB，比别处像 %.0f 倍，三声相差 %.2f ms）",
        phoneMs, queuedMs, loopMs, snrDb, lead, spreadMs,
    )

    fun save(): String = String.format(Locale.US, "%.2f|%.2f|%.4f|%.2f|%.3f", phoneMs, queuedMs, likeness, lead, spreadMs)

    companion object {
        const val KEY = "latency_loop_reading"

        fun restore(saved: String?): LoopReading? {
            val v = saved?.split('|')?.map { it.toFloatOrNull()?.takeIf(Float::isFinite) ?: return null } ?: return null
            return if (v.size == 5) LoopReading(v[0], v[1], v[2], v[3], v[4]) else null
        }
    }
}

/** 没量成的原因，以及界面上怎么说。 */
internal enum class LoopRefusal(val words: String) {
    UNAVAILABLE("这台手机用不了这项测量"),
    NO_MIC("还没允许录音，允许之后再量"),
    MUTED("媒体音量是 0，调大一点再量"),
    NOT_SPEAKER("声音没有从喇叭出来，拔掉或断开耳机再量"),
    IN_USE("正在变声，停下再量"),
    NOT_HEARD("没听清提示音：调大媒体音量，旁边安静一点再试"),
    UNSTEADY("手机刚才卡了一下，这次不准，再试一次"),
    FAILED("麦克风或喇叭没能打开，请重试"),
}

internal sealed interface LoopResult {
    class Measured(val reading: LoopReading) : LoopResult
    class Refused(val why: LoopRefusal, val detail: String? = null) : LoopResult
}

/** 麦克风与喇叭。读写都会等到整块完成；[abort] 可从任意线程调用，让正在等的读写立刻返回。 */
internal interface LoopLine {
    fun read(into: FloatArray): Boolean
    fun write(pcm: FloatArray): Boolean
    /** 系统已经从播放缓冲里取走多少个采样。 */
    fun played(): Long
    fun underruns(): Int
    fun nanos(): Long
    fun abort()
}

/**
 * 一路声音的时钟：第 n 个采样是几点钟经过的。线程被晚叫醒只会让记下的时间偏晚，所以取最早的那条线，
 * 一两秒里的抖动就都滤掉了。
 */
internal class FrameClock {
    private var zeroMs = Double.MAX_VALUE
    var count = 0
        private set

    fun note(frames: Long, nanos: Long) {
        zeroMs = minOf(zeroMs, nanos / 1e6 - frames * MS_PER_FRAME)
        count++
    }

    fun msAt(frame: Double): Double = zeroMs + frame * MS_PER_FRAME

    private companion object {
        const val MS_PER_FRAME = 1_000.0 / LoopbackKernel.RATE
    }
}

/** 只记账、不碰声音设备：哪一块几点写的、几点读到的，最后算出延迟。写的一侧和读的一侧各由一个线程记。 */
internal class LoopTally(private val find: (FloatArray, Int) -> LoopbackKernel.Found? = LoopbackKernel::find) {
    val recording = FloatArray(RECORD_BLOCKS * BLOCK)
    private val mic = FrameClock()
    private val speaker = FrameClock()
    private var handedMs = 0.0
    private var underrunsBefore = 0
    private var underrunsAfter = 0

    /** 第 [block] 块录好了。 */
    fun onRead(block: Int, nanos: Long) {
        if (block >= SETTLE_BLOCKS) mic.note((block + 1L) * BLOCK, nanos)
    }

    /** 正要写提示音的第一块。 */
    fun onHanding(nanos: Long) {
        handedMs = nanos / 1e6
    }

    /** 第 [block] 块写进去了，这时系统一共取走了 [played] 个采样。开头那几块缓冲还没满，时钟还不稳，不记。 */
    fun onWritten(block: Int, played: Long, nanos: Long, underruns: Int) {
        if (block < SETTLE_BLOCKS || played <= 0) return
        if (speaker.count == 0) underrunsBefore = underruns
        underrunsAfter = underruns
        speaker.note(played, nanos)
    }

    fun result(): LoopResult {
        val found = find(recording, recording.size)
        if (found == null || !clear(found)) return LoopResult.Refused(LoopRefusal.NOT_HEARD)
        if (mic.count < FEW || speaker.count < FEW || underrunsAfter != underrunsBefore) return LoopResult.Refused(LoopRefusal.UNSTEADY)
        val backMs = mic.msAt(found.at.toDouble())
        val phone = backMs - speaker.msAt(TONE_BLOCK * BLOCK.toDouble())
        val queued = backMs - handedMs - phone
        // 声音不可能还没放就录到，也不会排负数的队：时钟乱了。
        if (phone <= 0.0 || queued < -BLOCK_MS) return LoopResult.Refused(LoopRefusal.UNSTEADY)
        return LoopResult.Measured(
            LoopReading(
                phone.toFloat(), queued.coerceAtLeast(0.0).toFloat(), found.likeness, found.lead,
                found.spread * 1_000f / LoopbackKernel.RATE,
            ),
        )
    }

    companion object {
        /** 与实时变声的播放线程一样，20 ms 一块。 */
        const val BLOCK = 960
        const val BLOCK_MS = 20.0
        /** 前 0.3 秒让缓冲填满、时钟走稳；第 30 块开始放提示音；一共录 2.4 秒，放得下 1.4 秒的延迟。 */
        const val SETTLE_BLOCKS = 15
        const val TONE_BLOCK = 30
        const val TONE_BLOCKS = LoopbackKernel.TONE_SAMPLES / BLOCK
        const val RECORD_BLOCKS = 120
        private const val FEW = 20

        /**
         * 门槛：三声都有两成像、比别处像 2.5 倍、三声的位置差不到 1 毫秒。电脑上拿三百多段没有提示音的人声、
         * 音乐、口哨、噪声试过，最像的也不到 7%。
         */
        const val LIKE_ENOUGH = 0.2f
        const val LEAD_ENOUGH = 2.5f
        const val SPREAD_LIMIT = LoopbackKernel.RATE / 1_000

        fun clear(found: LoopbackKernel.Found): Boolean =
            found.likeness >= LIKE_ENOUGH && found.lead >= LEAD_ENOUGH && found.spread <= SPREAD_LIMIT
    }
}

/** 量一次：这个线程录，另一个线程放，约两秒半。任何一边卡死都在 [GIVE_UP_MS] 后收场。 */
internal object LatencyMeter {
    const val GIVE_UP_MS = 6_000L

    fun measure(line: LoopLine, tone: FloatArray, tally: LoopTally = LoopTally(), giveUpMs: Long = GIVE_UP_MS): LoopResult {
        val recorded = CountDownLatch(1)
        var played = false
        val writer = thread(name = "loopback-tone", isDaemon = true) { played = play(line, tone, tally, recorded) }
        val watchdog = thread(name = "loopback-watchdog", isDaemon = true) {
            if (!recorded.await(giveUpMs, TimeUnit.MILLISECONDS)) line.abort()
        }
        val whole = try {
            record(line, tally)
        } finally {
            recorded.countDown()
        }
        writer.join(giveUpMs)
        if (writer.isAlive) {
            line.abort()
            writer.join(giveUpMs)
        }
        watchdog.join()
        return if (whole && !writer.isAlive && played) tally.result() else LoopResult.Refused(LoopRefusal.FAILED)
    }

    private fun record(line: LoopLine, tally: LoopTally): Boolean {
        val block = FloatArray(LoopTally.BLOCK)
        for (b in 0 until LoopTally.RECORD_BLOCKS) {
            if (!line.read(block)) return false
            tally.onRead(b, line.nanos())
            System.arraycopy(block, 0, tally.recording, b * LoopTally.BLOCK, LoopTally.BLOCK)
        }
        return true
    }

    /** 先放静音把缓冲填满，再放提示音，然后一直放静音到录完为止。 */
    private fun play(line: LoopLine, tone: FloatArray, tally: LoopTally, recorded: CountDownLatch): Boolean {
        val block = FloatArray(LoopTally.BLOCK)
        var b = 0
        while (recorded.count > 0) {
            val at = (b - LoopTally.TONE_BLOCK) * LoopTally.BLOCK
            if (at >= 0 && at < tone.size) System.arraycopy(tone, at, block, 0, LoopTally.BLOCK) else block.fill(0f)
            if (at == 0) tally.onHanding(line.nanos())
            if (!line.write(block)) return false
            val taken = line.played()
            tally.onWritten(b, taken, line.nanos(), line.underruns())
            b++
        }
        return b >= LoopTally.TONE_BLOCK + LoopTally.TONE_BLOCKS
    }
}

/** 设置页「延迟」展开后看到的。[voiceMs] = 变声本身这一段（收音、处理、排队），0 = 这次打开应用后还没变过声。 */
internal data class LatencyMeterUi(
    val measuring: Boolean = false,
    val reading: LoopReading? = null,
    val refusal: String? = null,
    val voiceMs: Int = 0,
) {
    class Line(val label: String, val value: String, val note: String)

    /** 手机本身用声音量，变声那一段按实际用时算，两样分开写，不混成一个数。 */
    val lines: List<Line> get() {
        val r = reading ?: return emptyList()
        return listOf(
            Line("手机本身", "${r.phoneMs.roundToInt()} ms", "录音加播放，用声音量的"),
            Line("播放缓冲", "${r.queuedMs.roundToInt()} ms", "存着一小段，防断音"),
            if (voiceMs > 0) Line("开耳返时一共", String.format(Locale.US, "约 %.2f 秒", (r.loopMs + voiceMs) / 1_000f), "从开口到听见，按最近一次变声算")
            else Line("开耳返时一共", "—", "开一次变声再来看"),
        )
    }

    val hint: String get() = refusal ?: "外放半秒提示音，再用麦克风听回来。先停下变声、拔掉耳机，旁边安静一点"
    val action: String get() = if (measuring) "正在量…" else if (reading == null) "用声音量一次" else "再量一次"
}
