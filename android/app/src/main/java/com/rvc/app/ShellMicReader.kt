/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * shell 麦后台线程预算（跨会话共享）：读取线程 / 控制线程可能阻塞在未返回的远端调用里，
 * 会话结束时不等它们，但同时存活的数量有上限——超过上限就不再尝试 shell 麦（继续用本地录音）。
 */
internal class ShellMicThreadBudget(val max: Int) {
    private val live = AtomicInteger(0)
    val liveThreads: Int get() = live.get()

    fun tryAcquire(): Boolean {
        while (true) {
            val n = live.get()
            if (n >= max) return false
            if (live.compareAndSet(n, n + 1)) return true
        }
    }

    fun release() { live.decrementAndGet() }

    companion object {
        /** 两个会话的读取 + 控制线程：再多说明远端已整体挂住，不再继续堆线程。 */
        val GLOBAL = ShellMicThreadBudget(4)
    }
}

/**
 * 审查 B06（Astra 蓝图 §4）：把 shell 并发麦的同步 Binder 拉取移出 rvc-capture（纯 JVM，假服务可注入）。
 *
 * - **每个采集会话只有一个读取线程**（首次 [arm] 时懒启动，受 [ShellMicThreadBudget] 限额），独占拉取缓冲；
 *   远端调用阻塞未返回时，换 token 也只是改「目标」，绝不再开第二个线程；
 * - 读取结果写进预分配的 [slots]×[frame] 单生产者单消费者环，每个包带代际；**写满拒收新包**，
 *   积压只由消费端跳旧；消费端 [poll] / [hasPacket] 只取现成数据、从不阻塞，并顺手跳过旧代际的包；
 * - 代际：[arm] / [revoke] / [shutdown] 都推进代际，迟到的旧代际回复一律丢弃（不入环、不更新状态）；
 * - 复审 #1：只有**真正写进环**的包才算首包（满环拒收不算），交接前采集线程先用 [hasPacket] 确认本代样本在手；
 * - 复审 #2：空回复计数、最后回复时间、首包 / 回退 / 错误信号都是**读取线程独占、按代际打标签**的状态，
 *   [arm] 只写 token 与起始时间；回退信号 [remoteEmptyFallback] 对整代有效，中途恢复不会把它抹掉。
 */
internal class ShellMicReader(
    private val pull: Puller,
    /** 读取线程独占的拉取暂存（与 [Puller] 约定的固定帧长字节数）。 */
    private val scratch: ByteArray,
    private val frame: Int = ShellMicHandoffPolicy.MAX_PULL_SAMPLES,
    private val slots: Int = 3,
    private val nanoClock: () -> Long = System::nanoTime,
    private val emptyBackoffNs: Long = 2_000_000L,
    /** 读取线程启动时在该线程上执行一次（设音频优先级等，Android 侧注入）。 */
    private val onReaderThreadStart: () -> Unit = {},
    private val budget: ShellMicThreadBudget = ShellMicThreadBudget.GLOBAL,
) {
    fun interface Puller {
        /** 返回 >0 样本数、0 空回复、<0 远端失效。 */
        fun pull(token: Long, dst: ShortArray, scratch: ByteArray, maxSamples: Int): Int
    }

    private val data = ShortArray(slots * frame)
    private val lens = IntArray(slots)
    private val gens = LongArray(slots)
    private val head = AtomicLong(0L)
    private val tail = AtomicLong(0L)
    private val pcm = ShortArray(frame)

    private val genCounter = AtomicLong(0L)
    private val generation: Long get() = genCounter.get()
    @Volatile private var token = 0L
    @Volatile private var armNs = 0L
    @Volatile private var thawNs = Long.MIN_VALUE
    @Volatile private var running = true
    @Volatile private var thread: Thread? = null
    private val threadLock = Any()

    // ---- 以下只由读取线程写，全部带代际 ----
    @Volatile private var lastReplyNs = 0L
    @Volatile private var lastReplyGen = -1L
    @Volatile private var firstPacketGen = -1L
    /** (代际 shl 16) or min(连续空回复, 0xFFFF)：一次 volatile 写发布，读端不会拼出跨代的计数。 */
    @Volatile private var emptyState = 0L
    @Volatile private var emptySignalGen = -1L
    @Volatile private var errorSignalGen = -1L
    @Volatile var lastError = 0
        private set

    @Volatile var rejectedFull = 0L
        private set
    @Volatile var skippedOld = 0L
        private set
    /** 读取线程：换代后迟到的远端回复（单写者）。 */
    @Volatile var lateDropped = 0L
        private set
    /** 消费端：环里旧代际的包（单写者）。 */
    @Volatile var staleSkipped = 0L
        private set
    @Volatile var remoteEmptyReplies = 0L
        private set

    /**
     * 控制端：开始读新的 shell 会话，返回本次代际；读取线程拿不到预算时返回 0（调用方停掉 token、继续用本地麦）。
     * 旧代际的在途回复全部作废。只写 token / 起始时间 / 代际，读取线程的状态由它自己按代际重置。
     */
    fun arm(newToken: Long): Long {
        require(newToken > 0L)
        if (!ensureThread()) return 0L
        armNs = nanoClock()
        token = newToken
        val g = genCounter.incrementAndGet()
        thread?.let(LockSupport::unpark)
        return g
    }

    /** 撤销当前代际（回退本地麦 / 超时）。之后到达的回复一律丢弃。 */
    fun revoke() {
        token = 0L
        genCounter.incrementAndGet()
    }

    /** 会话结束：不等待读取线程（它可能还阻塞在远端调用里），只让它返回后退出。 */
    fun shutdown() {
        running = false
        revoke()
        thread?.let(LockSupport::unpark)
    }

    val readerStarted: Boolean get() = thread != null

    /** 读取线程仍未退出（例如还阻塞在远端调用里）。 */
    val readerAlive: Boolean get() = thread?.isAlive == true

    /** 本实例启动过的读取线程数（恒 ≤ 1：远端阻塞时换 token 也不增开线程）。 */
    @Volatile var threadsStarted = 0
        private set

    /** 该代际已有至少一个包**写进了环**（满环被拒的不算）。 */
    fun firstPacketReady(gen: Long): Boolean = firstPacketGen == gen

    /** 真实远端连续空回复已达阈值；对整个代际有效（之后恢复正常也不清除），撤销代际后自然失效。 */
    fun remoteEmptyFallback(gen: Long): Boolean = emptySignalGen == gen

    /** 远端返回负值（会话失效）。 */
    fun remoteError(gen: Long): Boolean = errorSignalGen == gen

    /** 当前代际已超过 [timeoutNs] 没有任何回复（远端调用挂住）；还没有回复时从 [arm] 起算。 */
    fun replyOverdue(gen: Long, timeoutNs: Long): Boolean {
        if (generation != gen || token <= 0L) return false
        val since = maxOf(if (lastReplyGen == gen) lastReplyNs else armNs, thawNs)
        return nanoClock() - since > timeoutNs
    }

    /** T-198：整个进程被系统冻住过又放开。冻住时谁都没在跑，不算远端没回话，从现在重新计时。 */
    fun thawed() {
        thawNs = nanoClock()
    }

    /** 当前代际的连续远端空回复数（只计真实远端，消费端队空不计）。 */
    fun remoteEmptyStreak(gen: Long): Int {
        if (generation != gen) return 0
        val s = emptyState
        return if ((s ushr 16) == gen) (s and 0xFFFF).toInt() else 0
    }

    /**
     * 消费端（rvc-capture）：环里是否已有当前代际的现成包（不取走）。顺手跳过旧代际的包，
     * 让换代后被旧包占住的槽位尽快空出来；从不阻塞。交接前用它确认本代样本已经在手。
     */
    fun hasPacket(gen: Long): Boolean {
        while (true) {
            val h = head.get()
            val t = tail.get()
            if (t >= h) return false
            val idx = (t % slots).toInt()
            if (gens[idx] != gen) {
                tail.lazySet(t + 1)
                staleSkipped++
                continue
            }
            return true
        }
    }

    /**
     * 消费端（rvc-capture）：取一个当前代际的现成包到 [dst]，返回样本数；没有就返回 0，从不阻塞。
     * 环满时先跳过最旧的一包（积压只由消费端跳旧），旧代际的包直接丢弃。
     */
    fun poll(dst: ShortArray, gen: Long): Int {
        while (true) {
            val h = head.get()
            val t = tail.get()
            if (t >= h) return 0
            if (h - t >= slots) {
                tail.lazySet(t + 1)
                skippedOld++
                continue
            }
            val idx = (t % slots).toInt()
            val len = lens[idx]
            if (gens[idx] != gen) {
                tail.lazySet(t + 1)
                staleSkipped++
                continue
            }
            val n = minOf(len, dst.size)
            System.arraycopy(data, idx * frame, dst, 0, n)
            tail.lazySet(t + 1)
            return n
        }
    }

    private fun ensureThread(): Boolean {
        if (thread != null) return true
        synchronized(threadLock) {
            if (thread != null) return true
            if (!running || !budget.tryAcquire()) return false
            threadsStarted++
            thread = Thread({
                try {
                    readLoop()
                } finally {
                    budget.release()
                }
            }, "rvc-shell-mic").apply {
                isDaemon = true
                start()
            }
            return true
        }
    }

    private fun offer(src: ShortArray, len: Int, gen: Long): Boolean {
        val h = head.get()
        if (h - tail.get() >= slots) return false
        val idx = (h % slots).toInt()
        System.arraycopy(src, 0, data, idx * frame, len)
        lens[idx] = len
        gens[idx] = gen
        head.lazySet(h + 1)
        return true
    }

    private fun readLoop() {
        runCatching(onReaderThreadStart)
        var deadGen = -1L
        var stateGen = -1L
        var streak = 0
        while (running) {
            val g = generation
            val t = token
            if (t <= 0L || g == deadGen) {
                LockSupport.parkNanos(this, 50_000_000L)
                continue
            }
            if (g != stateGen) {
                // 新代际：读取线程自己的状态从零开始（控制端不碰这些字段，避免与旧回复交错）。
                stateGen = g
                streak = 0
            }
            val r = runCatching { pull.pull(t, pcm, scratch, frame) }.getOrDefault(-1)
            if (!running) break
            if (generation != g) {
                // 换代迟返：拒收，不入环、不更新任何状态。
                lateDropped++
                continue
            }
            lastReplyNs = nanoClock()
            lastReplyGen = g
            when {
                r > 0 -> {
                    streak = 0
                    emptyState = g shl 16
                    if (offer(pcm, minOf(r, frame), g)) {
                        if (firstPacketGen != g) firstPacketGen = g
                    } else {
                        rejectedFull++
                    }
                }
                r == 0 -> {
                    remoteEmptyReplies++
                    if (streak < 0xFFFF) streak++
                    emptyState = (g shl 16) or streak.toLong()
                    if (streak >= ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS) emptySignalGen = g
                    LockSupport.parkNanos(emptyBackoffNs)
                }
                else -> {
                    lastError = r
                    errorSignalGen = g
                    // 本代际已失效：停止拉取，等控制端撤销 / 换新 token（只改读取线程自己的局部状态，不与控制端争写 token）。
                    deadGen = g
                }
            }
        }
    }
}
