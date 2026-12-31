/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/**
 * T-215：本机 AudioTrack 那一头的水位（纯 JVM）。容量是建轨时要的，有效缓冲是系统现在真让用的，两个不是一回事。
 * [unplayed] 把播放环里排着的和声卡还没取走的加在一起：只把声音从声卡挪回播放环，这个数不会变小。
 *
 * 只由播放线程写，每半秒抄一次，不分配；生成报告的线程只读。
 */
internal class TrackGauge(private val sampleRate: Int) {
    @Volatile var capacityFrames = UNKNOWN
        private set
    /** 刚建好时系统给的有效缓冲。 */
    @Volatile var openedFrames = UNKNOWN
        private set
    /** 现在读回来的有效缓冲。 */
    @Volatile var effectiveFrames = UNKNOWN
        private set
    /** 系统说声卡一次取多少。 */
    @Volatile var burstFrames = UNKNOWN
        private set
    @Volatile var unplayed = UNKNOWN
        private set
    @Volatile var leastUnplayed = UNKNOWN
        private set
    @Volatile var mostUnplayed = UNKNOWN
        private set

    fun opened(capacity: Int, effective: Int, burst: Int) {
        capacityFrames = known(capacity)
        openedFrames = known(effective)
        effectiveFrames = known(effective)
        burstFrames = known(burst)
    }

    /**
     * [written] 本机一共写成了多少帧，[head] 是 AudioTrack 的播放位置（32 位，放久了会绕回来），
     * [queued] 播放环里还排着多少样本。
     */
    fun sample(effective: Int, written: Long, head: Int, queued: Int) {
        effectiveFrames = known(effective)
        // 静音时两边都停着不动，差值不变。差值不该超过容量，超过就是读数对不上，这一次不算。
        val held = (written - head.toLong()) and 0xFFFF_FFFFL
        if (held > capacityFrames) return
        val now = held.toInt() + queued.coerceAtLeast(0)
        unplayed = now
        if (leastUnplayed == UNKNOWN || now < leastUnplayed) leastUnplayed = now
        if (now > mostUnplayed) mostUnplayed = now
    }

    fun describe(): String {
        if (effectiveFrames == UNKNOWN) return "未测"
        return "有效缓冲 ${size(effectiveFrames)}，刚建好时 ${size(openedFrames)}，容量 ${size(capacityFrames)}，声卡一次取 ${size(burstFrames)}" +
            " | 还没播的（播放环＋声卡）" + if (unplayed == UNKNOWN) "未测" else "现在 ${ms(unplayed)}，最少 ${ms(leastUnplayed)}，最多 ${ms(mostUnplayed)}"
    }

    private fun known(frames: Int) = if (frames > 0) frames else UNKNOWN
    private fun size(frames: Int) = if (frames == UNKNOWN) "没问到" else "$frames 帧/${ms(frames)}"
    private fun ms(frames: Int) = String.format(Locale.ROOT, "%.1fms", frames * 1000.0 / sampleRate)

    companion object {
        const val UNKNOWN = -1
    }
}
