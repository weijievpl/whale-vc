/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.atomic.AtomicLong

/**
 * T-122：「逐样本计算能不能交给 C++」的结论与原因（纯 JVM，可单测）。
 *
 * 加载 → 自检 → 启用，任何一步不成都停在 Kotlin 参考实现，并把原因留给诊断报告。
 * 结论只在 [prepare] 与 [disable] 里改；合成 / 特征线程每块只读 volatile，不加锁。
 */
internal class NativeKernelGate {
    @Volatile private var ready = false
    @Volatile private var verdict = "Kotlin（本次启动后还没有开启过变声）"
    private var prepared = false
    private val handledCount = AtomicLong()
    private val rejectedCount = AtomicLong()

    /** 开发者对照：false = 自检通过也走 Kotlin，下一块生效。 */
    @Volatile var enabled = true

    val active: Boolean get() = ready && enabled

    /** 试过但上不了岗（库、自检或调用出错）；开关界面据此如实显示。 */
    @Volatile var unavailable = false
        private set

    /** C++ 实际处理的次数 / 被拒后改由 Kotlin 重算的次数。 */
    val handled: Long get() = handledCount.get()
    val rejected: Long get() = rejectedCount.get()

    /** 全进程只做一次。[load] 抛出的任何错误（找不到库、符号不符）都只意味着继续走 Kotlin。 */
    @Synchronized
    fun prepare(load: () -> Unit, selfCheck: () -> HotPathSelfCheck.Result) {
        if (prepared) return
        prepared = true
        val result = try {
            load()
            selfCheck()
        } catch (t: Throwable) {
            return stayOnKotlin("C++ 库不可用：${t.javaClass.simpleName}")
        }
        if (result.failed != null) return stayOnKotlin("C++ 自检未通过：${result.failed}")
        verdict = if (result.bitExact) "C++（自检逐位一致）" else "C++（自检误差在容差内）"
        ready = true
    }

    /** 原生调用抛了异常：本进程内不再尝试，免得每块都抛一次。 */
    fun disable(error: Throwable) = stayOnKotlin("C++ 调用出错已停用：${error.javaClass.simpleName}")

    private fun stayOnKotlin(reason: String) {
        ready = false
        unavailable = true
        verdict = "Kotlin（$reason）"
    }

    fun count(rejected: Boolean) {
        if (rejected) rejectedCount.incrementAndGet() else handledCount.incrementAndGet()
    }

    /** 当前走哪条路、为什么。 */
    fun verdict(): String = if (ready && !enabled) "Kotlin（开发者对照，C++ 可用）" else verdict

    /**
     * 诊断报告里的一行：结论 + 本次变声的实际次数（扣掉开始时的两个起点）。
     * 次数才说明这份报告里的耗时是谁跑出来的——开关可能在导出报告之前又被拨过。
     */
    fun describe(handledBefore: Long, rejectedBefore: Long): String =
        "${verdict()} · 本次 C++ 处理 ${handled - handledBefore} 次 · 退回 Kotlin ${rejected - rejectedBefore} 次"
}
