package com.rvc.app

/** Latest-wins control-to-audio-thread handoff without locking or allocation on the reader. */
internal class RackConfigMailbox {
    private val pending = java.util.concurrent.atomic.AtomicReference<String?>(null)

    fun offer(json: String) { pending.set(json) }

    fun take(): String? = pending.getAndSet(null)

    /** Preserve a failed config only if no newer UI update arrived meanwhile. */
    fun retryIfNoNewer(json: String) { pending.compareAndSet(null, json) }
}