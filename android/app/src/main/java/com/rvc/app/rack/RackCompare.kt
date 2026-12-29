/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

/**
 * T-205：「对比」和「盲听」（纯 JVM，只在主线程上用）。它只决定现在该听哪一边，不碰参数，也不存任何东西。
 *
 * 对比：点一下听另一边，再点一下回来；按住 [HOLD_MS] 毫秒是临时听一下，松手（或手势被抢走）就回到按下之前，不再算点了一下。
 * 盲听：两边随机编成 ① ②，音量配平。选完才揭晓，在那之前这个对象不说哪个是哪个。
 */
internal class RackCompare(private val coin: () -> Boolean = { kotlin.random.Random.nextBoolean() }) {
    /** 该交给后级的话。 */
    data class Order(val side: RackSide, val match: Boolean)

    enum class Pick { FIRST, SECOND, SAME }

    /** 揭晓。[counts] = 两边配平过、听够了，这一票才算数。 */
    data class Verdict(val firstWasPolished: Boolean, val prefersPolished: Boolean?, val counts: Boolean)

    private var locked = false
    private var held = false
    private var pressedAt = NEVER
    /** 盲听时 ① 是不是润色过的那边；null = 没在盲听。 */
    private var firstIsPolished: Boolean? = null

    /** 盲听里现在听的是 ① 还是 ②；没在盲听是 0。 */
    var hearing = 0
        private set

    val blind: Boolean get() = firstIsPolished != null

    /** 正听着没加工的那一边。盲听的时候不能问。 */
    val onDry: Boolean get() = if (blind) error("盲听还没揭晓") else locked != held

    /** 正在比；false = 平时的样子。 */
    val active: Boolean get() = blind || locked || held

    val order: Order
        get() = when (val first = firstIsPolished) {
            null -> Order(if (locked != held) RackSide.DRY else RackSide.COMMITTED, match = false)
            else -> Order(if ((hearing == 1) == first) RackSide.POLISHED else RackSide.DRY, match = true)
        }

    // ---- 对比

    fun press(atMs: Long) {
        if (!blind && pressedAt == NEVER) pressedAt = atMs
    }

    /** 按着的时候按时间来问；true = 从这一刻起临时听另一边。 */
    fun tick(atMs: Long): Boolean {
        if (pressedAt == NEVER || held || atMs - pressedAt < HOLD_MS) return false
        held = true
        return true
    }

    /** 松手。true = 要听的那一边变了。 */
    fun release(atMs: Long): Boolean {
        if (pressedAt == NEVER) return false
        val long = held || atMs - pressedAt >= HOLD_MS
        val flipped = held || !long
        if (!long) locked = !locked
        held = false
        pressedAt = NEVER
        return flipped
    }

    /** 手势被抢走。true = 要听的那一边变了。 */
    fun cancel(): Boolean {
        val flipped = held
        held = false
        pressedAt = NEVER
        return flipped
    }

    /** 读屏用：直接选一边。 */
    fun choose(dry: Boolean) {
        if (blind) return
        cancel()
        locked = dry
    }

    // ---- 盲听

    fun startBlind() {
        reset()
        firstIsPolished = coin()
        hearing = 1
    }

    fun hear(which: Int) {
        if (blind && (which == 1 || which == 2)) hearing = which
    }

    /** 选完揭晓，回到平时。没在盲听返回 null。 */
    fun answer(pick: Pick, match: RackReadings.Match): Verdict? {
        val first = firstIsPolished ?: return null
        reset()
        return Verdict(
            firstWasPolished = first,
            prefersPolished = when (pick) {
                Pick.FIRST -> first
                Pick.SECOND -> !first
                Pick.SAME -> null
            },
            counts = match == RackReadings.Match.DONE,
        )
    }

    /** 离开这一页、换音色、停了变声、换了一代：回到平时，盲听作废。 */
    fun reset() {
        locked = false
        held = false
        pressedAt = NEVER
        firstIsPolished = null
        hearing = 0
    }

    companion object {
        const val HOLD_MS = 180L
        private const val NEVER = Long.MIN_VALUE
    }
}
