package com.rvc.app.nativeengine

/** Android Performance Hint policy isolated behind injectable, pure-Kotlin test seams. */
internal object AdpfHint {
    const val MIN_API_LEVEL = 31
    /** Playback submits one work sample per 20 ms output quantum. */
    const val PLAYBACK_TARGET_NANOS = 20_000_000L

    /** Inference ADPF target is 85% of the active block budget (e.g. 255 ms for 300 ms tier). */
    fun inferenceTargetNanos(blockMs: Int): Long = blockMs.coerceAtLeast(50).toLong() * 850_000L

    fun isSupported(apiLevel: Int): Boolean = apiLevel >= MIN_API_LEVEL

    /** API 29/30 and older must not invoke the supplied Android API adapter. */
    fun <T : Any> createSessionIfSupported(apiLevel: Int, create: () -> T?): T? =
        if (isSupported(apiLevel)) runCatching(create).getOrNull() else null

    /** Reports measured monotonic elapsed work, not the nominal 20 ms target. */
    fun reportActualWorkDuration(
        apiLevel: Int,
        startElapsedNanos: Long,
        endElapsedNanos: Long,
        report: (Long) -> Unit,
    ): Boolean {
        if (!isSupported(apiLevel) || startElapsedNanos < 0L || endElapsedNanos <= startElapsedNanos) return false
        val elapsed = endElapsedNanos - startElapsedNanos
        return runCatching { report(elapsed); true }.getOrDefault(false)
    }
}
