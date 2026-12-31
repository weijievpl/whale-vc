/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-215：Oboe 为什么没用上、或者用着用着为什么换回了 AudioTrack。
 * 打开、格式、启动三步在原生层只回一个「没成」，这里分不出是哪一步，就老实写在一起，不猜。
 */
internal enum class OboeStop(val label: String) {
    PREF_OFF("开关没开"),
    API("系统版本太低"),
    AEC_UNAVAILABLE("手机不带回声消除"),
    AEC_INACTIVE("回声消除没开起来"),
    BRIDGE("原生输出没加载"),
    OPEN("流没开起来：打开、格式、启动没细分"),
    SHORT_WRITE("一块没写全"),
    DISCONNECTED("流断了"),
}

/**
 * T-215：Oboe 从「想用」到「真在用」的四步，各记各的：[requested] 开关开着、[attempted] 真去开过、
 * [selected] 开成了并选它出声、[active] 现在就是它在出声。以前只有头尾两个，开关开着却没用上时看不出卡在哪。
 *
 * 先由准备会话的线程写，播放线程起来之后只归播放线程写；生成报告的线程只读。
 */
internal class OboeJourney {
    @Volatile var requested = false
        private set
    @Volatile var attempted = false
        private set
    @Volatile var selected = false
        private set
    @Volatile var active = false
        private set
    /** 一直用到变声停下：现在不在出声了，但不是坏了。 */
    @Volatile private var finished = false
    /** 最后停在哪；null = 没停过。 */
    @Volatile var stop: OboeStop? = null
        private set

    /** 去开之前先看条件够不够；[refusal] 是 [OboeOutputPolicy.refusalBefore] 的结果。 */
    fun asked(requested: Boolean, refusal: OboeStop?) {
        this.requested = requested
        attempted = refusal == null
        stop = refusal
    }

    /** 去开了，结果如何；[refusal] 是 [OboeOutputPolicy.refusalAfter] 的结果。 */
    fun tried(refusal: OboeStop?) {
        selected = refusal == null
        stop = refusal
    }

    /** 播放线程：开始出声。准备好到开始放之间断了，就算 [OboeStop.DISCONNECTED]。 */
    fun started(running: Boolean) {
        if (!selected) return
        active = running
        if (!running) stop = OboeStop.DISCONNECTED
    }

    /** 播放线程：不能再用了，改走 AudioTrack。不分配。 */
    fun broke(stillRunning: Boolean) {
        active = false
        stop = if (stillRunning) OboeStop.SHORT_WRITE else OboeStop.DISCONNECTED
    }

    /** 播放线程收工：不再出声。正常停下的不算断。 */
    fun ended() {
        if (active) finished = true
        active = false
    }

    fun describe(): String = "requested=$requested attempted=$attempted selected=$selected active=$active" +
        (stop?.let { " | 原因=${it.name}（${it.label}）" } ?: if (finished) " | 一直用到变声停下" else "")
}
