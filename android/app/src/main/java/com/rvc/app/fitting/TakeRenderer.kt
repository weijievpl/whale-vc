/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import com.rvc.app.OfflineRenderPlan
import kotlin.math.max
import kotlin.math.min

/** 一台按块干活的变声引擎：喂一块，过一会儿吐一块。 */
internal interface BlockEngine {
    /** 每块多少样本，吃进和吐出一样多。 */
    val hop: Int
    /** 吐出来的比吃进去的晚多少样本。 */
    val latency: Int
    /** 引擎回看多长：先喂这么多静音，上一次留下的声音就进不了这一次。 */
    val history: Int

    /** [block] 交进去就可以复用。返回 false 表示引擎没有收下。 */
    fun submit(block: FloatArray): Boolean

    /** 等下一块，最多等 [waitMs] 毫秒，没等到返回 null。 */
    fun poll(waitMs: Long): FloatArray?
}

/** 拿同一台引擎把一段录音变成成品。引擎不用重开：开头垫的静音几乎不花时间，又正好把旧历史清掉。 */
internal object TakeRenderer {
    /** 一块在听、一块在唱，再多喂也不会更快。 */
    const val IN_FLIGHT = 2
    const val REFUSED = "引擎没有接住这段声音，再点一次试试"
    const val STUCK = "引擎很久没有回应，关掉这一页再试一次"

    private const val POLL_MS = 100L

    /**
     * 成品写进 [into]，和 [take] 一样长、逐点对齐；每写好一截就用 [onReady] 报一共写到哪儿。
     * [cancelled] 变真后不再喂新的，等已经喂进去的全部吐出来才返回，下一次用时引擎是干净的。
     */
    fun render(engine: BlockEngine, take: FloatArray, into: FloatArray, cancelled: () -> Boolean, onReady: (Int) -> Unit) {
        require(into.size == take.size)
        val hop = engine.hop
        val lead = (engine.history + hop - 1) / hop
        val total = lead + OfflineRenderPlan.hopsFor(take.size.toLong(), hop, engine.latency).toInt()
        val block = FloatArray(hop)
        var sent = 0
        var received = 0
        var ready = 0
        var waited = 0L
        while (true) {
            while (sent < total && sent - received < IN_FLIGHT && !cancelled()) {
                block.fill(0f)
                overlap(take, (sent - lead) * hop, block) { from, to, at -> take.copyInto(block, at, from, to) }
                if (!engine.submit(block)) throw FittingError(REFUSED)
                sent++
            }
            if (received == sent) return
            val made = engine.poll(POLL_MS)
            if (made == null) {
                waited += POLL_MS
                if (waited >= OfflineRenderPlan.BLOCK_TIMEOUT_MS) throw FittingError(STUCK)
                continue
            }
            waited = 0L
            val start = (received - lead) * hop - engine.latency
            received++
            overlap(into, start, made) { from, to, at -> made.copyInto(into, from, at, at + to - from) }
            val now = (start + hop).coerceIn(0, into.size)
            if (now > ready) {
                ready = now
                onReady(now)
            }
        }
    }

    /** [block] 摆在 [line] 的 [start] 处，两者重叠的是 [line] 的哪一段（from 到 to），对应 [block] 的哪里（at）。 */
    private inline fun overlap(line: FloatArray, start: Int, block: FloatArray, copy: (from: Int, to: Int, at: Int) -> Unit) {
        val from = max(start, 0)
        val to = min(start + block.size, line.size)
        if (to > from) copy(from, to, from - start)
    }
}
