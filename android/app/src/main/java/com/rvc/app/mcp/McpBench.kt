/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.PreviewSession
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 一次试变声。[cancel] 一立起来，做的那一头在下一段就停。 */
internal class TrialJob(val id: String, val say: String) {
    val cancel = AtomicBoolean(false)

    @Volatile var stage = "准备中"
    @Volatile var progress = 0f

    /** 用引擎的那一段过去了，剩下的只是量一量。 */
    @Volatile var quiet = false
    private val ended = CountDownLatch(1)

    @Volatile private var result: Result<Map<String, Any?>>? = null

    fun end(with: Result<Map<String, Any?>>) {
        result = with
        ended.countDown()
    }

    /** 最多等 [ms]；还没完返回 null。 */
    fun await(ms: Long): Result<Map<String, Any?>>? {
        ended.await(ms, TimeUnit.MILLISECONDS)
        return result
    }
}

/** 试音台（纯 JVM）：一次只跑一个，在自己的线程上。跑完的留最近几个，连接断了也能带着编号回来取。 */
internal class McpBench(private val random: SecureRandom = SecureRandom(), private val spawn: (Runnable) -> Unit = { onItsOwnThread(it) }) {
    private val jobs = LinkedHashMap<String, TrialJob>()
    private var running: TrialJob? = null

    fun start(say: String, work: (TrialJob) -> Map<String, Any?>): TrialJob {
        val job = synchronized(this) {
            running?.let { throw McpNo(McpNo.BUSY, "上一次试变声还没完，等它好了，或者带着它的 jobId 取消", mapOf("holder" to PhoneBusy.TRIAL, "jobId" to it.id)) }
            TrialJob("j_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also(random::nextBytes)), say).also {
                running = it
                jobs[it.id] = it
                while (jobs.size > KEPT) jobs.remove(jobs.keys.first())
            }
        }
        try {
            spawn(
                Runnable {
                    val result = runCatching { work(job) }
                    synchronized(this) { running = null }
                    job.end(result)
                },
            )
        } catch (no: Throwable) {
            // 线程没开起来：位子让出来，不然以后一直说上一次还没完。
            synchronized(this) { running = null }
            throw no
        }
        return job
    }

    @Synchronized
    fun find(id: String): TrialJob? = jobs[id]

    /** 没有谁还要用引擎。 */
    @Synchronized
    fun quiet(): Boolean = running.let { it == null || it.quiet }

    /** 正在跑的停下来。断开、改权限、急停、用户自己要开始变声时都叫它。 */
    @Synchronized
    fun drop(): TrialJob? = running?.also { it.cancel.set(true) }

    private companion object {
        const val KEPT = 8

        fun onItsOwnThread(work: Runnable) = Thread(work, "whale-mcp-trial").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }.start()
    }
}

/** 声音这一路正被谁占着。[holder] 给程序认，[say] 给人看。 */
internal data class PhoneBusy(val holder: String, val say: String) {
    fun refuse() = McpNo(McpNo.BUSY, say, mapOf("holder" to holder))

    companion object {
        const val LIVE = "live"
        const val TRIAL = "trial"
        const val IMPORT = "import"
        const val BLEND = "blend"

        /** 用户点了开始，会话还没登记上的那一小会儿。 */
        val STARTING = PhoneBusy(LIVE, "用户正在开始变声，两样不能同时进行。等用户停了再试")

        /** 用户点了转换文件，租约还没拿到手的那一小会儿。 */
        val CONVERTING = PhoneBusy("convert", "用户正在转换文件，等它完成再试")

        /** 转换一个模型要占不少内存，和变声、试变声不挤在一起。 */
        val IMPORTING = PhoneBusy(IMPORT, "手机正在导入音色，等它装完再试")

        /** 照会话租约说话：实时变声、自检、转换文件这些，同一时刻只有一个。空着返回 null。 */
        fun now(): PhoneBusy? = if (PreviewSession.ownerSession != 0) {
            PhoneBusy(LIVE, "正在变声，两样不能同时进行。先停下来（wv_engine_control 的 running 写 false，或者请用户点停止），再试一次")
        } else {
            PreviewSession.exclusiveHolder()?.let { PhoneBusy(HOLDERS[it] ?: "other", "${it}还没结束，等它完成再试") }
        }

        private val HOLDERS = mapOf(
            PreviewSession.AI_HOLDER to TRIAL, PreviewSession.OFFLINE_HOLDER to "convert", PreviewSession.FITTING_HOLDER to "fitting",
            PreviewSession.LATENCY_HOLDER to "latency", PreviewSession.DIAG_HOLDER to "diagnostics", PreviewSession.G0_HOLDER to "benchmark",
            PreviewSession.BLEND_HOLDER to BLEND,
        )
    }
}
