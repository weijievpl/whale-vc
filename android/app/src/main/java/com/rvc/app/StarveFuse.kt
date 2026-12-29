/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 引擎连续 5 秒没出声就该关通道（推理线程独占，纯 JVM）。T-196：三种「没声音」分开算——
 * 用户或手机自己暂停的，多久都不算；正在换引擎的，在给它的时间里不算，超了按「换不完」报；剩下的才是引擎坏了。
 */
internal class StarveFuse {
    enum class Verdict { FINE, ENGINE_SILENT, SWITCH_STUCK }

    private var produced = 0L
    private var lastAtNs = Long.MIN_VALUE
    private var fired = false

    /** [total] 是到现在一共产出多少；[quiet] = 没有声音是预料之中的；[injecting] = 通道开着。 */
    fun onTick(nowNs: Long, total: Long, quiet: Boolean, switching: Boolean, injecting: Boolean): Verdict {
        if (quiet || lastAtNs == Long.MIN_VALUE) lastAtNs = nowNs
        if (total != produced) {
            produced = total
            lastAtNs = nowNs
            fired = false
            return Verdict.FINE
        }
        if (fired || nowNs - lastAtNs < LIMIT_NS || !injecting) return Verdict.FINE
        fired = true
        return if (switching) Verdict.SWITCH_STUCK else Verdict.ENGINE_SILENT
    }

    companion object {
        const val LIMIT_NS = 5_000_000_000L
        const val SWITCH_STUCK_REASON = "换省电档一直没换好，已关上通道，麦克风恢复原声"
    }
}
