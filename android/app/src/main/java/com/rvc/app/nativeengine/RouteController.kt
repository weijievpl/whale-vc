/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * T-107 C1（Astra v0.9.6 规格 3.3）：实验路由的失速判定与「回落到已验证 QDQ」状态机（纯 JVM，可单测）。
 *
 * - 单一控制执行器串行调用本类；合成 / 特征线程只写预分配的数值槽，控制线程每 ≤ 20 ms 读一次后喂给 [onBlock] / [tick]。
 * - 所有判决只用同一单调时钟的毫秒数；不与墙钟混用。
 * - 回落只撤销候选：基础 QDQ 常驻，声纹、机架、来源都不动；本会话默认不自动升回。
 *
 * 状态：BASE_READY → PROBING → ACTIVE → REQUESTED → CPU_HOLD；任何时刻停机优先进 STOPPING；
 * 同一 run 年龄 > 2H 请求回落，> 4H 仍未退出升级为 STUCK（取消后续投递、淡出并报告卡住）。
 */
class RouteController(
    /** 档位步长 H（ms）：标准 300 / 省电 500 / 高级 250。 */
    private val hMs: Long,
    private val window: Int = WINDOW_BLOCKS,
) {
    enum class State { BASE_READY, PROBING, ACTIVE, REQUESTED, CPU_HOLD, STOPPING, STUCK }

    enum class Reason { SLOW_COST, LAG_GROWTH, WAIT_UNDERRUN, HARD_ERROR, RUN_TIMEOUT, STUCK }

    /** 控制线程要执行的动作（每个路由代次至多一次回落请求）。 */
    sealed class Action {
        data class RequestFallback(val routeEpoch: Long, val reason: Reason) : Action()
        data class EscalateStuck(val routeEpoch: Long) : Action()
        object None : Action()
    }

    /** 一块的测量（合成线程写进预分配槽，控制线程读出后喂给 [onBlock]）。 */
    data class BlockSample(
        val routeEpoch: Long,
        val seq: Long,
        val voiced: Boolean,
        /** cost = serial ? feat + syn + emit : max(feat, syn + emit)，ms。 */
        val costMs: Float,
        val monoLagMs: Float,
        val queueWaitMs: Float,
        val queueDepth: Int,
        val underrunsDelta: Long,
        val hardError: Boolean = false,
    )

    var state: State = State.BASE_READY
        private set
    var routeEpoch: Long = 0L
        private set
    var lastReason: Reason? = null
        private set
    var fallbacks: Long = 0L
        private set

    private val slow = BooleanArray(window)
    private var slowHead = 0
    private var valid = 0
    private var lagStreak = 0
    private var waitStreak = 0
    private var prevQueueDepth = -1
    private var requestedEpoch = -1L
    private var lastDeliveredSeq = Long.MIN_VALUE
    private var runStartMs = -1L
    private var runEpoch = -1L

    /** 基础 QDQ 已就绪（通过摘要 / I/O / 输出率 / 相位 / 干跑 / 预热）。没有基础图不准启动实验。 */
    fun baseReady() {
        if (state == State.STOPPING) return
        state = State.BASE_READY
    }

    /** 开始独立探测候选（不向播放环写入）。 */
    fun beginProbe(): Boolean {
        if (state != State.BASE_READY) return false
        state = State.PROBING
        return true
    }

    /** 探测失败：留在基础图。 */
    fun probeFailed() {
        if (state == State.PROBING) state = State.BASE_READY
    }

    /** 候选通过准入并原子切换：新的路由代次，统计窗清零。 */
    fun activate(): Long {
        check(state == State.PROBING) { "只有探测通过才能启用候选" }
        routeEpoch++
        state = State.ACTIVE
        resetWindow()
        return routeEpoch
    }

    /** 每块测量（控制线程）：静音、TAIL、旧代、停机中的块不计入性能窗；硬错误与超时始终监控。 */
    fun onBlock(s: BlockSample): Action {
        if (state != State.ACTIVE || s.routeEpoch != routeEpoch) return Action.None
        if (s.hardError) return request(Reason.HARD_ERROR)
        if (!s.voiced) return Action.None
        // 最近 [window] 个有效有声块的环：≥ SLOW_TRIGGER 块 cost > H 即回落。
        slow[slowHead] = s.costMs > hMs
        slowHead = (slowHead + 1) % window
        valid++
        var slowInWindow = 0
        for (i in 0 until minOf(valid, window)) if (slow[i]) slowInWindow++
        if (slowInWindow >= SLOW_TRIGGER) return request(Reason.SLOW_COST)
        val growing = prevQueueDepth >= 0 && s.queueDepth > prevQueueDepth
        prevQueueDepth = s.queueDepth
        lagStreak = if (s.monoLagMs > 2 * hMs && growing) lagStreak + 1 else 0
        if (lagStreak >= 2) return request(Reason.LAG_GROWTH)
        waitStreak = if (s.queueWaitMs > hMs / 2f && s.underrunsDelta > 0) waitStreak + 1 else 0
        if (waitStreak >= 2) return request(Reason.WAIT_UNDERRUN)
        return Action.None
    }

    /** 独立看门狗（≤ 20 ms 一次）：当前 run 的年龄 > 2H 请求回落，> 4H 仍未退出升级为卡住。 */
    fun tick(nowMs: Long): Action {
        if (runStartMs < 0 || runEpoch != routeEpoch) return Action.None
        val age = nowMs - runStartMs
        return when {
            age > 4 * hMs && state != State.STUCK && state != State.STOPPING -> {
                state = State.STUCK
                lastReason = Reason.STUCK
                Action.EscalateStuck(routeEpoch)
            }
            age > 2 * hMs && state == State.ACTIVE -> request(Reason.RUN_TIMEOUT)
            else -> Action.None
        }
    }

    fun runStarted(epoch: Long, nowMs: Long) {
        runEpoch = epoch
        runStartMs = nowMs
    }

    fun runFinished(epoch: Long) {
        if (epoch == runEpoch) runStartMs = -1L
    }

    /** 合成线程在安全块边界确认已切到 CPU；迟到的确认（旧代次 / 已停机）无权改状态。 */
    fun confirmCpu(epoch: Long): Boolean {
        if (state != State.REQUESTED || epoch != requestedEpoch) return false
        state = State.CPU_HOLD
        resetWindow()
        return true
    }

    /**
     * 输出前的唯一闸门：同一 seq 至多交付一次；路由已撤销（[routeEpoch] 之前的候选结果）在输出前丢弃。
     */
    fun shouldDeliver(seq: Long, producedOnEpoch: Long, fromCandidate: Boolean): Boolean {
        if (state == State.STOPPING || state == State.STUCK) return false
        if (seq <= lastDeliveredSeq) return false
        if (fromCandidate && (state != State.ACTIVE || producedOnEpoch != routeEpoch)) return false
        lastDeliveredSeq = seq
        return true
    }

    /** 停机优先于一切恢复操作。 */
    fun stop() {
        state = State.STOPPING
        runStartMs = -1L
    }

    private fun request(reason: Reason): Action {
        if (state != State.ACTIVE || requestedEpoch == routeEpoch) return Action.None
        requestedEpoch = routeEpoch
        state = State.REQUESTED
        lastReason = reason
        fallbacks++
        return Action.RequestFallback(routeEpoch, reason)
    }

    private fun resetWindow() {
        java.util.Arrays.fill(slow, false)
        slowHead = 0
        valid = 0
        lagStreak = 0
        waitStreak = 0
        prevQueueDepth = -1
    }

    /** 报告头一行（控制侧生成，不在音频线程拼字符串）。 */
    fun summary(): String = buildString {
        append("路由=").append(state.name)
        append(" · 代次 ").append(routeEpoch)
        append(" · 回落 ").append(fallbacks).append(" 次")
        lastReason?.let { append(" · 原因 ").append(it.name) }
    }

    companion object {
        const val WINDOW_BLOCKS = 5
        const val SLOW_TRIGGER = 3
    }
}

/**
 * T-107 C1（规格 2B「热切硬边界」）：全局生成器会话额度（纯 JVM，线程安全）。
 * 包括正在建、探测、待关闭的实例；稳态最多 [MAX] 个（基础 + 一个候选），禁止三开。
 * 令牌只能归还一次，未知 / 重复归还不下溢。
 */
class GeneratorBudget(val max: Int = MAX) {
    class Token internal constructor(val kind: String) {
        @Volatile internal var released = false
    }

    private var inUse = 0
    var peak = 0
        private set
    var rejected = 0L
        private set

    @Synchronized
    fun tryAcquire(kind: String): Token? {
        if (inUse >= max) {
            rejected++
            return null
        }
        inUse++
        if (inUse > peak) peak = inUse
        return Token(kind)
    }

    @Synchronized
    fun release(token: Token?): Boolean {
        if (token == null || token.released) return false
        token.released = true
        inUse = (inUse - 1).coerceAtLeast(0)
        return true
    }

    @get:Synchronized
    val active: Int get() = inUse

    companion object {
        const val MAX = 2
    }
}
