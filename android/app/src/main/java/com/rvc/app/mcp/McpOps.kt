/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.pthimport.BlendMade
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 导入走到哪一段。[key] 给程序认，只能加，不能改。 */
internal enum class OpPhase(val key: String) { CHECKING("checking"), DOWNLOADING("downloading"), CONVERTING("converting"), BLENDING("blending") }

/** 在做哪一种：下载导入一个音色，还是拿装好的几个调一个新的。都要占不少内存，同一时刻只做一件。 */
internal enum class OpKind(
    val doing: String, val holder: String, val done: String, val failed: String, val cancelled: String,
    /** 用户要用声音了，让出来时说的话。 */
    val yielded: String,
) {
    INSTALL("正在导入", PhoneBusy.IMPORT, "装好了", "没有装上", "用户在手机上取消了", "用户要用声音了，先停下。下好的部分还在，等用户停了变声再装一次，会接着下"),
    BLEND("正在调", PhoneBusy.BLEND, "调好了", "没有调成", "用户在手机上取消了", "用户要用声音了，先停下。等用户停了变声再调一次"),
}

internal enum class OpState(val key: String) { RUNNING("running"), DONE("done"), FAILED("failed"), CANCELLED("cancelled") }

/** 装好了什么。[notes] 是装上了但要留意的话。 */
internal data class PhoneInstalled(val roles: List<Role>, val notes: List<String> = emptyList(), /** 调出来的才有。 */ val blend: BlendMade? = null) {
    data class Role(val id: String, val name: String)
}

/** 一次导入这一刻的样子，每次整个换掉，手机页面和 AI 看的是同一份。 */
internal data class OpLook(
    val id: String, val name: String, val state: OpState = OpState.RUNNING, val phase: OpPhase = OpPhase.CHECKING, val stage: String = "正在准备", val percent: Int = 0,
    /** 已经请它停了，还没停下来。 */
    val stopping: Boolean = false,
    val made: PhoneInstalled? = null, val why: String? = null, val kind: OpKind = OpKind.INSTALL,
)

internal class ModelOp(val id: String, name: String, val kind: OpKind = OpKind.INSTALL, private val shown: () -> Unit) {
    val cancel = AtomicBoolean(false)
    private val ended = CountDownLatch(1)

    @Volatile var look = OpLook(id, name, kind = kind)
        private set

    /** 为什么停的：先说的那个算数。 */
    private var stopped: String? = null

    /** 走到哪了。百分比只往前走；请它停了以后不再改字。 */
    fun step(phase: OpPhase, stage: String, percent: Int) = change {
        if (it.state != OpState.RUNNING || it.stopping) it else it.copy(phase = phase, stage = stage, percent = percent.coerceIn(it.percent, 99))
    }

    /** 请它停。已经完了的、停过的返回 false。 */
    @Synchronized
    fun stop(why: String): Boolean {
        if (look.state != OpState.RUNNING || stopped != null) return false
        stopped = why
        cancel.set(true)
        change { it.copy(stopping = true, stage = "正在取消") }
        return true
    }

    @Synchronized
    fun end(result: Result<PhoneInstalled>) {
        change {
            val done = result.getOrNull()
            when {
                // 说停的时候已经装好了，就是装好了。
                done != null -> it.copy(state = OpState.DONE, percent = 100, stage = kind.done, stopping = false, made = done)
                // 用户在音色页上按的取消，也会立起同一面旗。
                cancel.get() -> it.copy(state = OpState.CANCELLED, stage = "已取消", stopping = false, why = stopped ?: kind.cancelled)
                else -> it.copy(state = OpState.FAILED, stage = kind.failed, why = (result.exceptionOrNull() as? McpNo)?.say ?: "鲸变这边出了意外，${kind.failed}")
            }
        }
        ended.countDown()
    }

    /** 最多等 [ms]，返回那时的样子。 */
    fun await(ms: Long): OpLook {
        ended.await(ms, TimeUnit.MILLISECONDS)
        return look
    }

    @Synchronized
    private fun change(next: (OpLook) -> OpLook) {
        look = next(look)
        shown()
    }
}

/** T-237：AI 的导入任务（纯 JVM）。一次只装一个，在自己的线程上；完了的留最近几个，过一会儿带着编号还问得到。 */
internal class McpOps(private val random: SecureRandom = SecureRandom(), private val spawn: (Runnable) -> Unit = { onItsOwnThread(it) }) {
    private val all = LinkedHashMap<String, ModelOp>()
    private var running: ModelOp? = null
    private val shown = MutableStateFlow<OpLook?>(null)

    /** 正在装的那一个，给手机页面看；没有是 null。 */
    val live: StateFlow<OpLook?> = shown.asStateFlow()

    fun start(name: String, kind: OpKind = OpKind.INSTALL, work: (ModelOp) -> PhoneInstalled): ModelOp {
        val op = synchronized(this) {
            busy()?.let { throw it }
            val id = "op_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also(random::nextBytes))
            ModelOp(id, name, kind, ::publish).also {
                running = it
                all[id] = it
                while (all.size > KEPT) all.remove(all.keys.first())
                publish()
            }
        }
        try {
            spawn(
                Runnable {
                    val result = runCatching { work(op) }
                    // 先让出位子再说装完了：问的人一听到装完，马上就能装下一个。
                    leave(op)
                    op.end(result)
                },
            )
        } catch (no: Throwable) {
            // 线程没开起来：位子让出来，不然以后一直说上一个还没装完。
            leave(op)
            op.end(Result.failure(no))
            throw no
        }
        return op
    }

    @Synchronized
    private fun leave(op: ModelOp) {
        if (running === op) running = null
    }

    @Synchronized
    private fun publish() {
        shown.value = running?.look?.takeIf { it.state == OpState.RUNNING }
    }

    @Synchronized
    fun find(id: String): ModelOp? = all[id]

    @Synchronized
    fun latest(): ModelOp? = all.values.lastOrNull()

    /** 正在装的停下来。断开、改权限、急停、用户自己要用声音、页面上按了取消时都叫它。 */
    fun drop(why: String): Boolean = synchronized(this) { running }?.stop(why) == true

    /** 用户要用声音了：正在做的停下来，说清楚为什么。 */
    fun giveWay(): Boolean = synchronized(this) { running }?.let { it.stop(it.kind.yielded) } == true

    /** AI 正在调音色：声音这一路由它占着。 */
    @Synchronized
    fun blending(): Boolean = running?.kind == OpKind.BLEND

    /** 正在装、正在调，别的先等等；空着返回 null。 */
    @Synchronized
    fun busy(): McpNo? = running?.let {
        McpNo(McpNo.BUSY, "${it.kind.doing}「${it.look.name}」，等它做完，或者用 wv_op_get 取消", mapOf("holder" to it.kind.holder, "opId" to it.id))
    }

    private companion object {
        const val KEPT = 8

        fun onItsOwnThread(work: Runnable) = Thread(work, "whale-mcp-import").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }.start()
    }
}
