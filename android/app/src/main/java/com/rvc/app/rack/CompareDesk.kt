/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * T-205：机架页「对比 / 盲听」那一排（纯 JVM，只在主线程上用）。把 [RackCompare] 的决定交给正在跑的后级；
 * 变声停了、后级换了一代、机架关了，正在比的就作废。它只看、只切，绝不开麦克风，也不动耳返。
 */
internal class CompareDesk(private val stage: Stage, coin: () -> Boolean = { kotlin.random.Random.nextBoolean() }) {
    /** 正在跑的后级，见 [LiveRack]。 */
    interface Stage {
        /** 正在变声。 */
        val live: Boolean

        /** 返回算在第几代头上；null = 比不了。 */
        fun compare(side: RackSide, match: Boolean): Int?
        fun read(into: RackReadings): Boolean
    }

    /** 界面看到的。盲听没揭晓时，这里头没有任何一项说得出哪个是哪个。 */
    data class Look(
        val ready: Boolean = false,
        /** 比不了的原因。 */
        val why: String? = null,
        /** 正听着没加工的那一边；盲听时恒为 false。 */
        val onDry: Boolean = false,
        /** 盲听里正听着 1 还是 2；没在盲听是 0。 */
        val hearing: Int = 0,
        val match: RackReadings.Match = RackReadings.Match.OFF,
        /** 上一次盲听的结果，或者为什么作废。 */
        val said: String? = null,
    ) {
        val blind: Boolean get() = hearing != 0
    }

    private val compare = RackCompare(coin)
    private val readings = RackReadings()
    private var epoch = 0
    private var why: String? = NOT_LIVE
    private var said: String? = null
    private val _look = MutableStateFlow(Look(why = why))
    val look: StateFlow<Look> = _look.asStateFlow()

    /** 每 100 毫秒看一眼。[polishing] = 机架开着；[slow] = 上次手机跟不上，后级退回了旧位置。 */
    fun watch(polishing: Boolean, slow: Boolean) {
        val live = stage.live
        val seen = live && stage.read(readings)
        why = when {
            !live -> NOT_LIVE
            !seen -> if (slow) TOO_SLOW else OLD_PLACE
            !polishing -> RACK_OFF
            else -> null
        }
        if (compare.active && (why != null || readings.epoch != epoch)) {
            said = if (compare.blind) "中途断了，这次盲听不算" else null
            compare.reset()
            if (seen) send()
        }
        tell()
    }

    // ---- 对比

    fun press(atMs: Long) {
        if (why == null) compare.press(atMs)
    }

    /** 按住够久了：临时听另一边。 */
    fun held(atMs: Long) = change { compare.tick(atMs) }

    fun release(atMs: Long) = change { compare.release(atMs) }

    fun cancelPress() = change { compare.cancel() }

    /** 读屏点一下。 */
    fun flip() = change {
        if (why != null || compare.blind) return@change false
        compare.choose(!compare.onDry)
        true
    }

    // ---- 盲听

    fun startBlind() = change {
        if (why != null) return@change false
        said = null
        compare.startBlind()
        true
    }

    fun hear(which: Int) = change {
        val before = compare.hearing
        compare.hear(which)
        compare.hearing != before
    }

    fun answer(pick: RackCompare.Pick) = change {
        val verdict = compare.answer(pick, if (stage.read(readings)) readings.match else RackReadings.Match.OFF) ?: return@change false
        said = tellVerdict(verdict)
        true
    }

    /** 离开这一页、切到后台、换音色：回到平时的样子。 */
    fun leave() {
        val was = compare.active
        compare.reset()
        said = null
        if (was) send()
        tell()
    }

    private inline fun change(step: () -> Boolean) {
        if (step()) send()
        tell()
    }

    private fun send() {
        val order = compare.order
        epoch = stage.compare(order.side, order.match) ?: epoch
    }

    private fun tell() {
        _look.value = Look(
            ready = why == null, why = why,
            onDry = !compare.blind && compare.onDry, hearing = compare.hearing,
            match = if (compare.blind) readings.match else RackReadings.Match.OFF, said = said,
        )
    }

    companion object {
        const val NOT_LIVE = "开启变声后对比"
        const val RACK_OFF = "机架关着，没有可比的"
        const val TOO_SLOW = "上次手机跟不上，已退回旧的处理方式，比不了"
        const val OLD_PLACE = "这次变声用的是旧的处理方式，比不了"

        fun tellVerdict(v: RackCompare.Verdict): String = buildString {
            append(if (v.firstWasPolished) "① 是润色过的，② 是没加工的。" else "② 是润色过的，① 是没加工的。")
            append(
                when (v.prefersPolished) {
                    true -> "你更喜欢润色过的"
                    false -> "你更喜欢没加工的"
                    null -> "你听不出差别"
                },
            )
            if (!v.counts) append("。两边音量没配平，这次只能参考")
        }

        fun matchLine(match: RackReadings.Match): String = when (match) {
            RackReadings.Match.DONE -> "两边音量已配平，来回听听看"
            RackReadings.Match.UNEVEN -> "两边音量差得太多，配不平，只能参考"
            else -> "正在配平音量，请说几句话"
        }
    }
}
