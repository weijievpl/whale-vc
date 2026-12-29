/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 往别的应用送声、自己又不出声的时候，开一条没有声音的播放，让系统知道这边的声音还在用（纯 JVM，保活线程独占）。
 *
 * T-198：注入通道开着时麦克风由 shell 那边录，本机又关着耳返，系统看过来这个应用既不录音也不播放，
 * 退到后台五秒左右就把整个进程冻住，对方那边断声。开没开、停没停都由 [look] 按当下的情形定，开一次就关一次。
 */
internal class SilentAnchor(private val port: Port) {
    interface Port {
        /** 开一条没有声音的播放。开不成返回 false，什么也不留下。 */
        fun open(): Boolean

        /** 从上次问到现在，它有没有往前走。 */
        fun moving(): Boolean

        fun close()
    }

    @Volatile var on = false
        private set
    /** 开过几次、开着时自己停下几次、没开成几次。 */
    @Volatile var opened = 0
        private set
    @Volatile var stopped = 0
        private set
    @Volatile var refused = 0
        private set

    private var openedAtNs = 0L
    private var stillLooks = 0
    private var troubles = 0
    private var retryAtNs = Long.MIN_VALUE

    /** 看一眼：该开就开，不该开就关；开着却停了的，换一条新的。 */
    fun look(nowNs: Long, wanted: Boolean) {
        if (!wanted) {
            release()
            troubles = 0
            retryAtNs = Long.MIN_VALUE
            return
        }
        if (on) {
            if (port.moving()) {
                stillLooks = 0
                if (nowNs - openedAtNs > STEADY_NS) troubles = 0
            } else if (++stillLooks >= STILL_LOOKS) {
                stopped++
                release()
                retryLater(nowNs)
            }
            return
        }
        if (nowNs < retryAtNs) return
        if (port.open()) {
            on = true
            opened++
            openedAtNs = nowNs
            stillLooks = 0
        } else {
            refused++
            retryLater(nowNs)
        }
    }

    fun release() {
        if (!on) return
        on = false
        port.close()
    }

    /** 一直守到这次变声结束，走的时候一定关掉。[rest] 歇一拍，变声结束时会被叫醒。 */
    fun keep(alive: () -> Boolean, wanted: () -> Boolean, nowNs: () -> Long, rest: () -> Unit) {
        try {
            while (alive()) {
                look(nowNs(), wanted())
                rest()
            }
        } finally {
            release()
        }
    }

    fun describe(): String = "静音轨" + (if (on) "开着" else "没开") + "，开过 $opened 次、自己停下 $stopped 次、没开成 $refused 次"

    /** 头一次出岔子下一眼就再试，之后越等越久，不和系统来回拉扯。 */
    private fun retryLater(nowNs: Long) {
        troubles++
        retryAtNs = nowNs + if (troubles == 1) 0L else (RETRY_NS shl (troubles - 2).coerceAtMost(4)).coerceAtMost(MAX_RETRY_NS)
    }

    companion object {
        /** 多久看一眼。 */
        const val LOOK_NS = 500_000_000L
        /** 连着几眼没往前走才算停了：换耳机、换喇叭时本来就会顿一下。 */
        const val STILL_LOOKS = 3
        const val RETRY_NS = 2_000_000_000L
        const val MAX_RETRY_NS = 30_000_000_000L
        const val STEADY_NS = 60_000_000_000L
    }
}
