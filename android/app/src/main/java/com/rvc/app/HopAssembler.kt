/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-196：把 20 毫秒一小段的录音攒成引擎要的一整段（推理线程独占，纯 JVM，除了换档不分配）。
 *
 * 录音中间断过（写满了、跳过了旧的、换了麦克风）时，手上没攒满的半段当场丢掉：
 * 断口两边不能拼进同一段，不然一段里前半截是老麦克风、后半截是新麦克风。
 */
internal class HopAssembler(samples: Int) {
    private var hop = FloatArray(samples)
    private var filled = 0
    private var breaks = 0L

    /** 换了一台引擎：一段的长度可能不一样，从头攒。 */
    fun restart(samples: Int) {
        if (hop.size != samples) hop = FloatArray(samples)
        filled = 0
    }

    /** 放进新的一小段之前问一次，[seen] 是录音环读到现在断过几次。返回 true = 刚断过，要告诉引擎后面的接不上前面。 */
    fun broke(seen: Long): Boolean {
        if (seen == breaks) return false
        breaks = seen
        filled = 0
        return true
    }

    /** 从 [src] 的 [from] 开始放，最多放到 [end]，满了就停。返回放了多少。 */
    fun take(src: FloatArray, from: Int, end: Int): Int {
        val n = minOf(hop.size - filled, end - from)
        System.arraycopy(src, from, hop, filled, n)
        filled += n
        return n
    }

    /** 攒满了就交出这一段，并从头攒下一段；没满返回 null。数组会重复用，交出去的要当场用完。 */
    fun whole(): FloatArray? {
        if (filled < hop.size) return null
        filled = 0
        return hop
    }
}
