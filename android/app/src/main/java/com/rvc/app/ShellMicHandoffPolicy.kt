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
    /** Maximum samples requested per TX_MIC_PULL transaction (20 ms @ 48 kHz = 1920 B fixed hot path). */
    const val MAX_PULL_SAMPLES = 960
    /** Consecutive 0-sample pulls (~450 ms) before treating shell mic as stalled and falling back. */
    const val MAX_CONSECUTIVE_EMPTY_PULLS = 25
    /** B06：当前 shell 代际最后一次远端回复距今超过它（远端调用挂住）即撤销代际、回退本地麦。 */
    const val REPLY_TIMEOUT_NS = 600_000_000L
    /** B06：启动 shell 麦后等首个有效包的上限；超时放弃交接，继续用本地麦。 */
    const val HANDOFF_TIMEOUT_MS = 1_500L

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
        consecutiveEmptyPulls: Int = 0,
    ): Boolean {
        if (!usingShellMic) return false
        return pullResult < 0 ||
            consecutiveEmptyPulls >= MAX_CONSECUTIVE_EMPTY_PULLS ||
            injectMode != InjectMode.SHIZUKU ||
            !injectRunning ||
            !shizukuBound
    }
}
