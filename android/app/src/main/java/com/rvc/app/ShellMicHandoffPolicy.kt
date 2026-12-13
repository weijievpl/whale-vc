/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode

/**
 * Pure handoff policy deciding when rvc-capture should switch from the app's unprivileged
 * AudioRecord to the Shizuku shell (uid 2000) concurrent microphone capture stream (PR-B2).
 */
internal object ShellMicHandoffPolicy {
    /** Retry cooldown (ms) after a failed shell-mic start so capture never tight-loops Binder. */
    const val RETRY_COOLDOWN_MS = 3_000L
    /** Maximum samples requested per TX_MIC_PULL transaction (100 ms @ 48 kHz = 9600 B). */
    const val MAX_PULL_SAMPLES = 4_800

    fun shouldAttemptShellMic(
        injectMode: InjectMode,
        injectRunning: Boolean,
        shizukuBound: Boolean,
        usingShellMic: Boolean,
        nowMs: Long,
        lastFailedAttemptMs: Long,
    ): Boolean {
        if (usingShellMic) return false
        if (injectMode != InjectMode.SHIZUKU || !injectRunning || !shizukuBound) return false
        if (lastFailedAttemptMs > 0L && nowMs - lastFailedAttemptMs < RETRY_COOLDOWN_MS) return false
        return true
    }

    fun shouldFallbackToLocalMic(
        usingShellMic: Boolean,
        injectMode: InjectMode,
        injectRunning: Boolean,
        shizukuBound: Boolean,
        pullResult: Int,
    ): Boolean {
        if (!usingShellMic) return false
        return pullResult < 0 || injectMode != InjectMode.SHIZUKU || !injectRunning || !shizukuBound
    }
}
