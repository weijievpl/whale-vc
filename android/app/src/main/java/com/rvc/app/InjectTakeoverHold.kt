/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 手机是不是处在通话模式（电话或网络通话）。取值就是 `AudioManager.getMode()`，写成常数以便脱离安卓单测。 */
internal object CallMode {
    /** `MODE_IN_CALL`。往上依次是网络通话、来电筛选和转接，都算通话；普通 0、响铃 1 不算。 */
    private const val MODE_IN_CALL = 2

    fun isCall(mode: Int): Boolean = mode >= MODE_IN_CALL
}

/**
 * 刚录完又开录时，先别动它（纯 JVM，可单测）。
 *
 * QQ 连发语音时会切进通话模式，上一条刚停、下一条马上开始。这时拆掉或新建注入，系统会中断它正在进行的录音，
 * QQ 就报「音频被禁止」。所以目标 10 秒内刚停过录音、手机又在通话模式时，接管先缓一缓：
 * 模式恢复正常，或者离上次停止满 10 秒（多半是真的在通话了），就照常接管。
 *
 * 只管「要不要现在动手」。注入本来就开着、已经覆盖到这个 App 的，[InjectArbiter.decide] 不会要求重建，轮不到这里。
 * 加锁是因为按需注入关掉再打开时，上一轮还没读完的仲裁可能和新的一轮碰上。
 */
internal class InjectTakeoverHold(private val windowMs: Long = WINDOW_MS) {
    /** 上次看到时谁在录、录的是哪一条。 */
    private var recording: Map<Int, String> = emptyMap()
    private val stoppedAt = HashMap<Int, Long>()

    /** 每读一次录音活动就报一次。[nowMs] 用单调时钟。 */
    @Synchronized
    fun observe(targets: List<InjectArbiter.Rec>, nowMs: Long) {
        // 连编号带录音源一起比：两次读之间上一条停了、新的一条又开了，也算停过。
        val current = targets.associate { it.uid to "${it.recorder} ${it.src}" }
        for ((uid, which) in recording) if (current[uid] != which) stoppedAt[uid] = nowMs
        stoppedAt.values.removeAll { nowMs - it >= windowMs }
        recording = current
    }

    /** 还要等多久才能接管这些 App；0 = 现在就可以。 */
    @Synchronized
    fun remainingMs(uids: Set<Int>, inCall: Boolean, nowMs: Long): Long {
        if (!inCall) return 0L
        val last = uids.mapNotNull { stoppedAt[it] }.maxOrNull() ?: return 0L
        return (last + windowMs - nowMs).coerceAtLeast(0L)
    }

    companion object {
        /** 停录后多久之内再开录算「连发」。 */
        const val WINDOW_MS = MicTiming.CALL_HOLD_MS
        /** 等的时候多久再看一次：通话模式一退出就能尽快接管。 */
        const val RECHECK_MS = MicTiming.CALL_RECHECK_MS
        const val NOTICE = "目标 App 刚录完又进入通话模式，需要等几秒再接管，免得打断它录音；这期间是原声"
    }
}
