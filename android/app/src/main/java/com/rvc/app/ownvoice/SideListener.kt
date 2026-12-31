/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.InputSpscRing
import com.rvc.app.nativeengine.LiveDecimator

/**
 * T-220：旁路上的那条线程做的事（纯 JVM）：从 [tap] 里取原声，每 0.4 秒听一次最近 1.5 秒是不是本人，把结论写到 [board]。
 * 变声那一路不知道有它：[tap] 满了就丢，它落后了只追最新的一窗，从来没有谁等它。
 */
internal class SideListener(
    private val tap: InputSpscRing,
    private val board: VerdictBoard,
    private val print: VoicePrint,
    private val owner: FloatArray,
    centre: Float,
    private val clock: Clock = Clock(System::nanoTime),
) {
    fun interface Clock {
        fun now(): Long
    }

    enum class End { TOO_SLOW, TOO_HOT, CANNOT }

    private val judge = OwnerJudge(centre)
    private val meter = SpeechMeter()
    private val decimator = LiveDecimator()
    private val load = SideLoad()
    private val slot = FloatArray(tap.slotSamples)
    private val frame = FloatArray(SpeechMeter.FRAME)
    private var filled = 0
    /** 最近 1.5 秒，转着圈写。 */
    private val recent = FloatArray(WINDOW)
    private var at = 0
    private var have = 0
    private val straight = FloatArray(WINDOW)
    private val live = FloatArray(VoicePrint.SIZE)
    private var next = HeardAt.NONE
    private var sinceStep = 0
    private var sinceLast = 0
    private var due = false
    private var failures = 0

    /** 现在听起来是谁，给界面看。 */
    val speaker: Speaker get() = judge.speaker

    /** 干一轮。返回 null = 接着干；不是 null 就该收工，原因在里面。 */
    fun turn(sensitivity: Int, thermal: Int): End? {
        if (thermal >= HOT) return End.TOO_HOT
        judge.lean(sensitivity)
        while (true) {
            val n = tap.poll(slot)
            if (n <= 0) break
            val end = tap.polledEnd
            if (HeardAt.shift(end, -n) != next) restart(HeardAt.shift(end, -n))
            next = end
            take(n)
        }
        if (!due) return null
        due = false
        return listen()
    }

    private fun take(n: Int) {
        var off = 0
        while (off < n) {
            val part = minOf(frame.size - filled, n - off)
            System.arraycopy(slot, off, frame, filled, part)
            filled += part
            off += part
            if (filled == frame.size) {
                filled = 0
                hear(HeardAt.shift(next, off - n))
            }
        }
    }

    /** 又满了 20 毫秒，最后一个样本之后是 [end]。 */
    private fun hear(end: Long) {
        System.arraycopy(frame, 0, recent, at, frame.size)
        at = (at + frame.size) % WINDOW
        have = minOf(have + frame.size, WINDOW)
        sinceLast += frame.size
        meter.frame(frame)
        if (meter.newSentence) {
            val was = judge.speaker
            judge.newSentence()
            // 从开口前一点就放开，字头才是完整的。
            if (was != judge.speaker) board.open(HeardAt.shift(end, -(SpeechMeter.ONSET_FRAMES + 1) * SpeechMeter.FRAME))
        }
        sinceStep += frame.size
        if (sinceStep >= load.step) {
            sinceStep = 0
            due = have == WINDOW
        }
    }

    private fun listen(): End? {
        val end = HeardAt.shift(next, -filled)
        val usable = meter.activeFrames() >= LEAST_ACTIVE && meter.clippedShare() < MOST_CLIPPED && meter.marginDb() >= LEAST_MARGIN_DB
        var over: End? = null
        if (usable) {
            System.arraycopy(recent, at, straight, 0, WINDOW - at)
            System.arraycopy(recent, 0, straight, WINDOW - at, at)
            val began = clock.now()
            val good = runCatching {
                val pcm16 = decimator.process(straight, sinceLast.coerceAtMost(WINDOW))
                print.of(pcm16, 0, live)
            }.getOrDefault(false)
            sinceLast = 0
            if (load.took(clock.now() - began) == SideLoad.Verdict.GIVE_UP) over = End.TOO_SLOW
            failures = if (good) 0 else failures + 1
            if (failures >= MOST_FAILURES) over = End.CANNOT
            if (good) judge.heard(VoicePrint.likeness(live, owner), end, fresh = meter.sinceOnset >= LEAST_ACTIVE) else judge.unsure(end)
        } else {
            judge.unsure(end)
        }
        if (judge.speaker == Speaker.OTHER) board.hold(end, judge.sureAt + OwnerJudge.KEEP_SAMPLES) else board.open(end)
        return over
    }

    /** 接不上前面的了：半段的、攒着的都不要，从 [from] 重新听。 */
    private fun restart(from: Long) {
        filled = 0
        have = 0
        at = 0
        sinceStep = 0
        due = false
        judge.broke()
        meter.reset()
        board.open(from)
    }

    /** 收工：听过的声音、算出来的方向和本人的那份都擦掉。 */
    fun wipe() {
        slot.fill(0f)
        frame.fill(0f)
        recent.fill(0f)
        straight.fill(0f)
        live.fill(0f)
        owner.fill(0f)
        // 它自己还留着最近两次听的和算的：拿全零的跑两遍盖掉，再放手。
        repeat(2) { decimator.process(straight, WINDOW) }
        decimator.reset()
        print.close()
    }

    companion object {
        /** 1.5 秒，48 kHz。 */
        const val WINDOW = 72_000
        /** 旁路里最多存 2.4 秒。 */
        const val TAP_SLOTS = 120
        /** 一窗里至少 0.6 秒在说话才判断。 */
        const val LEAST_ACTIVE = 30
        private const val MOST_CLIPPED = 0.005f
        private const val LEAST_MARGIN_DB = 10f
        private const val MOST_FAILURES = 3
        /** 系统说「很热」（SEVERE）就不再过滤，先保住变声。 */
        private const val HOT = 3
    }
}

/** 旁路自己跟不跟得上：连着三次超过 100 毫秒先听得稀一点，再连着三次就这次变声不过滤了。 */
internal class SideLoad {
    enum class Verdict { FINE, SLOWER, GIVE_UP }

    /** 隔多少个新样本听一次。 */
    var step = NORMAL
        private set
    private var slow = 0

    fun took(ns: Long): Verdict {
        slow = if (ns > LIMIT_NS) slow + 1 else 0
        if (slow < IN_A_ROW) return Verdict.FINE
        slow = 0
        if (step == SPARSE) return Verdict.GIVE_UP
        step = SPARSE
        return Verdict.SLOWER
    }

    companion object {
        const val NORMAL = 19_200
        const val SPARSE = 24_000
        private const val LIMIT_NS = 100_000_000L
        private const val IN_A_ROW = 3
    }
}
