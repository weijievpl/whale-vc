package com.rvc.app.inject

/** Exclusion UID helpers for AudioMixingRule so neither the app nor shell capture loops back injected PCM. */
object WhaleInjectorExclusionPolicy {
    fun uids(callerUid: Int): List<Int> = if (callerUid >= 0) listOf(callerUid) else emptyList()

    fun shellCaptureUids(shellCaptureUid: Int, callerUid: Int = -1): List<Int> =
        if (shellCaptureUid >= 0 && shellCaptureUid != callerUid) listOf(shellCaptureUid) else emptyList()
}
