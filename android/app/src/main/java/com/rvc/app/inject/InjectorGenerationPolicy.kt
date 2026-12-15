package com.rvc.app.inject

/** Pure generation/token rules for injector cycle and track rebuild operations. */
internal data class InjectorOpToken(val armGen: Int, val opId: Long)

/** cyclePolicy 每次 buildAndRegister 之后的去向。 */
internal enum class CycleBuildOutcome {
    /** 重新接管成功。 */
    DONE,
    /** 仍是当前代际的当前 cycle，但这次失败：可按令牌清理后重试。 */
    RETRY,
    /** 令牌已失效（disarm / 新 arm / 新 cycle）：立即退出，**不得触碰任何共享 policy/mixObj/track 与终态字段**。 */
    EXIT_UNTOUCHED,
}

internal object InjectorGenerationPolicy {
    fun canCommit(current: InjectorOpToken, candidate: InjectorOpToken, running: Boolean): Boolean =
        running && current == candidate

    fun isStale(current: InjectorOpToken, candidate: InjectorOpToken, running: Boolean): Boolean =
        !canCommit(current, candidate, running)

    /**
     * @param staleReported buildAndRegister 自己报告了代际失效（它已只回收自己的局部对象）。
     * @param stillCurrent 返回后在代际锁内复核：令牌是否仍是当前会话的当前 cycle。
     * 代际失效优先于成功/失败：迟到的旧 cycle 无论建成与否都只能原样退出。
     */
    fun afterCycleBuild(err: String?, staleReported: Boolean, stillCurrent: Boolean): CycleBuildOutcome = when {
        staleReported || !stillCurrent -> CycleBuildOutcome.EXIT_UNTOUCHED
        err == null -> CycleBuildOutcome.DONE
        else -> CycleBuildOutcome.RETRY
    }
}
