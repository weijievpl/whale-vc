/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * T-107 C1（规格 2B「热切硬边界」）+ T-110 P1-1：生成器会话额度（纯 JVM，线程安全）。
 *
 * 额度涵盖构造中、待应用、探测中、在用、退役中的每一张，任一时刻真实打开的生成器 ≤ [MAX]（基础 + 一个候选），禁止三开。
 * 会话一律经 [OwnedGenerator.reserve] 先占额度再建；引擎共用进程级的 [process]，停止后马上重开时上一次引擎还没关完的
 * 会话也算在内。令牌只能归还一次，未知 / 重复归还不下溢。
 */
class GeneratorBudget(val max: Int = MAX) {
    class Token internal constructor(val kind: String) {
        internal var released = false
    }

    private val lock = ReentrantLock()
    private val freed = lock.newCondition()
    private var inUse = 0
    @Volatile var peak = 0
        private set
    @Volatile var rejected = 0L
        private set
    /** 因额度用完而等过的次数（遥测用）。 */
    @Volatile var waits = 0L
        private set

    /** 不等待：额度用完立即返回 null。 */
    fun tryAcquire(kind: String): Token? = lock.withLock {
        val token = takeLocked(kind)
        if (token == null) rejected++
        token
    }

    /**
     * 等到有额度为止；[wanted] 变 false（请求被取代 / 已停机）、超时或线程被中断时返回 null。
     * 只在加载 / 启动 / 探测线程调用，绝不在实时线程调用。[wanted] 在锁外求值，可以放心去拿别的锁。
     */
    fun awaitAcquire(kind: String, timeoutMs: Long, wanted: () -> Boolean = { true }): Token? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var counted = false
        while (true) {
            if (!wanted()) return null
            lock.withLock {
                takeLocked(kind)?.let { return it }
                if (!counted) {
                    counted = true
                    waits++
                }
                val left = deadline - System.nanoTime()
                if (left <= 0L) return null
                try {
                    freed.awaitNanos(minOf(left, RECHECK_NS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    fun release(token: Token?): Boolean = lock.withLock {
        if (token == null || token.released) return false
        token.released = true
        inUse = (inUse - 1).coerceAtLeast(0)
        freed.signalAll()
        true
    }

    val active: Int get() = lock.withLock { inUse }

    private fun takeLocked(kind: String): Token? {
        if (inUse >= max) return null
        inUse++
        if (inUse > peak) peak = inUse
        return Token(kind)
    }

    companion object {
        const val MAX = 2
        private const val RECHECK_NS = 50_000_000L

        /** 全进程共用：实时、离线与重启重叠期的旧引擎都记在这一本账上。 */
        val process = GeneratorBudget()
    }
}

/**
 * T-110 P1-1 / P1-5：一张生成器会话从预占额度到真正关闭的唯一所有权（纯 JVM）。
 *
 * 只能由 [reserve] 得到：额度在建会话之前就占好，建失败立即归还；[close] 只执行一次，额度在关闭真正返回之后才归还，
 * 所以「开始构造 − 构造失败 − 完成关闭 ≤ 上限」恒成立。
 */
class OwnedGenerator<out S : Any> private constructor(
    val session: S,
    private val closer: (S) -> Unit,
    private val budget: GeneratorBudget,
    private val token: GeneratorBudget.Token,
) {
    private val closing = AtomicBoolean(false)

    /** 关闭会话并归还额度；重复调用返回 false、什么都不做。 */
    fun close(): Boolean {
        if (!closing.compareAndSet(false, true)) return false
        try {
            closer(session)
        } finally {
            budget.release(token)
        }
        return true
    }

    companion object {
        /** 占额度 → 建会话。没等到额度（被取代 / 超时 / 中断）返回 null；建会话抛错时额度已归还，原样抛出。 */
        fun <S : Any> reserve(
            budget: GeneratorBudget,
            kind: String,
            timeoutMs: Long,
            wanted: () -> Boolean = { true },
            closer: (S) -> Unit,
            create: () -> S,
        ): OwnedGenerator<S>? {
            val token = budget.awaitAcquire(kind, timeoutMs, wanted) ?: return null
            val session = try {
                create()
            } catch (t: Throwable) {
                budget.release(token)
                throw t
            }
            return OwnedGenerator(session, closer, budget, token)
        }
    }
}

/**
 * T-110 P1-5：NPU 候选从准备到移交的所有权流程（纯 JVM，冷启动与热切共用）。
 *
 * 准备 → 占额度 → 建会话 → 取放置证据 → 移交。任何一步失败、没有证据或不再被需要，都在这里把会话关掉恰好一次、
 * 关完才还额度；异常只变成结果返回，不往上抛，绝不连带终止已经可用的 CPU 基础图。
 */
internal object CandidateFlow {
    enum class Stage { PREPARE, OPEN, ADMIT, INSTALL }

    sealed class Outcome<out E> {
        data class Installed<out E>(val evidence: E) : Outcome<E>()
        data class NoEvidence<out E>(val evidence: E) : Outcome<E>()
        data class Failed(val stage: Stage, val cause: Throwable) : Outcome<Nothing>()
        object NoQuota : Outcome<Nothing>()
        object Superseded : Outcome<Nothing>()
    }

    /**
     * [install] 返回 true = 已接管所有权（之后由接收方关闭）；返回 false 或抛错 = 没有接管，由这里关闭。
     * [wanted] 变 false 表示角色已换 / 已停机。
     */
    fun <C : Any, S : Any, E : Any> run(
        budget: GeneratorBudget,
        quotaWaitMs: Long,
        wanted: () -> Boolean,
        prepare: () -> C,
        open: (C) -> S,
        close: (S) -> Unit,
        admit: (C, S) -> E,
        hasEvidence: (E) -> Boolean,
        install: (C, OwnedGenerator<S>, E) -> Boolean,
    ): Outcome<E> {
        if (!wanted()) return Outcome.Superseded
        val ctx = try {
            prepare()
        } catch (t: Throwable) {
            return Outcome.Failed(Stage.PREPARE, t)
        }
        val owner = try {
            OwnedGenerator.reserve(budget, "candidate", quotaWaitMs, wanted, close) { open(ctx) }
        } catch (t: Throwable) {
            return Outcome.Failed(Stage.OPEN, t)
        } ?: return if (wanted()) Outcome.NoQuota else Outcome.Superseded
        var handedOver = false
        var stage = Stage.ADMIT
        try {
            val evidence = admit(ctx, owner.session)
            if (!hasEvidence(evidence)) return Outcome.NoEvidence(evidence)
            stage = Stage.INSTALL
            handedOver = install(ctx, owner, evidence)
            return if (handedOver) Outcome.Installed(evidence) else Outcome.Superseded
        } catch (t: Throwable) {
            return Outcome.Failed(stage, t)
        } finally {
            if (!handedOver) runCatching { owner.close() }
        }
    }
}
