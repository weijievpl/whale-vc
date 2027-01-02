/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/** T-205：后级在哪里跑。每次开启变声时定一次，这一次里不改。 */
internal enum class RackPlacement {
    /** 后级在合成线程上，一次加工一整段（v0.9.10 的做法）。 */
    SYNTHESIS,

    /** 后级在播放线程上，一次 20 毫秒：换参数、对比不用等环里排着的声音播完。 */
    PLAYBACK,
    ;

    companion object {
        /** [overloaded] = 上次在这台手机上跟不上。 */
        fun choose(overloaded: Boolean): RackPlacement = if (overloaded) SYNTHESIS else PLAYBACK
    }
}

/** 每一块花了多久（播放线程写，别的线程只读）。连着 [STREAK] 块都超过 [LATE_NS] 就认定这台手机跟不上。 */
internal class RackLoad {
    @Volatile var blocks = 0L
        private set
    @Volatile var over1500us = 0L
        private set
    @Volatile var over3ms = 0L
        private set
    @Volatile var slowestNs = 0L
        private set
    @Volatile var overloaded = false
        private set
    private var streak = 0

    /** true = 就是在这一块认定的。 */
    fun onBlock(ns: Long): Boolean {
        blocks += 1
        if (ns > 1_500_000L) over1500us += 1
        if (ns > 3_000_000L) over3ms += 1
        if (ns > slowestNs) slowestNs = ns
        streak = if (ns >= LATE_NS) streak + 1 else 0
        if (overloaded || streak < STREAK) return false
        overloaded = true
        return true
    }

    fun describe(): String = "%d 块，最慢 %.2f ms，超过 1.5 / 3 ms 的 %d / %d 块%s"
        .format(java.util.Locale.US, blocks, slowestNs / 1e6, over1500us, over3ms, if (overloaded) "，跟不上，已退回没加工的变声" else "")

    companion object {
        const val LATE_NS = 10_000_000L
        const val STREAK = 3
    }
}

/** 从 C++ 抄回来的一份读数，反复用同一个对象。次序与 whale_rack_pro.hpp 的 Reading 一致。 */
internal class RackReadings {
    internal val raw = IntArray(COUNT)
    /** 正在用第几份参数。 */
    val revision: Int get() = raw[0]
    /** 第几代：换过引擎、暂停过就变，之前的对比作废。 */
    val epoch: Int get() = raw[1]
    /** 现在听到的有多少是润色过的：0 = 全是干声，1 = 全是润色。 */
    val polished: Float get() = raw[2] / 1000f
    val match: Match get() = Match.entries.getOrElse(raw[3]) { Match.OFF }
    /** 润色比干声响多少 dB。 */
    val louderDb: Float get() = raw[4] / 100f
    val dryCutDb: Float get() = raw[5] / 100f
    val polishedCutDb: Float get() = raw[6] / 100f
    /** 以下四个是上次读过以后最大的一次。 */
    val peakIn: Float get() = raw[7] / 1e6f
    val peakOut: Float get() = raw[8] / 1e6f
    val compressionDb: Float get() = raw[9] / 100f
    val sibilanceDb: Float get() = raw[10] / 100f
    val badSamples: Int get() = raw[11]
    val protectedSamples: Int get() = raw[12]

    /** 盲听的音量配平：没在比、还在听、配平了、差得太多配不平。 */
    enum class Match { OFF, LISTENING, DONE, UNEVEN }

    internal companion object {
        const val COUNT = 13
    }
}

/**
 * T-205：播放线程上的人声后级。一次变声一台，开始之前建好，声音线程全停下以后才拆。
 *
 * 播放线程只碰 [process] 和 [hush]：样本走一块固定的直接内存，不分配、不等锁；拆的时候它要是正忙，等的是拆的那一边。
 * 其余的都是控制线程的事，用 [control] 排队。
 */
internal class RackStage private constructor(val maxFrames: Int, private val clock: Clock) : java.io.Closeable {
    /** 返回的是基本类型：写成 `() -> Long` 的话每看一次表都会在播放线程上装一次箱。 */
    fun interface Clock {
        fun now(): Long
    }

    private val memory: ByteBuffer = ByteBuffer.allocateDirect(maxFrames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    private val samples: FloatBuffer = memory.asFloatBuffer()

    /** 倒带走父类型：新 SDK 编出来的 FloatBuffer.clear() 在 Android 12 以前的手机上找不到。 */
    private val cursor: Buffer = samples
    private val control = Any()

    /** 只在 [control] 里改；播放线程拿到 [turn] 之后才读。 */
    @Volatile private var handle = 0L
    private val turn = AtomicInteger(FREE)
    private val values = FloatArray(VALUES)

    val load = RackLoad()

    // ---- 播放线程

    /** 原地加工前 [frames] 个样本。false = 一个样本都没碰过（已经拆了，或者长度不对）。 */
    fun process(buffer: FloatArray, frames: Int, generation: Int, position: Long): Boolean {
        if (frames <= 0 || frames > maxFrames || frames > buffer.size || !turn.compareAndSet(FREE, BUSY)) return false
        try {
            val from = clock.now()
            cursor.clear()
            samples.put(buffer, 0, frames)
            if (nativeRun(handle, frames, generation, position) != 0) return false
            cursor.clear()
            samples.get(buffer, 0, frames)
            if (load.onBlock(clock.now() - from)) nativeShed(handle)
            return true
        } finally {
            turn.set(FREE)
        }
    }

    /** 没有引擎在出声：尾巴和对比都作废。 */
    fun hush() {
        if (!turn.compareAndSet(FREE, BUSY)) return
        try {
            nativeHush(handle)
        } finally {
            turn.set(FREE)
        }
    }

    // ---- 控制线程

    /** 交一份参数。[applyAt] ≥ 0 = 从播放环的这个位置起才用（换音色）。false = 数字不对或者已经拆了，继续用原来的。 */
    fun publish(p: EchidnaRack.Params, revision: Int, applyAt: Long = NOW): Boolean = synchronized(control) {
        handle != 0L && nativePublish(handle, fill(p, values), revision, applyAt)
    }

    /** 对比：[epoch] 取自 [read]，过期的不作数。 */
    fun compare(epoch: Int, side: RackSide, match: Boolean) = synchronized(control) {
        if (handle != 0L) nativeCompare(handle, epoch, side.ordinal, match)
    }

    fun read(into: RackReadings): Boolean = synchronized(control) { handle != 0L && nativeStatus(handle, into.raw) }

    fun describe(): String = "跟着播放走，每次 20 毫秒；${load.describe()}"

    /** 拆掉。播放线程正忙的话等它这一块做完；真等不到就留着不拆，绝不从它脚下抽走。 */
    override fun close() {
        val deadline = System.nanoTime() + CLOSE_WAIT_NS
        while (!turn.compareAndSet(FREE, CLOSED)) {
            if (turn.get() == CLOSED || System.nanoTime() - deadline > 0) return
            LockSupport.parkNanos(200_000L)
        }
        synchronized(control) {
            val old = handle
            handle = 0L
            if (old != 0L) nativeClose(old)
        }
    }

    // 与 whale_rack_pro_jni.cpp 一一对应。
    private external fun nativeOpen(buffer: ByteBuffer, sampleRate: Int, maxFrames: Int): Long
    private external fun nativeClose(handle: Long)
    private external fun nativePublish(handle: Long, values: FloatArray, revision: Int, applyAt: Long): Boolean
    private external fun nativeCompare(handle: Long, epoch: Int, side: Int, match: Boolean)
    private external fun nativeShed(handle: Long)
    private external fun nativeStatus(handle: Long, out: IntArray): Boolean
    private external fun nativeRun(handle: Long, frames: Int, generation: Int, position: Long): Int
    private external fun nativeHush(handle: Long)

    companion object {
        /** 参数马上生效。 */
        const val NOW = -1L
        private const val FREE = 0
        private const val BUSY = 1
        private const val CLOSED = 2
        private const val CLOSE_WAIT_NS = 2_000_000_000L

        /** 与 whale_rack_pro.hpp 的 Value 一致。 */
        internal const val VALUES = 37 + 4 * ProLimits.BANDS

        /** 建一台。库不在、内存不够都返回 null，由调用方退回旧位置。 */
        fun open(sampleRate: Int, maxFrames: Int, clock: Clock = Clock(System::nanoTime)): RackStage? = runCatching {
            RackStage(maxFrames, clock).let { stage ->
                stage.handle = stage.nativeOpen(stage.memory, sampleRate, maxFrames)
                stage.takeIf { it.handle != 0L }
            }
        }.getOrNull()

        /** 没用到的那几段也要是合法的数。 */
        private val SPARE = Band(1_000f, 0f, 1f)

        /** 变声后那一级的参数，按 C++ 认的次序排好。 */
        internal fun fill(p: EchidnaRack.Params, out: FloatArray = FloatArray(VALUES)): FloatArray {
            fun flag(on: Boolean) = if (on) 1f else 0f
            var at = 0
            for (on in booleanArrayOf(p.masterEnabled, p.postHz > 0f, p.eqOn, p.deesserOn, p.compOn, p.reverbOn)) out[at++] = flag(on)
            out[at++] = p.highpassHz
            for (band in EchidnaRack.EQ_HZ.indices) {
                out[at++] = p.eqHz.getOrElse(band) { EchidnaRack.EQ_HZ[it] }
                out[at++] = p.eqGains.getOrElse(band) { 0f }
                out[at++] = p.eqQ.getOrElse(band) { EchidnaRack.EQ_Q[it] }
            }
            out[at++] = p.deesserHz
            out[at++] = p.deesserThresholdDb
            out[at++] = p.deesserMaxCutDb
            out[at++] = p.compThresholdDb
            out[at++] = p.compRatio
            out[at++] = p.compAttackMs
            out[at++] = p.compReleaseMs
            out[at++] = p.compMakeupDb
            out[at++] = p.reverbWetPercent / 100f
            val air = p.pro?.exciter
            val bands = p.proBands.orEmpty()
            out[at++] = p.pro?.kneeDb ?: ProRack.KNEE_DB
            out[at++] = flag(air != null)
            (air ?: Exciter()).let {
                out[at++] = it.hz
                out[at++] = it.drive / 100f
                out[at++] = it.mix / 100f
            }
            out[at++] = bands.size.toFloat()
            for (i in 0 until ProLimits.BANDS) (bands.getOrNull(i) ?: SPARE).let {
                out[at++] = it.hz
                out[at++] = it.gainDb
                out[at++] = it.q
                out[at++] = it.shape.ordinal.toFloat()
            }
            check(at == VALUES)
            return out
        }
    }
}

/** 听哪一边。次序与 whale_rack_pro.hpp 的 Side 一致。 */
internal enum class RackSide {
    /** 平时：机架开着就是润色过的，关着就是干声。 */
    COMMITTED,

    /** 没加工的变声（不是麦克风原声）。 */
    DRY,

    POLISHED,
}

/**
 * 换音色时，新音色的机架先攥着，等它的第一个音真的播出来再用上（纯 JVM，由 [LiveRack] 上锁）。
 * 装新模型的那一会儿出声的还是旧音色：早换了，旧音色会顶着别人的机架说半句。
 */
internal class RackHandover {
    private class Waiting(val voice: String) {
        var rack: EchidnaRack.Params? = null
    }

    private val line = ArrayDeque<Waiting>()

    /** [voice] 要换上来了。 */
    fun expect(voice: String) {
        line.removeAll { it.voice == voice }
        line.addLast(Waiting(voice))
    }

    /** [voice] 的机架来了。true = 它还没出声，先收着；false = 现在就能用。 */
    fun hold(voice: String?, rack: EchidnaRack.Params): Boolean {
        val waiting = line.lastOrNull { it.voice == voice } ?: return false
        waiting.rack = rack
        return true
    }

    /** [voice] 出声了：排在它前面、没轮到就被换走的都作罢。返回替它收着的那份。 */
    fun land(voice: String): EchidnaRack.Params? {
        val at = line.indexOfLast { it.voice == voice }
        if (at < 0) return null
        val rack = line[at].rack
        repeat(at + 1) { line.removeFirst() }
        return rack
    }

    val waiting: Boolean get() = line.isNotEmpty()

    fun clear() = line.clear()
}

/** 正在变声的那台后级。界面从这里交参数、对比、看读数；没在变声时什么都不做。 */
internal object LiveRack : CompareDesk.Stage {
    private val gate = Any()
    private var session: Any? = null
    private var stage: RackStage? = null
    private var others: (EchidnaRack.Params) -> Unit = {}
    private var revision = 0
    private var since = RackStage.NOW
    private val glance = RackReadings()
    private val handover = RackHandover()

    /**
     * 变声开始。[stage] 是播放线程上的那台，null = 这次后级在旧位置；[others] 把同一份参数送去别的几处（麦克风那一头、旧位置的后级）。
     * [params] 在锁里现读：和界面同一时刻改的那一份，不会被更早的盖掉。
     */
    fun attach(session: Any, stage: RackStage?, others: (EchidnaRack.Params) -> Unit = {}, params: () -> EchidnaRack.Params) = synchronized(gate) {
        this.session = session
        this.stage = stage
        this.others = others
        since = RackStage.NOW
        handover.clear()
        deliver(params())
        Unit
    }

    fun detach(old: Any) = synchronized(gate) {
        if (session === old) {
            session = null
            stage = null
            others = {}
            handover.clear()
        }
    }

    /** 参数改了。[voice] 是谁的（角色目录名）：正要换上来、还没出声的先收着。false = 没在变声，或者数字不对（继续用原来的）。 */
    fun publish(p: EchidnaRack.Params, voice: String? = null): Boolean = synchronized(gate) {
        session != null && (handover.hold(voice, p) || deliver(p))
    }

    /** 正要换成 [voice]：对比到此为止，它的机架等它出声再用。 */
    fun expect(voice: String) = synchronized(gate) {
        if (session != null) {
            stage?.let { if (it.read(glance)) it.compare(glance.epoch, RackSide.COMMITTED, false) }
            handover.expect(voice)
        }
    }

    /** 新音色还没出声，它的机架在等着。 */
    val waiting: Boolean get() = synchronized(gate) { handover.waiting }

    /** 正在变声。 */
    override val live: Boolean get() = synchronized(gate) { session != null }

    /** 没换成，还是原来那个在出声。 */
    fun giveUp() = synchronized(gate) { handover.clear() }

    /** 合成线程：[voice] 的第一个音从播放环的 [at] 开始。 */
    fun land(voice: String, at: Long = RackStage.NOW) = synchronized(gate) {
        handover.land(voice)?.let {
            since = maxOf(since, at)
            deliver(it)
        }
        Unit
    }

    /** 第一个音还排在环里没播到的时候又改了一下，也从那个音起算。 */
    private fun deliver(p: EchidnaRack.Params): Boolean {
        others(p)
        return stage?.publish(p, ++revision, since) ?: true
    }

    /** 返回这次对比算在第几代头上；null = 没在变声，或者后级不在播放线程上。 */
    override fun compare(side: RackSide, match: Boolean): Int? = synchronized(gate) {
        val now = stage ?: return null
        if (!now.read(glance)) return null
        now.compare(glance.epoch, side, match)
        glance.epoch
    }

    override fun read(into: RackReadings): Boolean = synchronized(gate) { stage?.read(into) ?: false }
}
