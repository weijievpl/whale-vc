/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import java.util.concurrent.atomic.AtomicLongArray

/**
 * T-220：旁路写、播放线程读的判断记录。每条说的是「从录音位置 at 起，压还是不压，最晚管到哪里」。
 * 播放比录音晚几百毫秒，所以要留最近的几条，按正在播的那句话去找；读的一边不取锁、不等、不分配。
 */
internal class VerdictBoard {
    private val at = AtomicLongArray(SLOTS)
    /** 压到哪里为止；[OPEN] = 不压。 */
    private val until = AtomicLongArray(SLOTS)
    @Volatile private var head = 0
    private var last = HeardAt.NONE

    /** 从 [from] 起不压。 */
    fun open(from: Long) = put(from, OPEN)

    /** 从 [from] 起压着，过了 [expires] 还没有新的判断就作废。 */
    fun hold(from: Long, expires: Long) = put(from, expires)

    private fun put(from: Long, expires: Long) {
        // 位置只往前走，找的时候才能从新到旧、碰到第一条就停。
        val start = maxOf(from, last)
        last = start
        val slot = head % SLOTS
        at.set(slot, start)
        until.set(slot, expires)
        head++
    }

    /** 播放线程：正在播的是 [heard] 那一刻录到的话，该怎么办。只看已经公布、同一段录音、不晚于它的最近一条。 */
    fun look(heard: Long): Int {
        val newest = head
        var n = newest - 1
        while (n >= 0 && newest - n < SLOTS) {
            val slot = n % SLOTS
            val start = at.get(slot)
            val expires = until.get(slot)
            // 正看着的这一格被改写了：旁路已经往前跑了一整圈，这次当作没有。
            if (head - n >= SLOTS) return NOTHING
            if (start <= heard) {
                if (HeardAt.stretch(start) != HeardAt.stretch(heard)) return NOTHING
                return if (expires == OPEN) PASS else if (heard <= expires) PRESS else EXPIRED
            }
            n--
        }
        return NOTHING
    }

    companion object {
        /** 还没有能用的判断。 */
        const val NOTHING = 0
        const val PASS = 1
        const val PRESS = 2
        /** 说过要压，可是太久没有新的判断，不能再信。 */
        const val EXPIRED = 3
        private const val OPEN = -1L
        private const val SLOTS = 64
    }
}
