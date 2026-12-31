/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import java.util.concurrent.atomic.AtomicLongArray

/**
 * T-220：一个「录音位置」：高位是第几段连续录音，低 40 位是这次变声录到的第几个样本（48 kHz）。
 * 样本号从头到尾只增不减，换了麦克风、录音断过就换一段：两段之间的话接不到一起，旧段的判断也管不到新段。
 */
internal object HeardAt {
    /** 不知道对应哪一刻的录音。 */
    const val NONE = -1L
    private const val BITS = 40

    fun of(stretch: Int, sample: Long): Long = (stretch.toLong() shl BITS) or sample

    fun stretch(at: Long): Int = (at ushr BITS).toInt()

    fun shift(at: Long, samples: Int): Long = if (at == NONE) NONE else at + samples
}

/** 给录到的每个样本编号。只由采集线程用，不分配。 */
internal class CaptureClock {
    private var stretch = 0
    // 不从 0 开始：往回数一个推理窗口也不会数到上一段里去。
    private var sample = LEAD

    /** 又录到 [n] 个样本，返回最后一个之后的位置。 */
    fun took(n: Int): Long {
        sample += n
        return HeardAt.of(stretch, sample)
    }

    /** 接下来录到的和前面接不上。 */
    fun broke() {
        stretch = (stretch + 1) and STRETCHES
    }

    private companion object {
        const val LEAD = 1L shl 20
        const val STRETCHES = 0x3F_FFFF
    }
}

/** 降噪攒着还没吐出来的样本：录音偶尔读得短，它凑不满一帧就先留着，出来的声音要再往前算这么多。只由采集线程用。 */
internal class HeldBack {
    private var held = 0

    /** 送进去 [taken] 个、出来 [gave] 个以后，里面还攒着多少。 */
    fun after(taken: Int, gave: Int): Int {
        held = (held + taken - gave).coerceAtLeast(0)
        return held
    }

    fun reset() {
        held = 0
    }
}

/**
 * T-220：播放环里的第几个样本，是哪一刻录到的话变来的。合成线程每写一段记一笔，播放线程照着查。
 * 固定大小、不取锁：先写好一格再加 [head]；读的一边落后太多就从还在的那一格接着看。
 */
internal class HeardSpans {
    private val from = AtomicLongArray(SPANS)
    private val at = AtomicLongArray(SPANS)
    @Volatile private var head = 0
    private var tail = 0

    /** 从环里第 [position] 个样本起，是从录音位置 [heard] 开始的那一段。只由写环的一边调，要在写进环之前。 */
    fun put(position: Long, heard: Long) {
        val slot = head % SPANS
        from.set(slot, position)
        at.set(slot, heard)
        head++
    }

    /** 播放线程：环里第 [position] 个样本是哪一刻录到的；[position] 只会往前走。 */
    fun find(position: Long): Long {
        val until = head
        // 最老的那一格随时可能被改写，留一格余地。
        if (until - tail >= SPANS) tail = until - SPANS + 1
        while (tail + 1 < until && from.get((tail + 1) % SPANS) <= position) tail++
        if (tail >= until) return HeardAt.NONE
        val start = from.get(tail % SPANS)
        val heard = at.get(tail % SPANS)
        // 读的这会儿写的一边转了一整圈：两个数可能不是同一段的，当作不知道。
        if (head - tail >= SPANS) return HeardAt.NONE
        if (heard == HeardAt.NONE || start > position) return HeardAt.NONE
        return heard + (position - start)
    }

    private companion object {
        const val SPANS = 32
    }
}
