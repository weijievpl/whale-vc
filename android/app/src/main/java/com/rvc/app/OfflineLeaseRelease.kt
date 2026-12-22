/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T-110 P1-6：离线转换会话租约的唯一归还者（纯 JVM）。
 *
 * 只有引擎从未建起、或最后一轮引擎的工作线程真实退出之后才归还。等得再久也只提示「还在停止」（[onStillStopping]，每
 * [noticeMs] 一次），绝不提前归还：卡住的旧推理还占着生成器会话，这时放开互斥会让新会话与它重叠。
 */
internal class OfflineLeaseRelease(
    private val lease: AutoCloseable,
    private val noticeMs: Long = OfflineRenderPlan.BLOCK_TIMEOUT_MS,
    private val await: (CountDownLatch, Long) -> Boolean = { exited, ms -> exited.await(ms, TimeUnit.MILLISECONDS) },
    private val onStillStopping: (waitedMs: Long) -> Unit = {},
) {
    private val released = AtomicBoolean(false)

    /** 归还一次；重复调用无效（也不会误放下一位持有者）。 */
    fun release() {
        if (released.compareAndSet(false, true)) runCatching { lease.close() }
    }

    /** 等 [exited] 归零后归还（可长时间阻塞，须在自己的后台线程调用）；中断不会让它提前归还。 */
    fun releaseWhenExited(exited: CountDownLatch) {
        var waited = 0L
        var interrupted = false
        while (exited.count > 0L) {
            try {
                if (!await(exited, noticeMs) && exited.count > 0L) {
                    waited += noticeMs
                    runCatching { onStillStopping(waited) }
                }
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        release()
        if (interrupted) Thread.currentThread().interrupt()
    }
}
