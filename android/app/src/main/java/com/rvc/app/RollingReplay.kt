/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * T-117：最近 10 秒变声成品的滚动缓冲（纯内存、纯 JVM，48 kHz 单声道浮点，一次性预分配约 1.96 MB）。
 *
 * - 写端只有 rvc-playback 一条线程：零分配、不取锁、不等待、无 IO，写满后覆盖最旧的样本；
 * - 读端（回听 / 导出）在后台线程整段复制。复制期间写端照常推进：窗口之外另留 [GUARD_SAMPLES] 余量，
 *   复制完再核对一次写位置，可能已被覆盖的开头直接丢掉，绝不返回新旧拼在一起的声音；
 * - 停机、切换角色都不清空。会话之间、暂停之后先收尾再接一小段静音，不把两段波形硬接成一声爆音；
 * - 清空只移动读端下限，不碰写端正在写的数据。
 */
internal class ReplayRing(val windowSamples: Int = WINDOW_SAMPLES) {
    private val data = FloatArray(windowSamples + GUARD_SAMPLES)
    private val committed = AtomicLong(0L)
    private val writerSerial = AtomicInteger(0)
    @Volatile private var floor = 0L
    /** 最近一次写入「听得见的声音」之后的位置；内容没有新声音时它不变，可当作这段内容的标识。 */
    @Volatile private var audibleEnd = 0L

    init {
        require(windowSamples > 0)
    }

    /**
     * 每个实时会话在启动播放线程之前取一次写端；取了新的，旧写端立即失效。
     * 上一轮播放线程没退出时 AppAudioPreview.start 会拒绝启动，所以不会有两条线程同时在写。
     */
    fun openWriter(): Writer = Writer(writerSerial.incrementAndGet())

    inner class Writer internal constructor(private val serial: Int) {
        private var seam = committed.get() > 0L
        private var last = committed.get().let { if (it > 0L) data[((it - 1) % data.size).toInt()] else 0f }

        /** 写入一块成品（实时线程）。 */
        fun write(src: FloatArray, length: Int = src.size) {
            if (writerSerial.get() != serial) return
            val n = minOf(length, src.size)
            if (n <= 0) return
            if (seam) {
                seam = false
                writeSeam()
            }
            var offset = 0
            while (offset < n) {
                val take = minOf(n - offset, MAX_PENDING_SAMPLES)
                append(src, offset, take)
                offset += take
            }
            last = src[n - 1]
        }

        /** 本块不收录（正在回听）；下一次写入前补一小段过渡。 */
        fun skip() {
            seam = committed.get() > 0L
        }

        private fun append(src: FloatArray, offset: Int, take: Int) {
            val w = committed.get()
            val at = (w % data.size).toInt()
            val first = minOf(take, data.size - at)
            System.arraycopy(src, offset, data, at, first)
            if (first < take) System.arraycopy(src, offset + first, data, 0, take - first)
            var peak = 0f
            for (i in offset until offset + take) {
                val v = abs(src[i])
                if (v > peak) peak = v
            }
            if (peak >= AUDIBLE_PEAK) audibleEnd = w + take
            committed.lazySet(w + take)
        }

        private fun writeSeam() {
            val w = committed.get()
            var at = (w % data.size).toInt()
            val from = if (last.isFinite()) last else 0f
            for (i in 0 until SEAM_SAMPLES) {
                data[at] = if (i < SEAM_FADE_SAMPLES) from * (1f - (i + 1f) / SEAM_FADE_SAMPLES) else 0f
                if (++at == data.size) at = 0
            }
            committed.lazySet(w + SEAM_SAMPLES)
        }
    }

    /** 一次读取：[samples] 的第一个样本位于写入序列的 [start]。 */
    internal class Window(val samples: FloatArray, val start: Long, val audibleEnd: Long)

    /** 复制当前可见的最近一段；没有听得见的声音时返回 null。不得在实时线程或主线程调用。 */
    internal fun copyWindow(): Window? {
        val to = committed.get()
        val from = maxOf(floor, to - windowSamples, 0L)
        val mark = audibleEnd
        if (minOf(mark, to) <= from) return null
        val out = FloatArray((to - from).toInt())
        val at = (from % data.size).toInt()
        val first = minOf(out.size, data.size - at)
        System.arraycopy(data, at, out, 0, first)
        if (first < out.size) System.arraycopy(data, 0, out, first, out.size - first)
        // 写端最多已经写到「已提交 + 一次未提交的量」：落在这之前一整圈以内的旧样本可能已被覆盖。
        val overwrittenBefore = committed.get() + MAX_PENDING_SAMPLES - data.size
        val drop = (overwrittenBefore - from).coerceIn(0L, out.size.toLong()).toInt()
        return Window(if (drop == 0) out else out.copyOfRange(drop, out.size), from + drop, mark)
    }

    fun snapshot(): ReplayClip? = copyWindow()?.let { ReplayClip.trimmed(it.samples, it.audibleEnd) }

    /** 有没有可回听的声音：只读三个数，主线程可以随时查。 */
    fun audible(): Boolean {
        val to = committed.get()
        return minOf(audibleEnd, to) > maxOf(floor, to - windowSamples, 0L)
    }

    fun mark(): Long = audibleEnd

    fun clear() {
        floor = committed.get()
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val WINDOW_SECONDS = 10
        const val WINDOW_SAMPLES = SAMPLE_RATE * WINDOW_SECONDS
        /** 写端一次提交的上限（100 ms）；实时块是 20 ms。 */
        const val MAX_PENDING_SAMPLES = 4_800
        /** 窗口外的余量（200 ms）：读端复制整段远快于此，正常不会丢开头。 */
        const val GUARD_SAMPLES = MAX_PENDING_SAMPLES * 2
        const val SEAM_SAMPLES = MAX_PENDING_SAMPLES
        const val SEAM_FADE_SAMPLES = 480
        /** 约 -50 dBFS：低于它按没有声音处理。 */
        const val AUDIBLE_PEAK = 0.00316f
    }
}

/** 一段可回听 / 导出的成品：首尾的长静音已裁掉，边缘有极短淡入淡出。内容不再变化。 */
internal class ReplayClip private constructor(val samples: FloatArray, val mark: Long) {
    val durationMs: Long get() = samples.size * 1_000L / ReplayRing.SAMPLE_RATE

    companion object {
        private const val FRAME = 480
        /** 有声部分前后各留 0.2 秒。 */
        const val PAD_SAMPLES = 9_600
        const val EDGE_FADE_SAMPLES = 240

        /** 裁掉首尾静音；整段都没有声音时返回 null。非有限值按 0 处理。 */
        fun trimmed(raw: FloatArray, mark: Long): ReplayClip? {
            var first = -1
            var last = -1
            var at = 0
            while (at < raw.size) {
                val end = minOf(at + FRAME, raw.size)
                var loud = false
                for (i in at until end) {
                    if (!raw[i].isFinite()) raw[i] = 0f else if (abs(raw[i]) >= ReplayRing.AUDIBLE_PEAK) loud = true
                }
                if (loud) {
                    if (first < 0) first = at
                    last = end
                }
                at = end
            }
            if (first < 0) return null
            val out = raw.copyOfRange((first - PAD_SAMPLES).coerceAtLeast(0), (last + PAD_SAMPLES).coerceAtMost(raw.size))
            val fade = minOf(EDGE_FADE_SAMPLES, out.size / 2)
            for (i in 0 until fade) {
                val g = i.toFloat() / fade
                out[i] *= g
                out[out.size - 1 - i] *= g
            }
            return ReplayClip(out, mark)
        }
    }
}

/**
 * 当前可回听的片段。取过一次之后，只要没有新的声音进来就一直是同一段：
 * 反复回听、听完再保存，拿到的都是刚听过的那一段，不会被之后的静音顶掉。
 */
internal class ReplayShelf(val ring: ReplayRing = ReplayRing()) {
    private val epoch = AtomicInteger(0)
    @Volatile private var kept: ReplayClip? = null

    /** 复制整段，放后台线程调用。 */
    @Synchronized fun current(): ReplayClip? {
        val e = epoch.get()
        kept?.let { if (it.mark == ring.mark()) return it }
        val clip = ring.snapshot()
        kept = clip
        // 取的过程中被清空：以清空为准。
        if (epoch.get() != e) {
            kept = null
            return null
        }
        return clip
    }

    fun ready(): Boolean = kept?.let { it.mark == ring.mark() } == true || ring.audible()

    /** 主线程可直接调用，不等正在进行的复制。 */
    fun clear() {
        epoch.incrementAndGet()
        ring.clear()
        kept = null
    }
}

/**
 * 回听期间的收音暂停：播放器每隔几十毫秒续一次的短租约。
 * 播放器意外停掉、进程被冻结后恢复，租约都会自己到期，麦克风不会一直被关着。实时线程只读一个 volatile。
 */
internal class ReplayHold(private val clockNs: () -> Long = System::nanoTime) {
    @Volatile private var untilNs = clockNs()

    fun extend(ms: Long) {
        untilNs = clockNs() + ms * 1_000_000L
    }

    fun active(): Boolean = untilNs - clockNs() > 0L
}

/** 进程内唯一一份：实时会话写，总线页读。只在内存里，重启应用即消失。 */
internal object LiveReplay {
    val shelf = ReplayShelf()
    val hold = ReplayHold()
}

/** 回听与实时变声怎么互相让（纯 JVM）。 */
internal object ReplayPolicy {
    const val TICK_MS = 40L
    /** 一次续约的时长；也是播完 / 停止后多等的收尾时间，扬声器余音不会被收进去。 */
    const val HOLD_LEASE_MS = 400L
    /** 播到末尾后再等一会儿才释放播放器，蓝牙输出延迟也能播完。 */
    const val DRAIN_MS = 250L
    const val MAX_LATE_MS = 1_000L
    const val READY_POLL_MS = 500L

    const val DIAG_BUSY = "诊断自检正在使用麦克风，等它结束再回听"
    const val EMPTY = "还没有可回听的声音，先开启变声说一句"

    fun refuse(hasClip: Boolean, exclusiveHolder: String?): String? = when {
        exclusiveHolder == PreviewSession.DIAG_HOLDER -> DIAG_BUSY
        !hasClip -> EMPTY
        else -> null
    }

    /** 开始回听之后又开了一次新的变声会话，或自检开始占用麦克风：立即让位。停止变声不影响正在播的片段。 */
    fun mustYield(sessionAtStart: Int, sessionNow: Int, exclusiveHolder: String?): Boolean =
        (sessionNow != 0 && sessionNow != sessionAtStart) || exclusiveHolder == PreviewSession.DIAG_HOLDER

    /** 播完了没有：以播放位置为准，输出设备迟迟不走时最多多等 [MAX_LATE_MS]。 */
    fun finished(elapsedMs: Long, durationMs: Long, playedToEnd: Boolean): Boolean = when {
        elapsedMs < durationMs + DRAIN_MS -> false
        playedToEnd -> true
        else -> elapsedMs >= durationMs + MAX_LATE_MS
    }

    fun note(playing: Boolean, positionMs: Long, durationMs: Long, ready: Boolean, live: Boolean): String = when {
        // 只显示整秒：每秒最多刷新一次文字。
        playing && durationMs > 0L -> "${positionMs.coerceIn(0L, durationMs) / 1_000L} / ${(durationMs + 999L) / 1_000L} 秒" + pausedMic(live)
        playing -> "正在取出声音" + pausedMic(live)
        !ready -> "变声后说一句，就能在这里听效果"
        live -> "回听时麦克风会暂停收音"
        else -> "停止变声后仍可回听，重启应用后清空"
    }

    private fun pausedMic(live: Boolean): String = if (live) " · 麦克风暂停收音" else ""

    fun clipLine(durationMs: Long): String =
        String.format(java.util.Locale.ROOT, "%.1f 秒变声成品，只保存在内存里", durationMs / 1_000.0)
}

/** 把片段写成 48 kHz WAV（后台线程）。先写临时文件，写完才改名；只留最近几份，供其他应用读完分享的文件。 */
internal object ReplayExport {
    const val DIR = "replay"
    const val KEEP = 3
    private const val PREFIX = "whale_replay_"

    fun suggestedName(nowMs: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        val f = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).apply { timeZone = zone }
        return "鲸变回听_${f.format(java.util.Date(nowMs))}.wav"
    }

    @Synchronized fun write(
        dir: File,
        clip: ReplayClip,
        nowMs: Long,
        openWriter: (File) -> WavPcm16Writer = { WavPcm16Writer(it, ReplayRing.SAMPLE_RATE) },
    ): File {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw java.io.IOException("无法创建导出目录")
        val out = File(dir, "$PREFIX$nowMs.wav")
        val part = File(dir, "${out.name}.part")
        try {
            openWriter(part).use { it.write(clip.samples, 0, clip.samples.size) }
            if (out.exists()) out.delete()
            if (!part.renameTo(out)) throw java.io.IOException("导出文件改名失败")
        } finally {
            part.delete()
        }
        val mine = dir.listFiles().orEmpty().filter { it.isFile && it.name.startsWith(PREFIX) }
        mine.filter { it.name.endsWith(".part") }.forEach { it.delete() }
        mine.filter { it.name.endsWith(".wav") && it != out }.sortedByDescending { it.name }.drop(KEEP - 1).forEach { it.delete() }
        return out
    }
}
