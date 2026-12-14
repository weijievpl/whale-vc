/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * Playback startup pre-roll and single-clock pacing policy (PR-B).
 *
 * Addresses two real-device faults captured in PR-A telemetry (Xiaomi 15 Pro + Bluetooth A2DP):
 * 1. Starting AudioTrack before the first 250-300 ms RVC block completes caused ~30 immediate
 *    OutputSpscRing underruns at startup.
 * 2. Stacking software LockSupport.parkNanos(20 ms) pacing on top of blocking AudioTrack.write()
 *    caused dual-clock drift against Bluetooth A2DP, producing 7 AudioTrack hardware underruns.
 */
internal object PlaybackPacingPolicy {
    /** 100 ms @ 48 kHz; satisfied immediately when the first 250/300/500 ms block lands. */
    const val PRE_ROLL_SAMPLES = 4_800
    /** Upper bound on startup pre-roll wait so playback can never stall indefinitely. */
    const val PRE_ROLL_MAX_WAIT_NS = 1_500_000_000L
    /** Wake interval while waiting for the first block during pre-roll. */
    const val PRE_ROLL_POLL_NS = 5_000_000L
    /** Fast-write threshold below which AudioTrack likely filled HAL buffer without blocking. */
    const val FAST_WRITE_THRESHOLD_NS = 2_000_000L
    /** Re-anchor software timer only when drift exceeds three 20 ms quanta. */
    const val DRIFT_REANCHOR_THRESHOLD_NS = 60_000_000L
    /** Muted injection-only playback only trims once at least two complete inference hops are stale. */
    const val MUTED_BACKLOG_MIN_BLOCKS = 2
    const val MUTED_BACKLOG_JITTER_BLOCKS = 4

    fun mutedBacklogTrimSamples(bufferedSamples: Int, playBlockSamples: Int, hopSamples: Int): Int {
        require(bufferedSamples >= 0 && playBlockSamples > 0 && hopSamples > 0)
        val threshold = maxOf(hopSamples * MUTED_BACKLOG_MIN_BLOCKS, playBlockSamples * 20)
        val keep = hopSamples + playBlockSamples * MUTED_BACKLOG_JITTER_BLOCKS
        return if (bufferedSamples >= threshold) (bufferedSamples - keep).coerceAtLeast(0) else 0
    }

    enum class PacingMode {
        /** Unmuted AudioTrack.WRITE_BLOCKING owns the hardware/Bluetooth audio clock. */
        HARDWARE_BLOCKING_TRACK,
        /** Muted earback (injection-only) or non-blocking Oboe uses the monotonic software clock. */
        SOFTWARE_TIMER,
    }

    fun shouldFinishPreRoll(
        bufferedSamples: Int,
        elapsedWaitNs: Long,
        stopping: Boolean,
    ): Boolean = stopping || bufferedSamples >= PRE_ROLL_SAMPLES || elapsedWaitNs >= PRE_ROLL_MAX_WAIT_NS

    fun pacingMode(
        effectiveMuted: Boolean,
        oboeOutputActive: Boolean,
    ): PacingMode = if (!effectiveMuted && !oboeOutputActive) {
        PacingMode.HARDWARE_BLOCKING_TRACK
    } else {
        PacingMode.SOFTWARE_TIMER
    }

    /**
     * Compute how long rvc-playback should park after one 20 ms quantum.
     *
     * In [PacingMode.HARDWARE_BLOCKING_TRACK], AudioTrack.WRITE_BLOCKING already paces to the
     * hardware sink clock, so we return 0 unless the write returned non-blockingly while the
     * output ring is nearly dry (preventing burst-draining OutputSpscRing into an empty HAL buffer).
     */
    fun computeParkNanos(
        mode: PacingMode,
        nextTickNs: Long,
        nowNs: Long,
        writeElapsedNs: Long,
        bufferedSamples: Int,
        playBlockSamples: Int,
        blockNanos: Long = 20_000_000L,
    ): Long {
        val remaining = (nextTickNs - nowNs).coerceAtLeast(0L)
        return when (mode) {
            PacingMode.SOFTWARE_TIMER -> remaining
            PacingMode.HARDWARE_BLOCKING_TRACK -> {
                if (writeElapsedNs < FAST_WRITE_THRESHOLD_NS && bufferedSamples < playBlockSamples * 3) {
                    remaining.coerceAtMost(blockNanos)
                } else {
                    0L
                }
            }
        }
    }

    /** Advance steady software timer without discarding small sub-quantum jitter. */
    fun advanceNextTick(
        currentNextTickNs: Long,
        nowNs: Long,
        blockNanos: Long = 20_000_000L,
    ): Long {
        val candidate = currentNextTickNs + blockNanos
        return if (nowNs - candidate > DRIFT_REANCHOR_THRESHOLD_NS) {
            nowNs + blockNanos
        } else {
            candidate
        }
    }
}
