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

    private var writeCursor = 0
    private var retainedCount = 0
    private var totalFrames = 0L
    private var jankFrames = 0L
    private var severeJankFrames = 0L
    private var over16msFrames = 0L
    private var over33msFrames = 0L
    private var maxFrameNs = 0L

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
        }
    }

    /** Record one rendered frame in nanoseconds (zero heap allocations). */
    fun recordFrame(
        totalDurationNs: Long,
        layoutMeasureNs: Long = 0L,
        drawNs: Long = 0L,
        syncNs: Long = 0L,
        gpuIssueNs: Long = 0L,
        swapNs: Long = 0L,
    ) {
        if (!enabled) return
        if (totalDurationNs <= 0L) return
        val budgetNs = currentFrameBudgetNs()
        synchronized(lock) {
            val idx = writeCursor
            totalNsRing[idx] = totalDurationNs
            layoutNsRing[idx] = layoutMeasureNs.coerceAtLeast(0L)
            drawNsRing[idx] = drawNs.coerceAtLeast(0L)
            syncNsRing[idx] = syncNs.coerceAtLeast(0L)
            gpuIssueNsRing[idx] = gpuIssueNs.coerceAtLeast(0L)
            swapNsRing[idx] = swapNs.coerceAtLeast(0L)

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

    fun summary(): Summary {
        val hz = refreshHz
        val budgetMs = 1000.0 / hz.toDouble()
        val totals: LongArray
        val layouts: LongArray
        val draws: LongArray
        val syncs: LongArray
        val gpuIssues: LongArray
        val swaps: LongArray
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
            val n = retainedCount
            totals = LongArray(n)
            layouts = LongArray(n)
            draws = LongArray(n)
            syncs = LongArray(n)
            gpuIssues = LongArray(n)
            swaps = LongArray(n)
            val start = if (n < capacity) 0 else writeCursor
            for (i in 0 until n) {
                val pos = (start + i) % capacity
                totals[i] = totalNsRing[pos]
                layouts[i] = layoutNsRing[pos]
                draws[i] = drawNsRing[pos]
                syncs[i] = syncNsRing[pos]
                gpuIssues[i] = gpuIssueNsRing[pos]
                swaps[i] = swapNsRing[pos]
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
        )
    }

    fun compactStatusLine(): String {
        val s = summary()
        if (!s.enabled) return "UI 帧率遥测：已关闭"
        if (s.totalFrames == 0L) return "UI 帧率遥测：未测"
        return "帧=${s.totalFrames} (${s.refreshHz.toInt()}Hz) p95=${fmt1(s.p95Ms ?: 0.0)}ms " +
            "掉帧=${fmt1(s.jankRatePct)}% (>16.7ms:${s.over16msFrames})"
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
        sb.append("- 掉帧统计: 超单帧预算=").append(s.jankFrames)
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
        return sb.toString()
    }

    companion object {
        const val DEFAULT_CAPACITY = 512
        const val MAX_CAPACITY = 4096
        const val DEFAULT_REFRESH_HZ = 60f

        val shared = UiFrameTracker()

        private fun percentileMs(samplesNs: LongArray, p: Double): Double? {
            if (samplesNs.isEmpty()) return null
            val sorted = samplesNs.copyOf()
            sorted.sort()
            val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
            return sorted[idx] / 1_000_000.0
        }

        private fun fmt1(value: Double): String = String.format(Locale.US, "%.1f", value)
        private fun fmt2(value: Double): String = String.format(Locale.US, "%.2f", value)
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
