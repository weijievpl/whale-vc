/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import com.rvc.app.hotkey.VolumeChangeConsistencyGate.Verdict
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeChangeConsistencyGateTest {
    private val music = 3

    @Test fun genuinePressMatchingRealVolumeIsAccepted() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 5) }
        assertEquals(Verdict.ACCEPT, g.check(music, 5, 6, actualNow = 6, streamMax = 15))
    }

    @Test fun forgedBroadcastWithoutRealChangeIsRejected() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 5) }
        assertEquals(Verdict.REJECT, g.check(music, 5, 6, actualNow = 5, streamMax = 15))
        assertEquals(Verdict.REJECT, g.check(music, 5, 4, actualNow = 5, streamMax = 15))
    }

    @Test fun forgedPairCraftedFromCurrentVolumeCannotFormADoubleTap() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 7) }
        // 伪造者读到真实值 7 并声称 6→7：旧值与已确认值不符，只能重新同步。
        assertEquals(Verdict.RESYNC, g.check(music, 6, 7, actualNow = 7, streamMax = 15))
        // 再伪造 7→8：真实音量没动，被拒绝。
        assertEquals(Verdict.REJECT, g.check(music, 7, 8, actualNow = 7, streamMax = 15))
    }

    @Test fun lateBroadcastDuringRapidDoubleTapIsStillAccepted() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 5) }
        // 第二下已落地（真实 7）时第一条广播才到达。
        assertEquals(Verdict.ACCEPT, g.check(music, 5, 6, actualNow = 7, streamMax = 15))
        assertEquals(Verdict.ACCEPT, g.check(music, 6, 7, actualNow = 7, streamMax = 15))
    }

    @Test fun rollbackBroadcastStaysConsistent() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 5) }
        g.check(music, 5, 6, 7, 15); g.check(music, 6, 7, 7, 15)
        assertEquals(Verdict.ACCEPT, g.check(music, 7, 5, actualNow = 5, streamMax = 15))
    }

    @Test fun unreadableVolumeFailsClosed() {
        assertEquals(Verdict.REJECT, VolumeChangeConsistencyGate().check(music, 5, 6, actualNow = null, streamMax = 15))
    }

    @Test fun outOfRangeOrUnknownStreamIsRejected() {
        val g = VolumeChangeConsistencyGate()
        assertEquals(Verdict.REJECT, g.check(music, 15, 16, actualNow = 16, streamMax = 15))
        assertEquals(Verdict.REJECT, g.check(10, 1, 2, actualNow = 2, streamMax = 15))
        assertEquals(Verdict.REJECT, g.check(music, 4, 4, actualNow = 4, streamMax = 15))
        assertEquals(Verdict.REJECT, g.check(music, -1, 4, actualNow = 4, streamMax = 15))
    }

    @Test fun rejectedEventsDoNotMoveTheBaseline() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 5) }
        g.check(music, 5, 9, actualNow = 5, streamMax = 15)
        assertEquals(Verdict.ACCEPT, g.check(music, 5, 6, actualNow = 6, streamMax = 15))
    }

    @Test fun resetForgetsBaseline() {
        val g = VolumeChangeConsistencyGate().apply { seed(music, 5) }
        g.reset()
        assertEquals(Verdict.ACCEPT, g.check(music, 8, 9, actualNow = 9, streamMax = 15))
    }

    @Test fun bridgeChecksRealVolumeBeforeDoubleTapDetection() {
        val src = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
            .first { it.isDirectory }.resolve("com/rvc/app/hotkey/VolumeKeySystemLongPressBridge.kt").readText()
        val body = src.substringAfter("override fun onReceive(")
        val gate = body.indexOf("consistencyGate.check(")
        val detect = body.indexOf("doubleTapDetector.onVolumeChanged(")
        assertTrue(gate in 0 until detect)
        assertTrue(body.contains("am.getStreamVolume(stream)"))
    }
}
