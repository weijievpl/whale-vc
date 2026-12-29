/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R08：换音色的时候，谁的机架在什么时候交出去。不用原生库，看交给别的几处的那一份。 */
class RackHandoverTest {
    private val session = Any()
    private val sent = ArrayList<EchidnaRack.Params>()

    /** 每一份都不一样，认得出是谁的。 */
    private fun rack(ratio: Float) = EchidnaRack.Params(compOn = true, compRatio = ratio)
    private val a = rack(1.1f)
    private val b = rack(1.2f)
    private val c = rack(1.3f)

    private fun start() {
        LiveRack.attach(session, null, { sent += it }) { a }
        assertEquals(listOf(a), sent)
        sent.clear()
    }

    @After fun stop() = LiveRack.detach(session)

    @Test fun theRackWaitsForItsVoice() {
        start()
        LiveRack.publish(rack(2f), "a")
        assertEquals("正在出声的音色，改了马上用", listOf(rack(2f)), sent)
        LiveRack.expect("b")
        assertTrue(LiveRack.waiting)
        LiveRack.publish(b, "b")
        LiveRack.publish(rack(3f), "b")
        assertEquals("还没出声，先收着", 1, sent.size)
        LiveRack.land("b")
        assertEquals("出声时用最后改的那一份，只交一次", listOf(rack(2f), rack(3f)), sent)
        assertFalse(LiveRack.waiting)
        LiveRack.publish(b, "b")
        assertEquals(b, sent.last())
    }

    @Test fun quickSwitchesNeverMixVoicesUp() {
        start()
        LiveRack.expect("b")
        LiveRack.publish(b, "b")
        LiveRack.expect("c")
        LiveRack.publish(c, "c")
        LiveRack.land("c")
        assertEquals("b 没轮到就被换走了", listOf(c), sent)
        LiveRack.land("b")
        assertEquals("迟到的不算", listOf(c), sent)

        sent.clear()
        LiveRack.expect("b")
        LiveRack.publish(b, "b")
        LiveRack.expect("a")
        LiveRack.publish(a, "a")
        LiveRack.land("b")
        LiveRack.land("a")
        assertEquals("换过去又换回来，一个接一个", listOf(b, a), sent)
    }

    @Test fun aFailedSwitchKeepsTheOldRack() {
        start()
        LiveRack.expect("b")
        LiveRack.publish(b, "b")
        LiveRack.giveUp()
        LiveRack.land("b")
        assertEquals(emptyList<EchidnaRack.Params>(), sent)
        assertFalse(LiveRack.waiting)
        LiveRack.expect("c")
        LiveRack.land("c")
        LiveRack.publish(c, "c")
        assertEquals("声音先到、机架后到：到了就用", listOf(c), sent)
    }

    @Test fun nothingSurvivesTheEndOfTheSession() {
        start()
        LiveRack.expect("b")
        LiveRack.publish(b, "b")
        LiveRack.detach(session)
        assertFalse(LiveRack.waiting || LiveRack.live)
        LiveRack.land("b")
        assertFalse(LiveRack.publish(b, "b"))
        LiveRack.expect("c")
        assertFalse("没在变声就没有谁要等", LiveRack.waiting)
        assertEquals(emptyList<EchidnaRack.Params>(), sent)
        start()
        LiveRack.publish(b, "b")
        assertEquals("上一次等着的，不带到下一次", listOf(b), sent)
    }
}
