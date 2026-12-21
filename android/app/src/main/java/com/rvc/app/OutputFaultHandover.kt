/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicInteger

/**
 * 复审 #4：Oboe 输出运行期故障的收尾移出 rvc-playback（纯 JVM，可注入假步骤与执行方式）。
 *
 * 播放线程发现故障后只做 [request]（一次 CAS + 交给后台执行），随即停止向旧输出写，并在 [pending] 期间
 * 把本机输出当作静音（不写 AudioTrack、软件时钟控速）。后台按固定顺序执行：
 * **先停旧输出 → 关闭旧输出 → 再启用本机输出**，保证两路输出绝不同时播放同一条流；
 * 之后才写日志、发通知。整个会话最多执行一次；后台步骤抛错不影响后续步骤与完成标记。
 */
internal class OutputFaultHandover(
    private val steps: Steps,
    private val launch: (Runnable) -> Unit = { task ->
        Thread(task, "rvc-output-handover").apply { isDaemon = true }.start()
    },
) {
    interface Steps {
        fun stopOld()
        fun closeOld()
        fun enableLocal()
        fun report()
    }

    private companion object {
        const val IDLE = 0
        const val RUNNING = 1
        const val DONE = 2
    }

    private val state = AtomicInteger(IDLE)
    private val task = Runnable { runSteps() }

    /** 交接进行中：本机输出尚未启用，播放线程不得写本机输出。 */
    val pending: Boolean get() = state.get() == RUNNING

    /** 交接已完成（本机输出已启用或已尽力）。 */
    val done: Boolean get() = state.get() == DONE

    /** 播放线程调用：只在第一次故障时发起交接，返回是否由本次发起。从不阻塞。 */
    fun request(): Boolean {
        if (!state.compareAndSet(IDLE, RUNNING)) return false
        try {
            launch(task)
        } catch (t: Throwable) {
            // 起不了后台线程：就地执行，保证顺序与完成标记（极端兜底，不应发生）。
            runSteps()
        }
        return true
    }

    private fun runSteps() {
        try {
            runCatching { steps.stopOld() }
            runCatching { steps.closeOld() }
            runCatching { steps.enableLocal() }
        } finally {
            state.set(DONE)
        }
        runCatching { steps.report() }
    }
}
