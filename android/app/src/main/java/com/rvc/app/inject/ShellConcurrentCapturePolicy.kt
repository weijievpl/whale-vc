/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.inject

/**
 * Pure policy for Shizuku shell concurrent microphone capture on Android 10-17 (PR-B2.3).
 *
 * Per AOSP AudioPolicyService (`UidPolicy::isA11yOnTop` + `AUDIO_SOURCE_VOICE_RECOGNITION`) and
 * MicMask real-device verification (commit 705e5505a9edf8bf9796493b2a8a914689ae496d):
 * - Even inside uid 2000 (com.android.shell), capturing with MIC(1) without accessibility UID
 *   exemption still triggers concurrent-capture arbitration: foreground WeChat silences the
 *   background capture to zeros, and OEM System Recorders report "microphone in use".
 * - On non-vivo devices (Xiaomi/HyperOS, realme, Pixel, Samsung, etc.), registering uid 2000 via
 *   AudioSystem.setA11yServicesUids and capturing with VOICE_RECOGNITION(6) allows concurrent
 *   capture alongside foreground WeChat and System Recorder without silencing either side.
 * - On vivo/iQOO (OriginOS), upfront a11y registration can silence capture on start, so it stays
 *   on the requested source.
 */
internal object ShellConcurrentCapturePolicy {
    const val SOURCE_VOICE_RECOGNITION = 6
    const val A11Y_KEEPALIVE_INTERVAL_MS = 3_000L

    fun isVivoFamily(manufacturer: String, brand: String): Boolean =
        manufacturer.equals("vivo", ignoreCase = true) ||
            brand.equals("vivo", ignoreCase = true) ||
            brand.equals("iqoo", ignoreCase = true)

    fun shouldPreEnableA11y(
        sdkInt: Int,
        manufacturer: String,
        brand: String,
        autoNoExclude: Boolean,
    ): Boolean = sdkInt >= 29 && !autoNoExclude && !isVivoFamily(manufacturer, brand)

    fun effectiveCaptureSource(requestedSource: Int, a11yBoostActive: Boolean): Int =
        if (a11yBoostActive) SOURCE_VOICE_RECOGNITION else requestedSource

    fun buildA11yUidList(existingSystemA11yUids: List<Int>, enableShellBoost: Boolean): IntArray {
        val base = existingSystemA11yUids.filter { it >= 0 && it != ShellMicLifecycleGate.SHELL_UID }
        return if (enableShellBoost) {
            (base + ShellMicLifecycleGate.SHELL_UID).distinct().toIntArray()
        } else {
            base.distinct().toIntArray()
        }
    }
}
