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
    /** 环里这个位置以前的都不再播。只在 [writers] 锁里改。 */
    @Volatile private var fence = 0L
    /** 拒收了几段迟到的，诊断用。 */
    @Volatile var refused = 0L
        private set

    // 以下只归播放线程。
    private var cut = 0L
    private var waiting = true

    /** 从这一刻起轮到 [ticket] 出声，它之前写进环里的一概作废；null = 谁都不许出声。任意线程。 */
    fun admit(ticket: Any?) = synchronized(writers) {
        if (onAir !== ticket) {
            onAir = ticket
            fence = ring.written()
        }
    }

    /** 合成线程：写一段。返回写进去多少；[REFUSED] = 现在不轮到它，一个样本都没写。 */
    fun write(ticket: Any, samples: FloatArray): Int = synchronized(writers) {
        if (onAir === ticket) ring.write(samples) else REFUSED.also { refused++ }
    }

    /**
     * 播放线程：取一块。返回取到多少，不够的部分由环淡出补上。
     * [SILENT] = 没有引擎该出声，或者新引擎还没说第一句：整块是零，也不算断了一次。
     * 正取着的时候被叫停，这一块也作废；已经交出去的收不回来，所以停下最多晚一块（约 20 毫秒）。
     */
    fun read(dst: FloatArray): Int {
        val from = fence
        if (from != cut) {
            cut = from
            ring.dropTo(from)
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
        val got = ring.read(dst)
        if (fence == cut) return got
        ring.hush()
        dst.fill(0f)
        return SILENT
    }

    companion object {
        const val REFUSED = -1
        const val SILENT = -1
    }
}
