/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

/**
 * VOLUME_CHANGED_ACTION 真实音量一致性校验（PR-D2a，纯 JVM）。
 *
 * 这个系统广播只能以 RECEIVER_EXPORTED 注册，任意 App 都能伪造一条 intent 来触发“原声保命”
 * 并让我们调用 setStreamVolume 回滚音量。因此在交给双击检测之前，先用 AudioManager 读到的
 * 真实音量核对：
 *  1. 流类型必须是用户可调的常规流；数值非负、不越过该流最大值、前后不相等；
 *  2. 读不到真实音量时一律拒绝（fail closed）；
 *  3. 真实音量必须已沿广播声称的方向走到（或越过）新值——连按时广播会晚到，真实值可能更远；
 *  4. 广播声称的旧值必须等于我们上一次确认的值；不等时只做重新同步，不参与双击判定。
 */
class VolumeChangeConsistencyGate {
    enum class Verdict { ACCEPT, RESYNC, REJECT }

    private val lastKnown = HashMap<Int, Int>()

    @Synchronized
    fun seed(stream: Int, volume: Int) {
        if (stream in ALLOWED_STREAMS && volume >= 0) lastKnown[stream] = volume
    }

    @Synchronized
    fun reset() {
        lastKnown.clear()
    }

    @Synchronized
    fun check(stream: Int, reportedPrev: Int, reportedNew: Int, actualNow: Int?, streamMax: Int?): Verdict {
        if (stream !in ALLOWED_STREAMS) return Verdict.REJECT
        if (reportedPrev < 0 || reportedNew < 0 || reportedPrev == reportedNew) return Verdict.REJECT
        if (actualNow == null || actualNow < 0) return Verdict.REJECT
        if (streamMax != null && streamMax >= 0 && (reportedPrev > streamMax || reportedNew > streamMax)) return Verdict.REJECT
        val up = reportedNew > reportedPrev
        val reached = if (up) actualNow >= reportedNew else actualNow <= reportedNew
        if (!reached) return Verdict.REJECT
        val known = lastKnown[stream]
        lastKnown[stream] = reportedNew
        return if (known == null || known == reportedPrev) Verdict.ACCEPT else Verdict.RESYNC
    }

    companion object {
        /** AudioManager.STREAM_VOICE_CALL, SYSTEM, RING, MUSIC, ALARM, NOTIFICATION。 */
        val ALLOWED_STREAMS: Set<Int> = setOf(0, 1, 2, 3, 4, 5)
    }
}
