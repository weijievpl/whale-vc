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
internal class VoiceOutlet(private val ring: OutputSpscRing) {
    private val writers = Any()
    private var onAir: Any? = null
    /** 环里这个位置以前的都不再播。只在 [writers] 锁里改，改完才加 [handovers]。 */
    @Volatile private var fence = 0L
    /** 出声的换过几回。只比 [fence] 会漏：换的前后环里一个样本都没多写，那个数就没变。 */
    @Volatile private var handovers = 0
    /** 拒收了几段迟到的，诊断用。 */
    @Volatile var refused = 0L
        private set

    // 以下只归播放线程。
    /** T-205：[read] 上一次取到的这一块，属于第几回、第一个样本是写进环里的第几个。 */
    var turn = 0
        private set
    var position = 0L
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
        val accepted = ring.write(samples)
        mark?.set(before, accepted)
        accepted
    }

    /**
     * 播放线程：取一块。返回取到多少，不够的部分由环淡出补上。
     * [SILENT] = 没有引擎该出声，或者新引擎还没说第一句：整块是零，也不算断了一次。
     * 正取着的时候被叫停，这一块也作废；已经交出去的收不回来，所以停下最多晚一块（约 20 毫秒）。
     */
    fun read(dst: FloatArray): Int {
        val now = handovers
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
        val got = ring.read(dst)
        if (handovers == turn) return got
        ring.hush()
        dst.fill(0f)
        return SILENT
    }

    /** T-215：一台引擎最近一段写进播放环时的水位，单位是样本。只由写的那条线程改，每台引擎各拿一个。 */
    class QueueMark {
        /** 写之前还排着多少：这才是真正的余量。 */
        @Volatile var before = NONE
            private set
        /** 写之后排着多少，等于 [before] 加上收下的这一段。 */
        @Volatile var after = NONE
            private set

        internal fun set(before: Int, accepted: Int) {
            this.before = before
            after = before + accepted
        }

        internal fun clear() {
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
    }
}
