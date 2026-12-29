/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 整个进程有没有被系统冻住过（纯 JVM，每条线程各用各的）。
 *
 * 退到后台的应用可能被系统整个停下，几秒甚至几分钟以后再放开。对里面的代码来说，就是两次心跳之间突然隔了很久：
 * 那段时间谁都没在跑，不能算哪一方「没声音」「没回话」。
 */
internal class FreezeWatch(private val limitNs: Long = LIMIT_NS) {
    private var lastNs = Long.MIN_VALUE

    /** 每拍来报一次到。离上一拍隔得太久就返回隔了多久，否则返回 0。 */
    fun onBeat(nowNs: Long): Long {
        val gap = if (lastNs == Long.MIN_VALUE) 0L else nowNs - lastNs
        lastNs = nowNs
        return if (gap > limitNs) gap else 0L
    }

    companion object {
        const val LIMIT_NS = 1_500_000_000L
    }
}
