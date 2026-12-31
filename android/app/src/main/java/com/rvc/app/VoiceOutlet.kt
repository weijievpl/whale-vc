/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-196：变声成品进播放环、出播放环都从这里过（纯 JVM）。没有引擎该出声的时候（暂停、正在换引擎），
 * 送出去的必须是真正的静音：环里剩下的旧话、淡出的尾巴都不要，迟到的旧引擎也写不进来。
 *
 * 每台引擎一张票，[admit] 过的那张才写得进去。写的一边是合成线程，换引擎时可能新旧两条同时在，
 * 用一把小锁排队，只包住一次拷贝；读的一边是播放线程，只看一个 volatile，不取锁、不分配。
 */
internal class VoiceOutlet(private val ring: OutputSpscRing, private val clock: Clock = Clock(System::nanoTime)) {
    fun interface Clock {
        fun now(): Long
    }

    private val writers = Any()
    private var onAir: Any? = null
    /** 环里这个位置以前的都不再播。只在 [writers] 锁里改，改完才加 [handovers]。 */
    @Volatile private var fence = 0L
    /** 出声的换过几回。只比 [fence] 会漏：换的前后环里一个样本都没多写，那个数就没变。 */
    @Volatile private var handovers = 0
    /** 拒收了几段迟到的，诊断用。 */
    @Volatile var refused = 0L
        private set

    // T-215：收下的说话块排着队告诉播放线程：第几回写的、写之前排着多少、连它一共送来多少、什么时候写的。写完一格才加 [arrivals]。
    // 不能只留最近一段：卡了一下以后，晚到的那段和紧跟着的会挤在同一拍里来，要紧的恰恰是前面那一段。
    private val slipTurn = IntArray(SLIPS)
    private val slipBefore = IntArray(SLIPS)
    private val slipTotal = LongArray(SLIPS)
    private val slipAtNs = LongArray(SLIPS)
    /** 一共送来过多少样本，停顿块也算。只在 [writers] 锁里改。 */
    private var total = 0L
    @Volatile private var arrivals = 0
    private var told = 0
    /** T-220：环里每一段是哪一刻录到的话变来的。 */
    private val spans = com.rvc.app.ownvoice.HeardSpans()

    // 以下只归播放线程。
    /** T-205：[read] 上一次取到的这一块，属于第几回、第一个样本是写进环里的第几个。 */
    var turn = 0
        private set
    var position = 0L
        private set
    /** T-215：[read] 上一次真的跳过了多少样本。 */
    var skipped = 0
        private set
    private var waiting = true

    /** 从这一刻起轮到 [ticket] 出声，它之前写进环里的一概作废；null = 谁都不许出声。任意线程。 */
    fun admit(ticket: Any?) = synchronized(writers) {
        if (onAir !== ticket) {
            onAir = ticket
            fence = ring.written()
            handovers++
        }
    }

    /**
     * 合成线程：写一段。返回写进去多少；[REFUSED] = 现在不轮到它，一个样本都没写。
     * [mark] 记下这一段写之前、写之后各排着多少；没写进去就标成没有，免得拿上一段的数冒充。
     */
    fun write(ticket: Any, samples: FloatArray, mark: QueueMark? = null): Int = synchronized(writers) {
        if (onAir !== ticket) {
            refused++
            mark?.clear()
            return REFUSED
        }
        // 作废的旧话还占着环，但不会再播，不算库存。取数到写进去之间播放线程可能刚好取走一拍，所以最多偏大 20 毫秒。
        val before = (ring.written() - maxOf(ring.consumed(), fence)).coerceAtLeast(0L).toInt()
        // 先记再写：播放线程看得到声音的时候，一定也查得到它的来处。只收下一截也没关系，下一段从真正的位置重新记。
        spans.put(ring.written(), mark?.takeHeard() ?: com.rvc.app.ownvoice.HeardAt.NONE)
        val accepted = ring.write(samples)
        mark?.set(before, accepted)
        total += samples.size
        if (mark?.takeIdle() != true) {
            val slot = arrivals % SLIPS
            slipTurn[slot] = handovers
            slipBefore[slot] = before
            slipTotal[slot] = total
            slipAtNs[slot] = clock.now()
            arrivals++
        }
        accepted
    }

    /**
     * 播放线程：取一块。返回取到多少，不够的部分由环淡出补上。
     * [SILENT] = 没有引擎该出声，或者新引擎还没说第一句：整块是零，也不算断了一次。
     * 正取着的时候被叫停，这一块也作废；已经交出去的收不回来，所以停下最多晚一块（约 20 毫秒）。
     *
     * [skip] 先跳过这么多再取（见 [BacklogCatchUp]），跳不成就照常取，真跳了多少看 [skipped]。刚换过引擎时不跳：
     * 说可以跳的时候看的是旧的那一截。
     */
    fun read(dst: FloatArray, skip: Int = 0): Int {
        val now = handovers
        val steady = now == turn && !waiting
        skipped = 0
        if (now != turn) {
            turn = now
            ring.dropTo(fence)
            waiting = true
        }
        if (waiting) {
            if (ring.bufferedSamples() == 0) {
                ring.hush()
                dst.fill(0f)
                return SILENT
            }
            waiting = false
        }
        position = ring.consumed()
        if (skip > 0 && steady && ring.readSkipping(dst, skip) > 0) {
            skipped = skip
            position += skip
        }
        val got = if (skipped > 0) dst.size else ring.read(dst)
        if (handovers == turn) return got
        ring.hush()
        dst.fill(0f)
        return SILENT
    }

    /** T-215，播放线程：这一拍放静音，环里的一个都不取。只在 [quietAhead] 刚说过没有声音时用；期间换了引擎就不行，返回 false。 */
    fun hold(dst: FloatArray): Boolean {
        if (handovers != turn || waiting) return false
        position = ring.consumed()
        skipped = 0
        dst.fill(0f)
        return true
    }

    /** T-220，播放线程：上一次 [read] 或 [hold] 的第一个样本，是哪一刻录到的话；对不上就是 HeardAt.NONE。 */
    fun heard(): Long = spans.find(position)

    /** T-215，播放线程：接下来 [count] 个样本都确认没有声音。正等着新引擎开口时不算。 */
    fun quietAhead(count: Int, peak: Float): Boolean = handovers == turn && !waiting && ring.quietAhead(count, peak)

    /** T-215，播放线程：现在轮到第几回，上次以后又收下了哪些说话块，一样一样告诉 [catchUp]。 */
    fun tell(catchUp: BacklogCatchUp) {
        catchUp.onAir(turn)
        val until = arrivals
        // 二十毫秒里写不进来这么多段；真落下了就从还在的那一格接着看。
        if (until - told > SLIPS) told = until - SLIPS
        while (told != until) {
            val slot = told++ % SLIPS
            if (slipTurn[slot] == turn) catchUp.arrived(slipBefore[slot], slipTotal[slot], slipAtNs[slot])
        }
    }

    /** T-215：一台引擎最近一段写进播放环时的水位，单位是样本。只由写的那条线程改，每台引擎各拿一个。 */
    class QueueMark {
        /** 写之前还排着多少：这才是真正的余量。 */
        @Volatile var before = NONE
            private set
        /** 写之后排着多少，等于 [before] 加上收下的这一段。 */
        @Volatile var after = NONE
            private set

        private var idle = false
        private var heard = com.rvc.app.ownvoice.HeardAt.NONE

        /** 接下来写的这一段是停顿块：没有推理，送得比说话的早。只管一次。 */
        fun idleNext() {
            idle = true
        }

        /** T-220：接下来写的这一段，第一个样本是从录音位置 [at] 来的。只管一次。 */
        fun heardNext(at: Long) {
            heard = at
        }

        internal fun takeHeard(): Long = heard.also { heard = com.rvc.app.ownvoice.HeardAt.NONE }

        internal fun takeIdle(): Boolean = idle.also { idle = false }

        internal fun set(before: Int, accepted: Int) {
            this.before = before
            after = before + accepted
        }

        internal fun clear() {
            idle = false
            heard = com.rvc.app.ownvoice.HeardAt.NONE
            before = NONE
            after = NONE
        }

        companion object {
            const val NONE = -1
        }
    }

    companion object {
        const val REFUSED = -1
        const val SILENT = -1
        private const val SLIPS = 8
    }
}
