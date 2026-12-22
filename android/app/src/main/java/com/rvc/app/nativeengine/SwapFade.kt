/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * T-116 P2-A4：合成出口的最后一段（合成线程独占，稳态零分配）——跨角色 30 ms 淡化放在全部后级之后。
 *
 * 记住的尾音是已经过 A4 / C3 / 后级机架的成品，所以只能和同样处理完的新一块相加；
 * 旧版在处理之前相加，旧角色的尾音会再过一遍增益、共振峰偏移和机架。
 */
internal class SwapFade {
    private val tail = FloatArray(NativeHotSwapCrossfade.FADE_SAMPLES)
    private var tailValid = false
    private var armed = false

    fun reset() {
        tail.fill(0f)
        tailValid = false
        armed = false
    }

    /** 切换点调用：新角色的第一块要和旧角色的尾音淡化。 */
    fun arm() { armed = true }

    /**
     * 处理并收尾一块：先 [process]（只处理本块自己的声音），再按需淡化，最后记住成品尾音。
     * @param ownsFade 本块是新角色产出、且允许消费淡化（旧代在途块与补静音块为 false）
     */
    inline fun finish(output: FloatArray, ownsFade: Boolean, process: () -> Unit) {
        process()
        blend(output, ownsFade)
        remember(output)
    }

    fun blend(output: FloatArray, ownsFade: Boolean) {
        if (!armed || !ownsFade) return
        armed = false
        if (tailValid) NativeHotSwapCrossfade.blendInPlace(tail, output)
    }

    /** 保留最后 30 ms 成品（不是生成器的重叠区），供下一次切换使用。 */
    fun remember(pcm: FloatArray) {
        tail.fill(0f)
        val count = minOf(tail.size, pcm.size)
        if (count > 0) System.arraycopy(pcm, pcm.size - count, tail, tail.size - count, count)
        tailValid = true
    }
}
