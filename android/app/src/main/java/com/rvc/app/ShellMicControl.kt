/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * 复审 #3：shell 麦的启停与本地录音的开 / 关全部交给每会话一个的控制线程（纯 JVM，假服务可注入）。
 *
 * 采集线程（rvc-capture）只做三件**不阻塞**的事：投递请求位、原子交换录音快照、读取已发布的结果。
 * - [requestStart]：控制线程调远端 start；成功后在关闭锁内 [ShellMicReader.arm] 并发布 [startedGen]；
 * - [drop]：采集线程当场撤销读取代际（迟到包作废），远端 stop 交控制线程，token **只停一次**；
 * - [retireLocal]：交接时采集线程把本地录音从共享引用里换下来交给控制线程停止 / 释放；
 * - [drop] 带 reopenLocal：回退时由控制线程重开本地录音并做 owner 校验发布；**优先于远端 stop 执行**，
 *   远端 stop 卡住也不耽误本地录音恢复；
 * - [shutdown]：会话收尾，不等任何远端调用；控制线程返回后自行停掉仍持有的 token 并退出。
 *
 * 控制线程与读取线程同受 [ShellMicThreadBudget] 限额：跨会话仍未返回的线程超过上限，新会话就不再尝试 shell 麦。
 */
internal class ShellMicControl<R : Any>(
    private val reader: ShellMicReader,
    private val ops: Ops<R>,
    private val budget: ShellMicThreadBudget = ShellMicThreadBudget.GLOBAL,
    private val onControlThreadStart: () -> Unit = {},
) {
    class StartResult(val token: Long, val source: Int, val a11y: Boolean, val error: String?)

    interface Ops<R : Any> {
        /** 远端启动 shell 麦（同步 IPC，可能阻塞）。 */
        fun start(): StartResult
        /** 远端停止（同步 IPC，可能阻塞）；只按本会话 token 停。 */
        fun stop(token: Long)
        /** 会话是否仍是 owner 且未停止（发布 token 前复查）。 */
        fun sessionAlive(): Boolean
        /** 打开并开始本地录音；失败返回 null。 */
        fun openLocal(): R?
        /** owner 校验后把本地录音发布到共享引用；false = 会话已失效，调用方释放。 */
        fun publishLocal(r: R): Boolean
        /** 从共享登记处摘下（若仍指向它）并停止、释放。 */
        fun releaseLocal(r: R)
        fun log(msg: String)
    }

    private companion object {
        const val START = 1
        const val DROP = 2
        const val REOPEN = 4
        const val IDLE_PARK_NS = 50_000_000L
    }

    private val pending = AtomicInteger(0)
    private val retiring = AtomicReference<R?>(null)
    private val closeLock = Any()
    @Volatile private var closed = false
    @Volatile private var busy = false
    @Volatile private var thread: Thread? = null

    /** 控制线程当前持有、尚未停止的 token（单写者：控制线程）。 */
    @Volatile var ownedToken = 0L
        private set

    // ---- 启动结果（控制线程写，先写字段后推进序号；采集线程先读序号）----
    @Volatile var startSeq = 0L
        private set
    @Volatile var startedGen = 0L
        private set
    @Volatile var startedA11y = false
        private set
    @Volatile var startedSource = -1
        private set
    @Volatile var startError: String? = null
        private set

    // ---- 本地录音重开（采集线程写请求序号，控制线程写完成序号）----
    @Volatile private var reopenRequested = 0L
    @Volatile private var reopenDone = 0L
    /** 采集线程：已请求重开本地录音、控制线程还没给出结果（这段时间不读本地、不触发路由重建）。 */
    val localPending: Boolean get() = reopenRequested != reopenDone

    @Volatile var stopCalls = 0
        private set
    @Volatile var controlThreadsStarted = 0
        private set
    val controlAlive: Boolean get() = thread?.isAlive == true

    /** 没有待办、没有在途远端调用、不持有 token、没有待释放的录音：可以发起下一次启动。 */
    fun idle(): Boolean = pending.get() == 0 && !busy && ownedToken == 0L && retiring.get() == null

    /** 采集线程：请求启动 shell 麦。控制线程起不来（预算耗尽 / 已关闭）返回 false，调用方按启动失败处理。 */
    fun requestStart(): Boolean {
        if (closed || !ensureThread()) return false
        post(START)
        return true
    }

    /**
     * 采集线程：放弃当前 shell 代际。读取代际当场撤销，远端 stop 由控制线程执行。
     * [reopenLocal] = 同时请求重开本地录音：两个请求一次投递，控制线程先重开本地、后停远端，
     * 远端 stop 卡住也不耽误本地恢复。返回是否已排队重开（控制线程不可用时 false，由调用方走路由重建）。
     */
    fun drop(reopenLocal: Boolean = false): Boolean {
        reader.revoke()
        val reopen = reopenLocal && thread != null && !closed
        if (reopen) reopenRequested = reopenRequested + 1
        post(if (reopen) DROP or REOPEN else DROP)
        return reopen
    }

    /** 采集线程：交接后把换下来的本地录音交给控制线程释放（不在采集线程上 stop / release）。 */
    fun retireLocal(r: R): Boolean {
        if (!retiring.compareAndSet(null, r)) return false
        thread?.let(LockSupport::unpark)
        return true
    }

    /** 会话收尾（非实时线程调用）：不等远端；仍在途的 start / stop 返回后由控制线程收尾。 */
    fun shutdown() {
        synchronized(closeLock) { closed = true }
        reader.shutdown()
        retiring.getAndSet(null)?.let { r -> runCatching { ops.releaseLocal(r) } }
        thread?.let(LockSupport::unpark)
    }

    private fun post(bit: Int) {
        while (true) {
            val p = pending.get()
            if (pending.compareAndSet(p, p or bit)) break
        }
        thread?.let(LockSupport::unpark)
    }

    private fun ensureThread(): Boolean {
        if (thread != null) return true
        synchronized(closeLock) {
            if (thread != null) return true
            if (closed || !budget.tryAcquire()) return false
            controlThreadsStarted++
            thread = Thread({
                try {
                    controlLoop()
                } finally {
                    budget.release()
                }
            }, "rvc-shell-ctl").apply {
                isDaemon = true
                start()
            }
            return true
        }
    }

    private fun controlLoop() {
        runCatching(onControlThreadStart)
        while (true) {
            retiring.getAndSet(null)?.let { r -> runCatching { ops.releaseLocal(r) } }
            if (closed) break
            val p = pending.getAndSet(0)
            if (p == 0) {
                LockSupport.parkNanos(this, IDLE_PARK_NS)
                continue
            }
            busy = true
            try {
                // 本地恢复优先：不等远端 stop。
                if ((p and REOPEN) != 0) doReopen()
                if ((p and DROP) != 0) stopOwned()
                if ((p and START) != 0) doStart()
            } finally {
                busy = false
            }
        }
        // 会话已关闭：停掉仍持有的 token（只停一次），然后退出。
        stopOwned()
        retiring.getAndSet(null)?.let { r -> runCatching { ops.releaseLocal(r) } }
        reopenDone = reopenRequested
    }

    private fun stopOwned() {
        val t = ownedToken
        if (t <= 0L) return
        ownedToken = 0L
        stopCalls++
        runCatching { ops.stop(t) }
    }

    private fun doReopen() {
        val req = reopenRequested
        try {
            if (closed) return
            val r = runCatching { ops.openLocal() }
                .onFailure { ops.log("[shell-mic] 重开本地录音失败：${it.message}") }
                .getOrNull() ?: return
            val published = synchronized(closeLock) { !closed && runCatching { ops.publishLocal(r) }.getOrDefault(false) }
            if (!published) runCatching { ops.releaseLocal(r) }
        } finally {
            reopenDone = req
        }
    }

    private fun doStart() {
        if (closed || !runCatching { ops.sessionAlive() }.getOrDefault(false)) {
            publishStart(0L, StartResult(0L, -1, false, "会话已结束"))
            return
        }
        val res = runCatching { ops.start() }
            .getOrElse { StartResult(0L, -1, false, it.message ?: it.javaClass.simpleName) }
        if (res.token <= 0L || res.error != null) {
            publishStart(0L, res)
            return
        }
        var gen = 0L
        synchronized(closeLock) {
            if (!closed && runCatching { ops.sessionAlive() }.getOrDefault(false)) {
                gen = reader.arm(res.token)
                if (gen > 0L) ownedToken = res.token
            }
        }
        if (gen <= 0L) {
            // 会话已关 / 读取线程预算耗尽：这个 token 当场停掉，绝不发布给采集线程。
            stopCalls++
            runCatching { ops.stop(res.token) }
            publishStart(0L, StartResult(0L, res.source, false, if (closed) "会话已结束" else "shell 读取线程预算已满"))
            return
        }
        publishStart(gen, res)
        ops.log("[shell-mic] 已启动 token=${res.token}（${if (res.a11y) "A11Y " else ""}src=${res.source}），等首包后交接")
    }

    private fun publishStart(gen: Long, res: StartResult) {
        startedGen = gen
        startedA11y = res.a11y
        startedSource = res.source
        startError = res.error
        startSeq = startSeq + 1
    }
}
