/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * T-108 N2（Astra v0.9.6 规格 3.3「最小接线」）：基础 QDQ 常驻 + 候选（NPU / 实验图）独立计数的路由束（纯 JVM）。
 *
 * - 基础会话由 GeneratorSession 自己的租约保护；候选在这里单独计数，退候选不碰基础图（旧的 closeWhenIdle 同时关两图）。
 * - 合成线程只做 [acquire] / [release]（无锁、零分配）；撤销路由与关闭由控制线程做，等在用的 run 真实退出后才关、只关一次，
 *   绝不并发 close 正在 run 的会话。
 */
class CandidateLease<S : Any>(candidate: S?, private val closer: (S) -> Unit) {
    @Volatile private var session: S? = candidate
    /** 控制线程写、合成线程读：false 时下一块起走基础 QDQ。 */
    @Volatile var routed: Boolean = candidate != null
        private set
    @Volatile private var retiring = false
    private val users = AtomicInteger(0)
    /** T-110 P2-C1：关闭分两段——CLOSING（有人拿到唯一关闭权、关闭还没返回）与 CLOSED（关闭已返回）。 */
    private val closing = AtomicBoolean(false)
    @Volatile private var closed = false

    /** 会话还没真正关完（包括正在关）时为 true。 */
    val present: Boolean get() = session != null && !closed
    val inUse: Int get() = users.get()

    /** 合成线程：拿到候选才用；未路由 / 退役中 / 已关返回 null（走基础图）。 */
    fun acquire(): S? {
        if (!routed || retiring) return null
        users.incrementAndGet()
        val s = session
        if (!routed || retiring || s == null || closed) {
            users.decrementAndGet()
            return null
        }
        return s
    }

    fun release() {
        users.decrementAndGet()
    }

    /** 控制线程：撤销路由（已在 run 的块照常结束，下一块起走基础图）。 */
    fun revoke() {
        routed = false
    }

    /** 控制线程：重新启用（只用于同一候选通过准入后首次启用）。 */
    fun route() {
        if (!retiring && !closed && session != null) routed = true
    }

    /**
     * 控制线程：撤销并等在用的 run 真实退出后关闭（只关一次）。[timeoutMs] 内没等到返回 false——不关、不并发关，
     * 由调用方按「卡住」处理（禁止再建一个写同一环的合成器）。
     * 返回 true 只有一个含义：关闭动作已经返回。别人正在关时后来者等同一个完成信号，等不到同样返回 false。
     */
    fun retire(timeoutMs: Long, sleep: (Long) -> Unit = { Thread.sleep(it) }, nowMs: () -> Long = { System.nanoTime() / 1_000_000 }): Boolean {
        routed = false
        retiring = true
        val deadline = nowMs() + timeoutMs
        while (users.get() > 0) {
            if (nowMs() >= deadline) return false
            sleep(1L)
        }
        if (closing.compareAndSet(false, true)) {
            try {
                session?.let(closer)
            } finally {
                session = null
                closed = true
            }
            return true
        }
        while (!closed) {
            if (nowMs() >= deadline) return false
            sleep(1L)
        }
        return true
    }
}

/**
 * 合成线程每块写一条测量（预分配原始数组，零分配；单写者），控制线程每 ≤ 20 ms 读新增条目。
 * 读者按每条的写入戳核对，读到半写的条目会跳过（下次再读）。另有 run 年龄的单调心跳（看门狗用）。
 */
class RouteSlots(private val capacity: Int = 16) {
    private val stamp = LongArray(capacity) { -1L }
    private val seq = LongArray(capacity)
    private val epoch = LongArray(capacity)
    private val cost = FloatArray(capacity)
    private val lag = FloatArray(capacity)
    private val wait = FloatArray(capacity)
    private val depth = IntArray(capacity)
    private val underruns = LongArray(capacity)
    private val flags = IntArray(capacity)

    @Volatile var written: Long = 0L
        private set
    /** 当前候选 run 的开始时刻（单调 ms，-1 = 空闲）与所属路由代次。 */
    @Volatile var runStartMs: Long = -1L
        private set
    @Volatile var runEpoch: Long = -1L
        private set
    /** 撤销后第一个完整写进输出环的 CPU 块的代次（-1 = 还没有）。 */
    @Volatile var cpuDeliveredEpoch: Long = -1L
        private set

    fun runStarted(epochNow: Long, nowMs: Long) {
        runEpoch = epochNow
        runStartMs = nowMs
    }

    fun runFinished() {
        runStartMs = -1L
    }

    fun cpuDelivered(epochNow: Long) {
        cpuDeliveredEpoch = epochNow
    }

    fun write(s: Long, e: Long, costMs: Float, lagMs: Float, waitMs: Float, inFlight: Int, underrunsCum: Long, voiced: Boolean, hardError: Boolean) {
        val n = written
        val i = (n % capacity).toInt()
        stamp[i] = -1L
        seq[i] = s; epoch[i] = e; cost[i] = costMs; lag[i] = lagMs; wait[i] = waitMs
        depth[i] = inFlight; underruns[i] = underrunsCum
        flags[i] = (if (voiced) 1 else 0) or (if (hardError) 2 else 0)
        stamp[i] = n
        written = n + 1
    }

    /** 读出 [from] 之后的完整条目（最多 capacity 条），交给 [sink]；返回下次的起点。 */
    fun drain(from: Long, sink: (seq: Long, epoch: Long, cost: Float, lag: Float, wait: Float, depth: Int, underrunsCum: Long, voiced: Boolean, hardError: Boolean) -> Unit): Long {
        val end = written
        var n = maxOf(from, end - capacity)
        while (n < end) {
            val i = (n % capacity).toInt()
            val s = seq[i]; val e = epoch[i]; val c = cost[i]; val l = lag[i]; val w = wait[i]; val d = depth[i]; val u = underruns[i]; val f = flags[i]
            if (stamp[i] == n) sink(s, e, c, l, w, d, u, f and 1 != 0, f and 2 != 0)
            n++
        }
        return end
    }
}

/**
 * 控制线程每 ≤ 20 ms 调一次 [step]：读新增测量喂给 [RouteController]、跑看门狗、确认 CPU 已接管，
 * 并把动作交给回调（撤销候选、报告卡住、等 run 退出后关闭）。与遥测开关解耦：关遥测照样回落。
 */
class RouteLoop(
    private val controller: RouteController,
    private val slots: RouteSlots,
    private val onFallback: (RouteController.Reason) -> Unit,
    private val onStuck: () -> Unit,
    private val onCpuConfirmed: () -> Unit,
    /** 撤销后首个完整 CPU 块已写进输出环（卡住后也会报，但不算恢复）。 */
    private val onCpuDelivered: () -> Unit = {},
) {
    private var cpuSeen = false
    private var cursor = 0L
    private var lastUnderruns = -1L

    fun step(nowMs: Long) {
        cursor = slots.drain(cursor) { seq, epoch, cost, lag, wait, depth, underrunsCum, voiced, hardError ->
            val delta = if (lastUnderruns < 0) 0L else (underrunsCum - lastUnderruns).coerceAtLeast(0L)
            lastUnderruns = underrunsCum
            handle(controller.onBlock(RouteController.BlockSample(epoch, seq, voiced, cost, lag, wait, depth, delta, hardError)))
        }
        val start = slots.runStartMs
        if (start >= 0) controller.runStarted(slots.runEpoch, start) else controller.runFinished(controller.routeEpoch)
        handle(controller.tick(nowMs))
        if (!cpuSeen && slots.cpuDeliveredEpoch == controller.routeEpoch) {
            cpuSeen = true
            onCpuDelivered()
        }
        if (controller.state == RouteController.State.REQUESTED && slots.cpuDeliveredEpoch == controller.routeEpoch) {
            if (controller.confirmCpu(controller.routeEpoch)) onCpuConfirmed()
        }
    }

    private fun handle(a: RouteController.Action) {
        when (a) {
            is RouteController.Action.RequestFallback -> onFallback(a.reason)
            is RouteController.Action.EscalateStuck -> onStuck()
            RouteController.Action.None -> Unit
        }
    }
}
