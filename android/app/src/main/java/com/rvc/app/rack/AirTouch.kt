/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import kotlin.math.floor
import kotlin.math.min

/**
 * T-205：「空气感」三档。只动第五段均衡（8–14 kHz）和去齿音，别的都不碰。
 *
 * 提多少先看还剩多少余量：和别的几段、压缩的补偿加在一起不超过 [RackHeadroom.FREE_DB]，不靠后面的保护硬压。
 * 高处提得越多，齿音收得越紧：轻轻的气声提起来，「嘶」「呲」这种响的反而会被按住。
 */
internal enum class AirTouch(
    val title: String,
    val note: String,
    private val air: Band,
    private val deesserThresholdDb: Float,
    private val deesserMaxCutDb: Float,
) {
    DRY("干爽贴耳", "收掉一点气，像贴着话筒说", Band(9_000f, -2f, 0.80f), -28f, 6f),
    SOFT("轻柔气声", "尾音里多一点呼吸", Band(10_000f, 2.5f, 0.70f), -31f, 8f),
    OPEN("通透空气感", "最高的一截打开，不再像隔着一层", Band(12_000f, 4f, 0.60f), -33f, 10f),
    ;

    /** 换到这一档。点两次和点一次一样，从哪一档换过来也一样。它动的是页面上的第五段，均衡被整个换掉过的话先回到五段。 */
    fun on(live: EchidnaRack.Params): EchidnaRack.Params {
        val top = EchidnaRack.EQ_HZ.lastIndex
        // 均衡本来关着、或者被换掉过的话，前四段写着的数现在听不见，别因为开了空气感就冒出来。
        val heard = live.eqOn && live.proBands == null
        val rest = live.split().fiveBands().copy(
            masterEnabled = true, eqOn = true,
            eqGains = List(top + 1) { if (it < top && heard) live.eqGains[it] else 0f },
        )
        val room = (RackHeadroom.FREE_DB - RackHeadroom.boostDb(rest)).coerceAtLeast(0f)
        // 余量不够时两档按比例一起少提，不会挤成一样。
        val gain = if (air.gainDb <= 0f) air.gainDb else floor(min(air.gainDb, room * air.gainDb / MOST_DB) * 10f + 0.001f) / 10f
        return rest.copy(
            eqHz = rest.eqHz.take(top) + air.hz, eqGains = rest.eqGains.take(top) + gain, eqQ = rest.eqQ.take(top) + air.q,
            deesserOn = true, deesserThresholdDb = deesserThresholdDb, deesserMaxCutDb = deesserMaxCutDb,
        )
    }

    companion object {
        /** 最通透那一档想提多少。 */
        private const val MOST_DB = 4f

        /** 现在正好是哪一档；都不是返回 null。 */
        fun of(live: EchidnaRack.Params): AirTouch? = entries.firstOrNull { heard(it.on(live)) == heard(live) }
    }
}
