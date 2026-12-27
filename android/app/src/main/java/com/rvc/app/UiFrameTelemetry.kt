/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import java.util.Locale
import java.util.WeakHashMap

/**
 * Pure-Kotlin bounded ring tracker for UI frame timings (PR-A).
 *
 * Keeps zero Android framework references so percentile, deadline, and jank-rate
 * math can be exhaustively verified in plain JVM unit tests.
 */
class UiFrameTracker(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity in 1..MAX_CAPACITY) { "capacity must be in 1..$MAX_CAPACITY, got $capacity" }
    }

    data class Summary(
        val enabled: Boolean,
        val refreshHz: Float,
        val frameBudgetMs: Double,
        val totalFrames: Long,
        val retainedFrames: Int,
        val jankFrames: Long,
        val severeJankFrames: Long,
        val over16msFrames: Long,
        val over33msFrames: Long,
        val jankRatePct: Double,
        val severeJankRatePct: Double,
        val p50Ms: Double?,
        val p95Ms: Double?,
        val p99Ms: Double?,
        val maxMs: Double?,
        val layoutP95Ms: Double?,
        val drawP95Ms: Double?,
        val syncP95Ms: Double?,
        val gpuIssueP95Ms: Double?,
        val swapP95Ms: Double?,
        // 【P1 帧遥测口径】按系统给出的 DEADLINE 判定掉帧（TOTAL_DURATION 本就含排队与 GPU，不能直接比单帧预算）。
        val deadlineMissFrames: Long = 0L,
        val deadlineMissRatePct: Double = 0.0,
        val deadlineP50Ms: Double? = null,
        val unknownDelayP95Ms: Double? = null,
        val inputP95Ms: Double? = null,
        val animationP95Ms: Double? = null,
        val gpuP95Ms: Double? = null,
        val slowFrames: List<SlowFrame> = emptyList(),
        /** 同一帧被重复回调、已按帧 vsync 去重丢弃的次数。 */
        val duplicateFramesDropped: Long = 0L,
        /** 每个页面各自的帧时间，按第一次打开的先后排。 */
        val pages: List<PageSummary> = emptyList(),
    )

    /**
     * 一个页面从启动到现在的帧时间；分位数按 [PageFrames.STEP_NS] 一格取上沿。
     * [LONG_FRAME_MS] 以上的只计了个数，分位数落在里面时写 [LONG_FRAME_MS]，意思是「至少这么长」；最长的一帧另外记着，是准的。
     */
    data class PageSummary(
        val page: String,
        val frames: Long,
        val deadlineMissFrames: Long,
        val p50Ms: Double,
        val p95Ms: Double,
        val p99Ms: Double,
        val maxMs: Double,
        /** 不短于 [LONG_FRAME_MS] 的帧数。 */
        val longFrames: Long = 0L,
    ) {
        val deadlineMissRatePct: Double get() = if (frames > 0L) deadlineMissFrames * 100.0 / frames else 0.0

        /** 第 [p] 分位落在长帧里：只知道至少这么长。 */
        fun atLeast(p: Double): Boolean = ((frames - 1) * p).toLong() >= frames - longFrames
    }

    /** 超过 [SLOW_FRAME_NS] 的慢帧：当时所在页面、最近一次 UI 操作与距该操作的时间。 */
    data class SlowFrame(
        val uptimeMs: Long,
        val totalMs: Double,
        val page: String,
        val lastAction: String,
        val sinceActionMs: Long,
    )

    @Volatile var enabled: Boolean = true
    @Volatile private var refreshHz: Float = DEFAULT_REFRESH_HZ

    private val lock = Any()
    private val totalNsRing = LongArray(capacity)
    private val layoutNsRing = LongArray(capacity)
    private val drawNsRing = LongArray(capacity)
    private val syncNsRing = LongArray(capacity)
    private val gpuIssueNsRing = LongArray(capacity)
    private val swapNsRing = LongArray(capacity)
    private val deadlineNsRing = LongArray(capacity)
    private val unknownDelayNsRing = LongArray(capacity)
    private val inputNsRing = LongArray(capacity)
    private val animationNsRing = LongArray(capacity)
    private val gpuNsRing = LongArray(capacity)
    private val slowRing = arrayOfNulls<SlowFrame>(SLOW_FRAME_CAPACITY)
    private var slowCursor = 0
    private var slowCount = 0
    private var deadlineMissFrames = 0L
    /** 上面的环只留最近几秒：走到诊断页导出报告时，别的页面早被冲掉了。所以每个页面另记一份，从启动累计。 */
    private val pageFrames = ArrayList<PageFrames>(MAX_PAGES)

    private var writeCursor = 0
    private var retainedCount = 0
    private var totalFrames = 0L
    private var jankFrames = 0L
    private var severeJankFrames = 0L
    private var over16msFrames = 0L
    private var over33msFrames = 0L
    private var maxFrameNs = 0L
    /** 【慢帧去重】上一帧的 INTENDED_VSYNC 与总耗时：两者都相同即为同一帧的重复回调。 */
    private var lastVsyncNs = 0L
    private var lastTotalNs = 0L
    private var duplicateFrames = 0L

    fun updateRefreshRate(hz: Float) {
        if (hz.isFinite() && hz in 24f..240f) {
            refreshHz = hz
        }
    }

    fun currentFrameBudgetNs(): Long = (1_000_000_000.0 / refreshHz.toDouble()).toLong().coerceAtLeast(1L)

    fun reset() {
        synchronized(lock) {
            writeCursor = 0
            retainedCount = 0
            totalFrames = 0L
            jankFrames = 0L
            severeJankFrames = 0L
            over16msFrames = 0L
            over33msFrames = 0L
            maxFrameNs = 0L
            deadlineMissFrames = 0L
            slowCursor = 0
            slowCount = 0
            slowRing.fill(null)
            pageFrames.clear()
            lastVsyncNs = 0L
            lastTotalNs = 0L
            duplicateFrames = 0L
        }
    }

    /** Record one rendered frame in nanoseconds (steady state allocates nothing; only >50 ms slow frames allocate one record). */
    fun recordFrame(
        totalDurationNs: Long,
        layoutMeasureNs: Long = 0L,
        drawNs: Long = 0L,
        syncNs: Long = 0L,
        gpuIssueNs: Long = 0L,
        swapNs: Long = 0L,
        /** FrameMetrics.DEADLINE（API 31+）；0 = 系统未提供，回退到单帧预算。 */
        deadlineNs: Long = 0L,
        unknownDelayNs: Long = 0L,
        inputNs: Long = 0L,
        animationNs: Long = 0L,
        /** FrameMetrics.GPU_DURATION（API 31+）。 */
        gpuNs: Long = 0L,
        nowUptimeMs: Long = 0L,
        /** FrameMetrics.INTENDED_VSYNC_TIMESTAMP：帧的身份；0 = 未知，不参与去重。 */
        intendedVsyncNs: Long = 0L,
    ) {
        if (!enabled) return
        if (totalDurationNs <= 0L) return
        val budgetNs = currentFrameBudgetNs()
        val effectiveDeadlineNs = if (deadlineNs > 0L) deadlineNs else budgetNs
        val page = UiFrameContext.page
        // 慢帧在锁外读上下文（@Volatile 字段），锁内只做一次引用写入。
        val slow = if (totalDurationNs > SLOW_FRAME_NS) {
            val actionAt = UiFrameContext.lastActionUptimeMs
            SlowFrame(
                uptimeMs = nowUptimeMs,
                totalMs = totalDurationNs / 1_000_000.0,
                page = page,
                lastAction = UiFrameContext.lastAction,
                sinceActionMs = if (actionAt > 0L && nowUptimeMs >= actionAt) nowUptimeMs - actionAt else -1L,
            )
        } else null
        synchronized(lock) {
            // 【慢帧去重】实机报告里每条慢帧都以相同 uptime 出现两次：同一帧被回调了两次（同一 vsync、同一耗时）。
            // 按帧身份去重，统计、掉帧率与慢帧列表都只算一次；丢弃次数写进报告，便于真机确认来源。
            if (intendedVsyncNs > 0L && intendedVsyncNs == lastVsyncNs && totalDurationNs == lastTotalNs) {
                duplicateFrames++
                return
            }
            lastVsyncNs = intendedVsyncNs
            lastTotalNs = totalDurationNs
            val idx = writeCursor
            totalNsRing[idx] = totalDurationNs
            layoutNsRing[idx] = layoutMeasureNs.coerceAtLeast(0L)
            drawNsRing[idx] = drawNs.coerceAtLeast(0L)
            syncNsRing[idx] = syncNs.coerceAtLeast(0L)
            gpuIssueNsRing[idx] = gpuIssueNs.coerceAtLeast(0L)
            swapNsRing[idx] = swapNs.coerceAtLeast(0L)
            deadlineNsRing[idx] = effectiveDeadlineNs
            unknownDelayNsRing[idx] = unknownDelayNs.coerceAtLeast(0L)
            inputNsRing[idx] = inputNs.coerceAtLeast(0L)
            animationNsRing[idx] = animationNs.coerceAtLeast(0L)
            gpuNsRing[idx] = gpuNs.coerceAtLeast(0L)
            val missed = totalDurationNs > effectiveDeadlineNs
            if (missed) deadlineMissFrames++
            framesOf(page)?.record(totalDurationNs, missed)
            if (slow != null) {
                slowRing[slowCursor] = slow
                slowCursor = (slowCursor + 1) % SLOW_FRAME_CAPACITY
                if (slowCount < SLOW_FRAME_CAPACITY) slowCount++
            }

            writeCursor = (idx + 1) % capacity
            if (retainedCount < capacity) retainedCount++
            totalFrames++
            if (totalDurationNs > budgetNs) jankFrames++
            if (totalDurationNs > budgetNs * 2L) severeJankFrames++
            if (totalDurationNs > 16_666_667L) over16msFrames++
            if (totalDurationNs > 33_333_333L) over33msFrames++
            if (totalDurationNs > maxFrameNs) maxFrameNs = totalDurationNs
        }
    }

    /** 只在锁内调用。第一次打开的页面才新建一份，之后每帧零分配；还没进任何页面时的帧只算进总数。 */
    private fun framesOf(page: String): PageFrames? {
        for (i in pageFrames.indices) if (pageFrames[i].page == page) return pageFrames[i]
        if (page == UiFrameContext.NO_PAGE || pageFrames.size >= MAX_PAGES) return null
        return PageFrames(page).also { pageFrames.add(it) }
    }

    fun summary(): Summary {
        val hz = refreshHz
        val budgetMs = 1000.0 / hz.toDouble()
        val totals: LongArray
        val layouts: LongArray
        val draws: LongArray
        val syncs: LongArray
        val gpuIssues: LongArray
        val swaps: LongArray
        val deadlines: LongArray
        val unknownDelays: LongArray
        val inputs: LongArray
        val animations: LongArray
        val gpus: LongArray
        val slowList: List<SlowFrame>
        val pageList: List<PageSummary>
        val duplicates: Long
        val deadlineMiss: Long
        val tot: Long
        val jank: Long
        val severe: Long
        val over16: Long
        val over33: Long
        val maxNs: Long
        synchronized(lock) {
            tot = totalFrames
            jank = jankFrames
            severe = severeJankFrames
            over16 = over16msFrames
            over33 = over33msFrames
            maxNs = maxFrameNs
            deadlineMiss = deadlineMissFrames
            duplicates = duplicateFrames
            slowList = (0 until slowCount).mapNotNull { i ->
                slowRing[(slowCursor - slowCount + i + SLOW_FRAME_CAPACITY) % SLOW_FRAME_CAPACITY]
            }
            pageList = pageFrames.map { it.summary() }
            val n = retainedCount
            totals = LongArray(n)
            layouts = LongArray(n)
            draws = LongArray(n)
            syncs = LongArray(n)
            gpuIssues = LongArray(n)
            swaps = LongArray(n)
            deadlines = LongArray(n)
            unknownDelays = LongArray(n)
            inputs = LongArray(n)
            animations = LongArray(n)
            gpus = LongArray(n)
            val start = if (n < capacity) 0 else writeCursor
            for (i in 0 until n) {
                val pos = (start + i) % capacity
                totals[i] = totalNsRing[pos]
                layouts[i] = layoutNsRing[pos]
                draws[i] = drawNsRing[pos]
                syncs[i] = syncNsRing[pos]
                gpuIssues[i] = gpuIssueNsRing[pos]
                swaps[i] = swapNsRing[pos]
                deadlines[i] = deadlineNsRing[pos]
                unknownDelays[i] = unknownDelayNsRing[pos]
                inputs[i] = inputNsRing[pos]
                animations[i] = animationNsRing[pos]
                gpus[i] = gpuNsRing[pos]
            }
        }
        val jankPct = if (tot > 0L) jank * 100.0 / tot else 0.0
        val severePct = if (tot > 0L) severe * 100.0 / tot else 0.0
        return Summary(
            enabled = enabled,
            refreshHz = hz,
            frameBudgetMs = budgetMs,
            totalFrames = tot,
            retainedFrames = totals.size,
            jankFrames = jank,
            severeJankFrames = severe,
            over16msFrames = over16,
            over33msFrames = over33,
            jankRatePct = jankPct,
            severeJankRatePct = severePct,
            p50Ms = percentileMs(totals, 0.50),
            p95Ms = percentileMs(totals, 0.95),
            p99Ms = percentileMs(totals, 0.99),
            maxMs = if (tot > 0L) maxNs / 1_000_000.0 else null,
            layoutP95Ms = percentileMs(layouts, 0.95),
            drawP95Ms = percentileMs(draws, 0.95),
            syncP95Ms = percentileMs(syncs, 0.95),
            gpuIssueP95Ms = percentileMs(gpuIssues, 0.95),
            swapP95Ms = percentileMs(swaps, 0.95),
            deadlineMissFrames = deadlineMiss,
            deadlineMissRatePct = if (tot > 0L) deadlineMiss * 100.0 / tot else 0.0,
            deadlineP50Ms = percentileMs(deadlines, 0.50),
            unknownDelayP95Ms = percentileMs(unknownDelays, 0.95),
            inputP95Ms = percentileMs(inputs, 0.95),
            animationP95Ms = percentileMs(animations, 0.95),
            gpuP95Ms = percentileMs(gpus, 0.95),
            slowFrames = slowList,
            duplicateFramesDropped = duplicates,
            pages = pageList,
        )
    }

    fun compactStatusLine(): String {
        val s = summary()
        if (!s.enabled) return "UI 帧率遥测：已关闭"
        if (s.totalFrames == 0L) return "UI 帧率遥测：未测"
        return "帧=${s.totalFrames} (${s.refreshHz.toInt()}Hz) p95=${fmt1(s.p95Ms ?: 0.0)}ms " +
            "掉帧=${fmt1(s.deadlineMissRatePct)}%(超时限) 旧口径=${fmt1(s.jankRatePct)}% 慢帧=${s.slowFrames.size}"
    }

    fun formatMarkdownSection(): String {
        val s = summary()
        val sb = StringBuilder(1024)
        sb.append("\n## 4. UI FrameMetrics 帧耗时统计\n")
        sb.append("- 遥测开关: ").append(if (s.enabled) "ON" else "OFF").append('\n')
        if (s.totalFrames == 0L) {
            sb.append("- 状态: 未测（当前尚无有效渲染帧采样）\n")
            return sb.toString()
        }
        sb.append("- 屏幕刷新率: ").append(fmt1(s.refreshHz.toDouble())).append(" Hz")
            .append("（单帧预算 ").append(fmt2(s.frameBudgetMs)).append(" ms）\n")
        sb.append("- 采样帧数: ").append(s.totalFrames)
            .append("（环内保留 ").append(s.retainedFrames).append('/').append(capacity).append("）\n")
        sb.append("- 重复回调（同一帧回调两次，已去重）: ").append(s.duplicateFramesDropped).append('\n')
        sb.append("- 掉帧（总耗时 > 系统 DEADLINE）: ").append(s.deadlineMissFrames)
            .append(" (").append(fmt1(s.deadlineMissRatePct)).append("%)")
            .append(" | DEADLINE p50=").append(fmt2(s.deadlineP50Ms ?: 0.0)).append("ms\n")
        sb.append("- 旧口径（对照）: 超单帧预算=").append(s.jankFrames)
            .append(" (").append(fmt1(s.jankRatePct)).append("%)")
            .append(" | 严重掉帧(>2x预算)=").append(s.severeJankFrames)
            .append(" (").append(fmt1(s.severeJankRatePct)).append("%)")
            .append(" | >16.7ms=").append(s.over16msFrames)
            .append(" | >33.3ms=").append(s.over33msFrames).append('\n')
        sb.append("- 总帧耗时: p50=").append(fmt2(s.p50Ms ?: 0.0)).append("ms")
            .append(" | p95=").append(fmt2(s.p95Ms ?: 0.0)).append("ms")
            .append(" | p99=").append(fmt2(s.p99Ms ?: 0.0)).append("ms")
            .append(" | max=").append(fmt2(s.maxMs ?: 0.0)).append("ms\n")
        sb.append("- 分阶段 p95: layout=").append(fmt2(s.layoutP95Ms ?: 0.0)).append("ms")
            .append(" | draw=").append(fmt2(s.drawP95Ms ?: 0.0)).append("ms")
            .append(" | sync=").append(fmt2(s.syncP95Ms ?: 0.0)).append("ms")
            .append(" | gpuIssue=").append(fmt2(s.gpuIssueP95Ms ?: 0.0)).append("ms")
            .append(" | swap=").append(fmt2(s.swapP95Ms ?: 0.0)).append("ms\n")
        sb.append("- 排队 / 输入 / 动画 / GPU p95: unknownDelay=").append(fmt2(s.unknownDelayP95Ms ?: 0.0)).append("ms")
            .append(" | input=").append(fmt2(s.inputP95Ms ?: 0.0)).append("ms")
            .append(" | animation=").append(fmt2(s.animationP95Ms ?: 0.0)).append("ms")
            .append(" | gpu=").append(fmt2(s.gpuP95Ms ?: 0.0)).append("ms\n")
        if (s.pages.isNotEmpty()) {
            sb.append("- 分页（从启动累计，掉帧 = 总耗时 > 系统 DEADLINE）:\n")
            for (p in s.pages) {
                sb.append("  - ").append(p.page).append(": 帧=").append(p.frames)
                    .append(" | 掉帧=").append(p.deadlineMissFrames).append(" (").append(fmt2(p.deadlineMissRatePct)).append("%)")
                    .append(" | p50=").append(shown(p, .50, p.p50Ms))
                    .append(" | p95=").append(shown(p, .95, p.p95Ms))
                    .append(" | p99=").append(shown(p, .99, p.p99Ms))
                    .append(" | max=").append(fmt2(p.maxMs)).append("ms")
                if (p.longFrames > 0L) sb.append(" | ≥").append(fmt2(LONG_FRAME_MS)).append("ms=").append(p.longFrames).append(" 帧")
                sb.append('\n')
            }
        }
        if (s.slowFrames.isEmpty()) {
            sb.append("- 慢帧（>").append(SLOW_FRAME_NS / 1_000_000).append("ms）: 无\n")
        } else {
            sb.append("- 慢帧（>").append(SLOW_FRAME_NS / 1_000_000).append("ms）最近 ").append(s.slowFrames.size).append(" 条:\n")
            for (f in s.slowFrames) {
                sb.append("  - ").append(fmt1(f.totalMs)).append("ms | 页面=").append(f.page)
                    .append(" | 最近操作=").append(f.lastAction)
                    .append(" | 距操作=").append(if (f.sinceActionMs >= 0L) "${f.sinceActionMs}ms" else "—")
                    .append(" | uptime=").append(f.uptimeMs).append('\n')
            }
        }
        return sb.toString()
    }

    companion object {
        const val DEFAULT_CAPACITY = 512
        const val MAX_CAPACITY = 4096
        const val DEFAULT_REFRESH_HZ = 60f
        /** 慢帧阈值：超过 50ms 的帧记录上下文，用来定位 400ms 级尖峰。 */
        const val SLOW_FRAME_NS = 50_000_000L
        const val SLOW_FRAME_CAPACITY = 16
        /** 底栏一共五席，多留几格；再多的不记，这张表不会越来越长。 */
        const val MAX_PAGES = 8
        /** 分页统计能分清长短的上限，再长的只知道不短于它。 */
        const val LONG_FRAME_MS = PageFrames.STEP_NS * PageFrames.STEPS / 1_000_000.0

        val shared = UiFrameTracker()

        private fun percentileMs(samplesNs: LongArray, p: Double): Double? {
            if (samplesNs.isEmpty()) return null
            val sorted = samplesNs.copyOf()
            sorted.sort()
            val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
            return sorted[idx] / 1_000_000.0
        }

        private fun shown(page: PageSummary, p: Double, ms: Double): String = (if (page.atLeast(p)) "≥" else "") + fmt2(ms) + "ms"
        private fun fmt1(value: Double): String = String.format(Locale.US, "%.1f", value)
        private fun fmt2(value: Double): String = String.format(Locale.US, "%.2f", value)
    }
}

/** 一个页面的帧时间分布：固定格子计数，记一帧只加几个数，不分配。由 [UiFrameTracker] 在锁内读写。 */
private class PageFrames(val page: String) {
    /** 最后一格装 [STEPS] 格以外的长帧。 */
    private val counts = LongArray(STEPS + 1)
    private var frames = 0L
    private var missed = 0L
    private var maxNs = 0L

    fun record(totalNs: Long, overDeadline: Boolean) {
        counts[(totalNs / STEP_NS).coerceAtMost(STEPS.toLong()).toInt()]++
        frames++
        if (overDeadline) missed++
        if (totalNs > maxNs) maxNs = totalNs
    }

    fun summary() = UiFrameTracker.PageSummary(page, frames, missed, atMs(.50), atMs(.95), atMs(.99), maxNs / 1_000_000.0, counts[STEPS])

    /** 落在哪一格就报那一格的上沿，不超过实际最长的一帧。落在最后那格的报它的下沿：拿最长的一帧顶替，一次卡顿就会把 p95 抬上去。 */
    private fun atMs(p: Double): Double {
        var left = ((frames - 1) * p).toLong()
        for (i in 0 until STEPS) {
            left -= counts[i]
            if (left < 0L) return minOf((i + 1) * STEP_NS, maxNs) / 1_000_000.0
        }
        return UiFrameTracker.LONG_FRAME_MS
    }

    companion object {
        /** 0.25 ms 一格，一共 64 ms。 */
        const val STEP_NS = 250_000L
        const val STEPS = 256
    }
}

/**
 * 【P1】慢帧上下文：当前页面与最近一次 UI 操作（纯 JVM，@Volatile 单写多读）。
 * 由 Shell（切页 / 打开抽屉）与 ViewModel（开始 / 停止变声）写入，帧回调线程只读。
 */
object UiFrameContext {
    /** 还没进任何页面。 */
    const val NO_PAGE = "—"
    @Volatile var page: String = NO_PAGE
        private set
    @Volatile var lastAction: String = "—"
        private set
    @Volatile var lastActionUptimeMs: Long = 0L
        private set

    fun notePage(name: String, nowUptimeMs: Long) {
        page = name
        noteAction("切到$name", nowUptimeMs)
    }

    fun noteAction(action: String, nowUptimeMs: Long) {
        lastAction = action
        lastActionUptimeMs = nowUptimeMs
    }

    internal fun resetForTest() {
        page = NO_PAGE; lastAction = "—"; lastActionUptimeMs = 0L
    }
}

/**
 * Android Window.OnFrameMetricsAvailableListener bridge running on a background HandlerThread
 * so frame telemetry never stalls the Compose UI thread.
 */
object AndroidUiFrameMonitor {
    private val lock = Any()
    private val listeners = WeakHashMap<Window, Window.OnFrameMetricsAvailableListener>()
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val thread = HandlerThread("whale-framemetrics").apply {
            isDaemon = true
            start()
        }
        handlerThread = thread
        return Handler(thread.looper).also { handler = it }
    }

    fun attach(window: Window, tracker: UiFrameTracker = UiFrameTracker.shared) {
        synchronized(lock) {
            if (listeners.containsKey(window)) return
            updateRefreshRate(window, tracker)
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                if (!tracker.enabled) return@OnFrameMetricsAvailableListener
                if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return@OnFrameMetricsAvailableListener
                val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                if (totalNs <= 0L) return@OnFrameMetricsAvailableListener
                tracker.recordFrame(
                    totalDurationNs = totalNs,
                    layoutMeasureNs = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                    drawNs = metrics.getMetric(FrameMetrics.DRAW_DURATION),
                    syncNs = metrics.getMetric(FrameMetrics.SYNC_DURATION),
                    gpuIssueNs = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
                    swapNs = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION),
                    // 【P1】补采排队 / 输入 / 动画；DEADLINE 与 GPU_DURATION 仅 API 31+ 提供。
                    deadlineNs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.getMetric(FrameMetrics.DEADLINE) else 0L,
                    unknownDelayNs = metrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION),
                    inputNs = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
                    animationNs = metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
                    gpuNs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.getMetric(FrameMetrics.GPU_DURATION) else 0L,
                    nowUptimeMs = android.os.SystemClock.uptimeMillis(),
                    intendedVsyncNs = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                )
            }
            val registered = runCatching {
                window.addOnFrameMetricsAvailableListener(listener, ensureHandler())
                true
            }.getOrDefault(false)
            if (registered) {
                listeners[window] = listener
            }
        }
    }

    fun detach(window: Window) {
        synchronized(lock) {
            val listener = listeners.remove(window) ?: return
            runCatching { window.removeOnFrameMetricsAvailableListener(listener) }
        }
    }

    @Suppress("DEPRECATION")
    private fun updateRefreshRate(window: Window, tracker: UiFrameTracker) {
        val hz = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.context.display?.refreshRate
            } else {
                window.windowManager?.defaultDisplay?.refreshRate
            }
        }.getOrNull()
        if (hz != null) tracker.updateRefreshRate(hz)
    }
}
