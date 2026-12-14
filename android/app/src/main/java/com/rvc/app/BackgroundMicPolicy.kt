/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * Pure policy for microphone ownership when the Activity moves to the background (PR-B).
 *
 * Only active virtual-mic injection needs background AudioRecord ownership. When running
 * local earback-only preview (no injection active or opening), holding AudioRecord in the
 * background blocks System Recorder and other apps with "microphone in use".
 */
internal object BackgroundMicPolicy {
    enum class Action {
        NO_OP,
        KEEP_ALIVE_FOR_INJECTION,
        RELEASE_LOCAL_PREVIEW,
    }

    fun decide(
        engineRunning: Boolean,
        injectRunning: Boolean,
        injectOpening: Boolean,
    ): Action = when {
        !engineRunning && !injectRunning && !injectOpening -> Action.NO_OP
        injectRunning || injectOpening -> Action.KEEP_ALIVE_FOR_INJECTION
        else -> Action.RELEASE_LOCAL_PREVIEW
    }
}
