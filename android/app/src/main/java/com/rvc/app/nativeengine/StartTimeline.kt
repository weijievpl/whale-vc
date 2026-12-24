/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 从点下「一键变声」到第一块声音合成出来，每一步各花了多久，只写进诊断报告。几个会话是同时开的，
 * 所以每步除了用时还记开始时刻，看得出哪几步重叠、整段时间到底卡在谁身上。
 *
 * @param warmedUp 点下开始那一刻后台预热做到了哪里
 */
class StartTimeline(private val warmedUp: String = "", private val clock: () -> Long = System::nanoTime) {
    private class Step(val label: String, val beginNs: Long, val tookNs: Long)

    private val origin = clock()
    private val steps = ArrayList<Step>()

    @Volatile private var readyNs = 0L
    @Volatile private var firstOutputNs = 0L

    fun <R> step(label: String, block: () -> R): R {
        val begin = clock()
        try {
            return block()
        } finally {
            val step = Step(label, begin - origin, clock() - begin)
            synchronized(steps) { steps += step }
        }
    }

    fun ready() {
        readyNs = clock() - origin
    }

    /** 合成线程每块都会调，除第一次外只读一个字段。 */
    fun firstOutput() {
        if (firstOutputNs == 0L) firstOutputNs = (clock() - origin).coerceAtLeast(1L)
    }

    fun describe(): String = buildString {
        val listed = synchronized(steps) { steps.sortedBy { it.beginNs } }
        append(listed.joinToString(" | ") { "${it.label} ${ms(it.tookNs)}ms@${ms(it.beginNs)}" })
        if (readyNs != 0L) append(" | 引擎就绪 ").append(ms(readyNs)).append("ms")
        if (firstOutputNs != 0L) append(" | 第一块合成好 ").append(ms(firstOutputNs)).append("ms")
        if (warmedUp.isNotEmpty()) append(" | 后台预热：").append(warmedUp)
    }

    private fun ms(ns: Long) = ns / 1_000_000L
}
