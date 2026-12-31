/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-215：有线耳机上把 AudioTrack 真正用着的缓冲收小一点（纯 JVM，只归播放线程）。
 *
 * 建轨时要的容量不变，只改有效的那一截：开始时 [RUNGS_MS] 的第一档，一分钟没出过问题再收到下一档。
 * 收小以后声卡少压着的那部分会退回播放环，总的延迟没有变，要靠 [BacklogCatchUp] 趁停顿裁掉才算真的快了。
 *
 * 播放线程写声卡时会等到有空位才返回，注入也在这条线程上：一下子收小 80 毫秒，对方就会听到 80 毫秒的窟窿。
 * 所以每半秒只收 5 毫秒（凑成声卡一次取的整数倍，最多 10 毫秒），放大也是一点一点来；只有声卡那头本来就空着（没开始放、静音）时才一步到位。
 *
 * 一分钟里声卡断两次流，或者播放环连着缺两拍：退回上一档，这次变声不再收。蓝牙、外放、没问到走哪里的，一律不动。
 */
internal class TrackSlimmer(private val stock: Int, burst: Int, private val rate: Int) {
    /** 声卡一次取太多的，收一步就要等很久，不收。 */
    private val usable = stock > 0 && burst in 1..rate / 100
    private val grain = burst.coerceAtLeast(1)
    private val shrink = whole(rate / 200)
    private val grow = whole(rate / 100)

    /** 现在读回来的有效缓冲。 */
    @Volatile var frames = stock
        private set
    /** 第几档；-1 = 系统给多少用多少。 */
    @Volatile var rung = STOCK
        private set
    /** 这次变声不再收，以及为什么。 */
    @Volatile var stop: Stop? = null
        private set

    enum class Stop(val label: String) {
        UNDERRUN("一分钟里声卡断了两次流"), DRY("播放环连着缺了两拍"), REFUSED("系统没按要的给")
    }

    private var stuck = false
    private var steady = 0
    private var held = 0
    private var turn = -1
    private var seenUnderruns = -1
    private var sinceUnderrun = MINUTE
    private var dryBeats = 0
    private var worstDry = 0

    /** 还没开始放：有线就直接从第一档起步。返回要改成多少帧，0 = 不改。 */
    fun begin(wired: Boolean): Int {
        if (wired) climb()
        return walk(idle = true)
    }

    /** 每一拍：[dry] 播放环没给够。 */
    fun beat(dry: Boolean) {
        dryBeats = if (dry) dryBeats + 1 else 0
        if (dryBeats > worstDry) worstDry = dryBeats
    }

    /**
     * 每半秒来一次。[writing] 正往声卡里写，[underruns] 声卡一共断过几次流，[turn] 换了一台引擎就会变。
     * 返回要改成多少帧，0 = 不改；改完把结果交给 [answered]。
     */
    fun check(wired: Boolean, writing: Boolean, underruns: Int, turn: Int): Int {
        val fresh = if (seenUnderruns < 0) 0 else (underruns - seenUnderruns).coerceAtLeast(0)
        seenUnderruns = underruns
        val dry = worstDry
        worstDry = 0
        if (sinceUnderrun < MINUTE) sinceUnderrun++
        if (!writing || turn != this.turn) {
            // 静音时没人往声卡里写，断流的次数会自己涨；刚换引擎、刚开始那几秒也不算数。
            this.turn = turn
            steady = 0
            sinceUnderrun = MINUTE
        } else {
            steady++
        }
        if (!wired) {
            rung = STOCK
            held = 0
        } else if (steady >= SETTLE) {
            held++
            val twice = fresh >= 2 || (fresh == 1 && sinceUnderrun < MINUTE)
            if (fresh > 0) sinceUnderrun = 0
            when {
                rung > STOCK && twice -> back(Stop.UNDERRUN)
                rung > STOCK && dry >= 2 -> back(Stop.DRY)
                fresh > 0 || dry > 0 -> held = 0
                held >= (if (rung == STOCK) SETTLE else MINUTE) -> climb()
            }
        }
        return walk(idle = !writing)
    }

    /** 要了 [asked]，系统返回 [result]，再读一次是 [readBack]。没照着给就不再收，放回系统原来给的；连放回也不照着给，就停在那里。 */
    fun answered(asked: Int, result: Int, readBack: Int) {
        if (readBack > 0) frames = readBack
        if (result == asked && readBack == asked) return
        if (stop == Stop.REFUSED) stuck = true
        stop = Stop.REFUSED
        rung = STOCK
    }

    fun describe(): String = when {
        !usable -> "不收：声卡一次取得太多，或者没问到"
        rung > STOCK -> "收到 ${RUNGS_MS[rung]}ms 这一档"
        else -> "系统给多少用多少"
    } + (stop?.let { "，不再收（${it.label}）" }.orEmpty())

    private fun climb() {
        if (!usable || stop != null || rung >= RUNGS_MS.lastIndex || size(rung + 1) >= stock) return
        rung++
        held = 0
    }

    private fun back(why: Stop) {
        rung--
        stop = why
    }

    private fun walk(idle: Boolean): Int {
        val goal = if (rung == STOCK) stock else size(rung)
        return when {
            !usable || stuck || frames == goal -> 0
            idle -> goal
            frames > goal -> maxOf(goal, frames - shrink)
            else -> minOf(goal, frames + grow)
        }
    }

    private fun size(rung: Int) = whole(rate / 1000 * RUNGS_MS[rung])
    private fun whole(frames: Int) = (frames + grain - 1) / grain * grain

    companion object {
        const val STOCK = -1
        private val RUNGS_MS = intArrayOf(120, 80)
        /** 都按半秒一次数。 */
        const val SETTLE = 10
        const val MINUTE = 120
    }
}
