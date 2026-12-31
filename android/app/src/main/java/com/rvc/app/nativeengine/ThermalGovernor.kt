/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** 手机发烫时能临时省下来的一样东西。两个方法都在合成线程上调用，必须立刻返回。 */
internal interface HeatLever {
    /** 诊断报告里怎么称呼省下来的这一步。 */
    val label: String

    /** 现在省得出来吗：本来就没开的东西没得省。 */
    fun applies(): Boolean

    fun ease(on: Boolean)
}

/**
 * T-142 手机发烫时先省算力，别等到降频丢块。
 *
 * 看两样东西：系统报的热状态 [status]，和每块处理用时的 p95（占块长几成、这两分钟在不在往上爬）。
 * 热了就按 [levers] 的先后一次省一样；凉下来并且稳住一阵，再按相反的顺序一样一样还回去。
 *
 * 不来回切靠三件事：升和降的门槛不同；省完一步要等它见效（温度的惯性是分钟级的）；还回去没多久又热，
 * 下一次就多等一倍再还。因为「算得慢」才省的那一步，要用时比刚省完时又降下来一截才还，
 * 否则看到的只是省出来的那一点，一还回去又慢。
 *
 * [onBlock] 只由合成线程调用，不切换时零分配；[status] 任意线程写；[describe] 任意线程读。
 */
internal class ThermalGovernor(private val budgetMs: Int, private val levers: List<HeatLever>) {
    /** 系统报的热状态（PowerManager.THERMAL_STATUS_*）：0 不热，1 轻微，2 中等，3 起明显降频。 */
    @Volatile var status = 0
    @Volatile var enabled = true

    private class Switch(val atMs: Long, val label: String, val on: Boolean, val status: Int, val share: Int, val slope: Float)

    private val work = IntArray(SAMPLES)
    private val sorted = IntArray(SAMPLES)
    private var seen = 0
    private var judged = 0
    private val trend = FloatArray(TREND)
    private var trendSeen = 0

    private val eased = BooleanArray(levers.size)
    /** 先后省了哪几样，还的时候倒着来。 */
    private val order = IntArray(levers.size)
    /** 第几步是因为算得慢才省的（系统没报热）；以及那一步见效后的 p95。 */
    private val slowOnly = BooleanArray(levers.size)
    private val settled = IntArray(levers.size)
    @Volatile private var depth = 0
    /** 正省着几样。 */
    val easing: Int get() = depth

    private var startedMs = NEVER
    private var nextLookMs = 0L
    private var changedMs = NEVER
    private var loosenedMs = NEVER
    private var coolSinceMs = NEVER
    private var calmMs = CALM_MS
    private var warmLooks = 0

    @Volatile private var lastShare = -1
    @Volatile private var hottest = 0
    @Volatile private var switchCount = 0
    @Volatile private var recent: List<Switch> = emptyList()

    /** 一块播出去了；[workMs] = 这块花掉的处理时间，静音没算的块给 0。切换了就返回一句话给日志，平时 null。 */
    fun onBlock(nowMs: Long, workMs: Long): String? {
        if (!enabled) return null
        if (workMs > 0) work[seen++ % SAMPLES] = min(workMs, MAX_WORK_MS).toInt()
        if (startedMs == NEVER) {
            startedMs = nowMs
            nextLookMs = nowMs + LOOK_MS
        }
        if (nowMs < nextLookMs) return null
        nextLookMs = nowMs + LOOK_MS
        // 会话交接时别处会把省电请求清掉，这里每次都按自己的账再说一遍。
        for (i in eased.indices) levers[i].ease(eased[i])
        return look(nowMs)
    }

    private fun look(now: Long): String? {
        val heat = status
        hottest = max(hottest, heat)
        // 停顿里没有新的用时，旧的不能当成现在的。
        val p95 = if (seen != judged) p95() else -1
        judged = seen
        val known = p95 >= 0
        var slope = 0f
        if (known) {
            trend[trendSeen++ % TREND] = p95.toFloat()
            slope = slope()
            if (depth > 0 && settled[depth - 1] < 0 && seen >= SAMPLES) settled[depth - 1] = p95
        }
        val share = if (known) p95 * 100 / budgetMs else 0
        lastShare = if (known) share else -1
        val rising = known && slope * LOOK_S * min(trendSeen, TREND) >= budgetMs * RISE_SPAN
        val hot = heat >= STATUS_HOT || share >= HOT_SHARE
        val soon = rising && share >= RISE_SHARE && (p95 + slope * AHEAD_S) * 100f / budgetMs >= HOT_SHARE
        if (hot || heat >= STATUS_WARM || share >= WARM_SHARE || soon) {
            coolSinceMs = NEVER
            warmLooks++
            val wait = if (hot) HOT_WAIT_MS else WARM_WAIT_MS
            if (changedMs != NEVER && now - changedMs < wait) return null
            if (!hot && warmLooks < WARM_LOOKS) return null
            return tighten(now, heat, share, slope)
        }
        warmLooks = 0
        if (depth == 0) return null
        val at = depth - 1
        val easier = !slowOnly[at] || (known && settled[at] >= 0 && (settled[at] - p95) * 100 >= EASED_SHARE * budgetMs)
        if (heat > STATUS_LIGHT || rising || !easier || share >= COOL_SHARE) {
            coolSinceMs = NEVER
            return null
        }
        if (coolSinceMs == NEVER) coolSinceMs = now
        // 还有一点温就多等两倍：离下一次报热不远。
        val calm = if (heat == STATUS_LIGHT) calmMs * 3 else calmMs
        if (now - coolSinceMs < calm) return null
        return loosen(now, heat, share, slope)
    }

    private fun tighten(now: Long, heat: Int, share: Int, slope: Float): String? {
        var next = -1
        for (i in eased.indices) if (next < 0 && !eased[i] && levers[i].applies()) next = i
        if (next < 0) return null
        if (loosenedMs != NEVER && now - loosenedMs < RELAPSE_MS) calmMs = min(calmMs * 2, CALM_MAX_MS)
        order[depth] = next
        slowOnly[depth] = heat < STATUS_WARM
        settled[depth] = -1
        depth++
        return switched(next, true, now, heat, share, slope)
    }

    private fun loosen(now: Long, heat: Int, share: Int, slope: Float): String {
        depth--
        loosenedMs = now
        return switched(order[depth], false, now, heat, share, slope)
    }

    private fun switched(which: Int, on: Boolean, now: Long, heat: Int, share: Int, slope: Float): String {
        eased[which] = on
        levers[which].ease(on)
        changedMs = now
        // 前后两种开销不能混在一起算。
        seen = 0
        judged = 0
        trendSeen = 0
        warmLooks = 0
        coolSinceMs = NEVER
        val event = Switch(now - startedMs, levers[which].label, on, heat, share, slope)
        switchCount++
        recent = (recent + event).takeLast(KEEP)
        return line(event)
    }

    /** 最近一批块里排在 95% 那一块的用时；不够看就返回 -1。 */
    private fun p95(): Int {
        val count = min(seen, SAMPLES)
        if (count < FEW) return -1
        System.arraycopy(work, 0, sorted, 0, count)
        java.util.Arrays.sort(sorted, 0, count)
        return sorted[(count - 1) * 95 / 100]
    }

    /** 最近两分钟 p95 的走势，毫秒 / 秒（最小二乘）；不到一分钟不下结论。 */
    private fun slope(): Float {
        val count = min(trendSeen, TREND)
        if (count < TREND_FEW) return 0f
        val first = trendSeen - count
        var mean = 0f
        for (i in 0 until count) mean += trend[(first + i) % TREND]
        mean /= count
        val mid = (count - 1) / 2f
        var up = 0f
        var spread = 0f
        for (i in 0 until count) {
            up += (i - mid) * (trend[(first + i) % TREND] - mean)
            spread += (i - mid) * (i - mid)
        }
        return up / spread / LOOK_S
    }

    /** 诊断报告里的一行。 */
    fun describe(): String {
        if (!enabled) return "关（对照）"
        val share = lastShare
        return buildString {
            append("系统热状态 ").append(name(status)).append("（最高 ").append(name(hottest)).append("） · 用时 p95 占块长 ")
            append(if (share < 0) "—" else "$share%")
            val now = levers.indices.filter { eased[it] }.map { levers[it].label }
            append(" · ").append(
                when {
                    now.isNotEmpty() -> "正省着：" + now.joinToString("、")
                    levers.any { it.applies() } -> "没在省"
                    else -> "这套设置没有可以临时省的"
                },
            )
            append(" · 切换 ").append(switchCount).append(" 次")
            val shown = recent
            if (shown.isNotEmpty()) append("：").append(shown.joinToString("；", transform = ::line))
        }
    }

    private fun line(e: Switch): String = String.format(
        Locale.US, "%d:%02d %s「%s」（热状态 %d，p95 %d%%，走势 %+.1f ms/分）",
        e.atMs / 60_000, e.atMs / 1000 % 60, if (e.on) "开始省" else "还回", e.label, e.status, e.share, e.slope * 60f,
    )

    private fun name(status: Int): String = "$status " + when (status) {
        0 -> "不热"
        1 -> "轻微"
        2 -> "中等"
        3 -> "严重"
        else -> "危急"
    }

    companion object {
        /** 每 5 秒看一次；一次看最近 100 块，少于 20 块不看用时。 */
        const val LOOK_MS = 5_000L
        private const val LOOK_S = 5f
        private const val SAMPLES = 100
        private const val FEW = 20
        private const val TREND = 24
        private const val TREND_FEW = 12
        private const val MAX_WORK_MS = 60_000L

        private const val STATUS_LIGHT = 1
        private const val STATUS_WARM = 2
        private const val STATUS_HOT = 3
        /** 都是 p95 占块长的百分比。真机标准档平时就在 67% 上下，所以 75% 以下都算正常。 */
        private const val HOT_SHARE = 90
        private const val WARM_SHARE = 80
        private const val RISE_SHARE = 60
        private const val COOL_SHARE = 75
        private const val EASED_SHARE = 10
        /** 两分钟里爬了块长的一成才叫在爬；照这个走势 60 秒后会到 90% 就先省。 */
        private const val RISE_SPAN = 0.10f
        private const val AHEAD_S = 60f

        private const val WARM_LOOKS = 2
        const val HOT_WAIT_MS = 15_000L
        const val WARM_WAIT_MS = 90_000L
        const val CALM_MS = 60_000L
        const val CALM_MAX_MS = 600_000L
        private const val RELAPSE_MS = 600_000L
        private const val KEEP = 12
        private const val NEVER = Long.MIN_VALUE
    }
}
