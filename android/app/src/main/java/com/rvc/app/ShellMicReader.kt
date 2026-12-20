/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * 审查 B06（Astra 蓝图 §4）：把 shell 并发麦的同步 Binder 拉取移出 rvc-capture（纯 JVM，假服务可注入）。
 *
 * - **每个采集会话只有一个读取线程**（首次 [arm] 时懒启动），独占拉取缓冲；远端调用阻塞未返回时，
 *   换 token 也只是改「目标」，绝不再开第二个线程；
 * - 读取结果写进预分配的 [slots]×[frame] 单生产者单消费者环，每个包带代际；**写满拒收新包**，
 *   积压只由消费端跳旧；消费端 [poll] 只取现成数据、从不阻塞；
 * - 代际：[arm] / [revoke] / [shutdown] 都推进代际，迟到的旧代际回复一律丢弃（不入环、不更新状态）；
 * - 回退信号：只有**真实远端**连续 [ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS] 次空回复才置位
 *   （消费端队空不计）；负返回置错误；控制端用 [replyOverdue] 按最后回复时间判超时并撤销代际。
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
    @Volatile private var running = true
    @Volatile private var thread: Thread? = null
    private val threadLock = Any()

    @Volatile private var lastReplyNs = 0L
    @Volatile private var firstPacketGen = -1L
    @Volatile private var emptyStreak = 0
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

    /** 控制端：开始读新的 shell 会话，返回本次代际。旧代际的在途回复全部作废。 */
    fun arm(newToken: Long): Long {
        require(newToken > 0L)
        lastReplyNs = nanoClock()
        emptyStreak = 0
        firstPacketGen = -1L
        token = newToken
        val g = genCounter.incrementAndGet()
        ensureThread()
        thread?.let(LockSupport::unpark)
        return g
    }

    /** 控制端：撤销当前代际（回退本地麦 / 超时）。之后到达的回复一律丢弃。 */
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

    /** 本实例启动过的读取线程数（恒 ≤ 1：远端阻塞时换 token 也不增开线程）。 */
    @Volatile var threadsStarted = 0
        private set

    /** 首包有效才交接：该代际已收到至少一个非空包。 */
    fun firstPacketReady(gen: Long): Boolean = firstPacketGen == gen

    /** 真实远端连续空回复已达阈值（每代际只置位一次，由控制端撤销代际后消失）。 */
    fun remoteEmptyFallback(gen: Long): Boolean = emptySignalGen == gen

    /** 远端返回负值（会话失效）。 */
    fun remoteError(gen: Long): Boolean = errorSignalGen == gen

    /** 当前代际已超过 [timeoutNs] 没有任何回复（远端调用挂住）。 */
    fun replyOverdue(gen: Long, timeoutNs: Long): Boolean =
        generation == gen && token > 0L && nanoClock() - lastReplyNs > timeoutNs

    /** 当前代际的连续远端空回复数（只计真实远端，消费端队空不计）。 */
    fun remoteEmptyStreak(gen: Long): Int = if (generation == gen) emptyStreak else 0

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

    private fun ensureThread() {
        if (thread != null) return
        synchronized(threadLock) {
            if (thread != null || !running) return
            threadsStarted++
            thread = Thread({ readLoop() }, "rvc-shell-mic").apply {
                isDaemon = true
                start()
            }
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
        while (running) {
            val g = generation
            val t = token
            if (t <= 0L || g == deadGen) {
                LockSupport.parkNanos(this, 50_000_000L)
                continue
            }
            val r = runCatching { pull.pull(t, pcm, scratch, frame) }.getOrDefault(-1)
            if (!running) break
            if (generation != g) {
                // 换代迟返：拒收，不入环、不更新任何状态。
                lateDropped++
                continue
            }
            lastReplyNs = nanoClock()
            when {
                r > 0 -> {
                    emptyStreak = 0
                    if (!offer(pcm, minOf(r, frame), g)) rejectedFull++
                    if (firstPacketGen != g) firstPacketGen = g
                }
                r == 0 -> {
                    remoteEmptyReplies++
                    val streak = emptyStreak + 1
                    emptyStreak = streak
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
