/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

/**
 * Pure-JVM double-tap detector driven by Android VOLUME_CHANGED_ACTION broadcasts.
 *
 * Designed as the zero-SELinux, zero-Accessibility companion to MediaSessionManager's
 * system volume-key long-press listener on non-root Shizuku devices:
 * - Two consecutive volume steps in the same direction within [DOUBLE_TAP_WINDOW_MS]
 *   emit a command plus the original [anchorVolume] so the caller can silently restore
 *   the accidental two volume steps.
 * - Self-triggered restore broadcasts are suppressed via [rollbackSuppressionUntilMs]
 *   so restoring volume never loops or triggers the opposite key.
 */
class VolumeChangeDoubleTapDetector(
    private val doubleTapWindowMs: Long = DOUBLE_TAP_WINDOW_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val rollbackSuppressMs: Long = ROLLBACK_SUPPRESS_MS,
) {
    data class Detection(
        val command: VolumeKeyStateMachine.Command,
        val restoreStream: Int,
        val restoreVolume: Int,
    )

    private var pendingStream: Int = -1
    private var pendingDirection: Int = 0
    private var anchorVolume: Int = -1
    private var firstTapMs: Long = Long.MIN_VALUE
    private var cooldownUntilMs: Long = Long.MIN_VALUE
    private var rollbackStream: Int = -1
    private var rollbackTargetVolume: Int = -1
    private var rollbackSuppressionUntilMs: Long = Long.MIN_VALUE

    @Synchronized
    fun reset() {
        pendingStream = -1
        pendingDirection = 0
        anchorVolume = -1
        firstTapMs = Long.MIN_VALUE
        cooldownUntilMs = Long.MIN_VALUE
        rollbackStream = -1
        rollbackTargetVolume = -1
        rollbackSuppressionUntilMs = Long.MIN_VALUE
    }

    @Synchronized
    fun onVolumeChanged(
        streamType: Int,
        prevVolume: Int,
        newVolume: Int,
        uptimeMs: Long,
        expandKey: VolumeKeyStateMachine.Key,
    ): Detection? {
        if (prevVolume < 0 || newVolume < 0 || newVolume == prevVolume) return null
        if (uptimeMs <= rollbackSuppressionUntilMs &&
            streamType == rollbackStream &&
            newVolume == rollbackTargetVolume
        ) {
            rollbackStream = -1
            rollbackTargetVolume = -1
            return null
        }
        if (uptimeMs < cooldownUntilMs) return null

        val direction = if (newVolume > prevVolume) 1 else -1
        val withinWindow = pendingDirection == direction &&
            pendingStream == streamType &&
            firstTapMs != Long.MIN_VALUE &&
            (uptimeMs - firstTapMs) in 0L..doubleTapWindowMs

        if (withinWindow) {
            val restoreVol = anchorVolume
            pendingStream = -1
            pendingDirection = 0
            anchorVolume = -1
            firstTapMs = Long.MIN_VALUE
            cooldownUntilMs = uptimeMs + cooldownMs
            rollbackStream = streamType
            rollbackTargetVolume = restoreVol
            rollbackSuppressionUntilMs = uptimeMs + rollbackSuppressMs
            val key = if (direction > 0) VolumeKeyStateMachine.Key.VOLUME_UP else VolumeKeyStateMachine.Key.VOLUME_DOWN
            val command = if (key == expandKey) {
                VolumeKeyStateMachine.Command.ToggleExpand
            } else {
                VolumeKeyStateMachine.Command.ToggleBypass
            }
            return Detection(command = command, restoreStream = streamType, restoreVolume = restoreVol)
        }

        pendingStream = streamType
        pendingDirection = direction
        anchorVolume = prevVolume
        firstTapMs = uptimeMs
        return null
    }

    companion object {
        const val DOUBLE_TAP_WINDOW_MS = 450L
        const val COOLDOWN_MS = 500L
        const val ROLLBACK_SUPPRESS_MS = 800L
    }
}
