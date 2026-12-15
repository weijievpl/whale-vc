package com.rvc.app.inject

/** Pure generation/token rules for injector cycle and track rebuild operations. */
internal data class InjectorOpToken(val armGen: Int, val opId: Long)

internal object InjectorGenerationPolicy {
    fun canCommit(current: InjectorOpToken, candidate: InjectorOpToken, running: Boolean): Boolean =
        running && current == candidate

    fun isStale(current: InjectorOpToken, candidate: InjectorOpToken, running: Boolean): Boolean =
        !canCommit(current, candidate, running)
}
