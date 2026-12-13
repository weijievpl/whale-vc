/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * Conservative adaptive ambient noise-floor tracker for [NativeSpeechGate] (PR-B).
 *
 * Real-device PR-A telemetry showed 0/208 gated quiet blocks on a phone bottom mic when
 * gateDb=-60 dBFS and RNNoise/VAD were off, causing 100% CPU duty cycle thermal throttling
 * at t=55s and continuous INT8 vocoder static during pauses.
 *
 * Invariants:
 * - Zero heap allocations; single-threaded on featExec.
 * - Never raises the effective threshold above [MAX_ADAPTIVE_GATE_DB] (-36 dBFS), so normal
 *   speech (-30..-10 dBFS) is never clipped.
 * - Loud speech (> floor + 8 dB) never pulls the floor upward.
 */
internal class AdaptiveNoiseFloorTracker {
    private var observedBlocks = 0
    private var floorDb = INITIAL_FLOOR_DB

    fun reset() {
        observedBlocks = 0
        floorDb = INITIAL_FLOOR_DB
    }

    fun currentFloorDb(): Float = floorDb

    /** Effective speech-gate threshold in dBFS for the upcoming block. */
    fun effectiveThresholdDb(baseGateDb: Float): Float {
        if (observedBlocks < MIN_CALIBRATION_BLOCKS) return baseGateDb
        val adaptive = (floorDb + SPEECH_MARGIN_DB).coerceAtMost(MAX_ADAPTIVE_GATE_DB)
        return maxOf(baseGateDb, adaptive)
    }

    /** Observe the raw peakDb reported by [NativeSpeechGate.inspect] after inspecting a block. */
    fun observeBlockPeakDb(peakDb: Float) {
        if (!peakDb.isFinite()) return
        val clamped = peakDb.coerceIn(MIN_FLOOR_DB, 0f)
        if (observedBlocks == 0) {
            floorDb = clamped.coerceIn(MIN_FLOOR_DB, MAX_INITIAL_FLOOR_DB)
            observedBlocks = 1
            return
        }
        observedBlocks++
        when {
            clamped < floorDb -> {
                // Fast downward adaptation when the room gets quieter.
                floorDb = floorDb + DOWNWARD_ALPHA * (clamped - floorDb)
            }
            clamped <= floorDb + UPWARD_BAND_DB -> {
                // Very slow upward adaptation for steady ambient hum; speech is ignored.
                floorDb = (floorDb + UPWARD_ALPHA * (clamped - floorDb)).coerceAtMost(MAX_FLOOR_DB)
            }
        }
    }

    companion object {
        const val MIN_CALIBRATION_BLOCKS = 3
        const val INITIAL_FLOOR_DB = -60f
        const val MIN_FLOOR_DB = -75f
        const val MAX_INITIAL_FLOOR_DB = -42f
        const val MAX_FLOOR_DB = -42f
        const val SPEECH_MARGIN_DB = 6f
        const val MAX_ADAPTIVE_GATE_DB = -36f
        const val UPWARD_BAND_DB = 8f
        const val DOWNWARD_ALPHA = 0.25f
        const val UPWARD_ALPHA = 0.03f
    }
}
