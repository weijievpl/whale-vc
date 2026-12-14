/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.inject

/** Pure policy for the real-time live injection consumer. */
internal object LiveInjectionBacklogPolicy {
    const val TICK_NS = 10_000_000L
    const val DRIFT_REANCHOR_NS = 40_000_000L
    const val MAX_BACKLOG_SAMPLES = 5_760 // 120 ms at 48 kHz
    const val BACKLOG_KEEP_SAMPLES = 2_400 // retain newest 50 ms after overload
    const val TARGET_START_KEEP_SAMPLES = 1_920 // retain newest 40 ms at target mic open

    fun trimSamples(bufferedSamples: Int, maxBacklogSamples: Int, keepSamples: Int): Int {
        require(bufferedSamples >= 0 && maxBacklogSamples >= 0 && keepSamples >= 0)
        require(keepSamples <= maxBacklogSamples)
        return if (bufferedSamples > maxBacklogSamples) bufferedSamples - keepSamples else 0
    }

    /** Advance an absolute deadline and re-anchor after excessive accumulated drift. */
    fun advanceDeadline(nextTickNs: Long, nowNs: Long): Long {
        val next = nextTickNs + TICK_NS
        return if (nowNs - next > DRIFT_REANCHOR_NS) nowNs else next
    }
}
