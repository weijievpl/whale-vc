/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.RecordingDumps.recording
import com.rvc.app.inject.InjectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 从整份 `dumpsys audio` 走到「要不要接管」和首页那句话，两代系统结论一样。 */
class InjectArbiterTest {
    private val wechat = "12-29 12:55:03:000 rec start riid:10829990 uid:10318 session:10836100 src:MIC not silenced pack:com.tencent.mm"
    private val wechatDone = wechat.replace("rec start", "rec stop")

    /** 每一代：整份输出、我们自己的 uid、记录里本来就还在录的应用。 */
    private val old = Triple(RecordingDumps.OLD, 10_344, setOf(10_318))
    private val new = Triple(RecordingDumps.ANDROID_17, RecordingDumps.DESIGN_UID, emptySet<Int>())

    private fun read(dump: String): List<String> =
        (InjectRecordCommandPolicy.parse(0, RecordingDumps.cut(dump)) as InjectRecordReadPolicy.Result.Success).lines

    private fun decide(lines: List<String>, self: Int, open: Boolean = false) = InjectArbiter.decide(
        active = InjectArbiter.replay(lines), selfUid = self, enabled = true, open = open, openPresets = if (open) setOf(1) else emptySet(),
        nowMs = 1_000_000, lastActiveMs = 0, openUids = if (open) setOf(10_318) else emptySet(),
    )

    @Test fun bothGenerationsFindTheSameTargets() {
        for ((dump, self, already) in listOf(old, new)) {
            assertEquals(already, InjectArbiter.targets(InjectArbiter.replay(read(dump)), self).map { it.uid }.toSet())
            val talking = read(dump.recording(wechat))
            val action = decide(talking, self) as InjectArbiter.Action.Open
            assertEquals("微信一开口就接管", setOf(10_318) to setOf(1), action.targetUids to action.presets)
            assertTrue("接着的时候不重来", decide(talking, self, open = true) is InjectArbiter.Action.Keep)
        }
    }

    /** 实机样本里自己的麦停了、自己的 shell 麦还在录：都是自己，不接管。 */
    @Test fun theAndroid17SampleHoldsOnlyOurselves() {
        val still = InjectArbiter.replay(read(RecordingDumps.ANDROID_17))
        assertEquals(setOf(2_000), still.keys)
        assertEquals("VOICE_RECOGNITION" to false, still.getValue(2_000).let { it.src to it.silenced })
        assertTrue(decide(read(RecordingDumps.ANDROID_17), RecordingDumps.DESIGN_UID) is InjectArbiter.Action.Keep)
        val over = read(RecordingDumps.ANDROID_17.recording(wechat, wechatDone))
        assertTrue("微信录完了要还回去", decide(over, RecordingDumps.DESIGN_UID, open = true) is InjectArbiter.Action.Close)
    }

    /** 首页那一条：以前在 Android 17 上每次都算读不到，一直说「没法确认」。 */
    @Test fun theHomeStripStopsSayingItCannotTell() {
        val route = InjectRoute(gen = 7, uids = setOf(10_318), presets = setOf(1))
        fun strip(track: ChannelTrack) = MicCheck.judge(MicFacts(true, false, InjectMode.SHIZUKU, true, track, null, null))!!
        val open = ChannelTrack().opened(route).delivered(7, Delivery.FRESH)
        val unread = strip((1..5).fold(open) { track, _ -> track.unread("") })
        assertTrue("对照：读不到时就是这一句", "没法确认" in unread.title)
        for ((dump, self, _) in listOf(old, new)) {
            val seen = InjectArbiter.targets(InjectArbiter.recordings(read(dump.recording(wechat))), self)
            assertEquals("正向微信送声", strip(open.read(seen)).title)
        }
        val quiet = strip(open.read(InjectArbiter.targets(InjectArbiter.recordings(read(RecordingDumps.ANDROID_17)), RecordingDumps.DESIGN_UID)))
        assertEquals("没人在录就说没人在录", "通道接好了，还没有应用录音", quiet.title)
    }
}
