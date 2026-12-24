/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import android.view.HapticFeedbackConstants
import com.rvc.app.theme.AccentHue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-129：触感该用哪个系统常量、拖动时什么时候该震。 */
class WhaleHapticPolicyTest {

    @Test fun everyKindMapsToAConstantTheSystemKnows() {
        val since34 = setOf(
            HapticFeedbackConstants.TOGGLE_ON, HapticFeedbackConstants.TOGGLE_OFF,
            HapticFeedbackConstants.SEGMENT_TICK, HapticFeedbackConstants.SEGMENT_FREQUENT_TICK,
        )
        for (kind in WhaleHaptic.values()) {
            for (sdk in 29..33) assertFalse("安卓 $sdk 没有这个常量，震不出来", WhaleHapticPolicy.constant(kind, sdk) in since34)
            for (sdk in 29..37) {
                assertFalse("这一个在安卓里默认不震", WhaleHapticPolicy.constant(kind, sdk) == HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            }
        }
        assertEquals(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK, WhaleHapticPolicy.constant(WhaleHaptic.TICK, 37))
        assertEquals(HapticFeedbackConstants.TOGGLE_ON, WhaleHapticPolicy.constant(WhaleHaptic.ON, 34))
        for (sdk in listOf(29, 33, 34, 37)) {
            assertTrue("开和关手感不同", WhaleHapticPolicy.constant(WhaleHaptic.ON, sdk) != WhaleHapticPolicy.constant(WhaleHaptic.OFF, sdk))
            assertTrue("刻度比选中更轻", WhaleHapticPolicy.constant(WhaleHaptic.TICK, sdk) != WhaleHapticPolicy.constant(WhaleHaptic.PICK, sdk))
        }
    }

    /** 粗步进一格一震；细步进几格并成一个刻度，整条不超过四十下。 */
    @Test fun notchesAreFeltOneByOne() {
        assertEquals("音调一个半音一震", 1f, WhaleHapticPolicy.notch(-12f, 12f, 1f), 1e-6f)
        assertEquals("均衡 0.5 dB 一格，1 dB 一震", 1f, WhaleHapticPolicy.notch(-12f, 12f, .5f), 1e-6f)
        assertEquals("音量 1% 一格，5% 一震", .05f, WhaleHapticPolicy.notch(0f, 1f, .01f), 1e-6f)
        assertEquals("强调色约 10° 一震", 5 * AccentHue.STEP, WhaleHapticPolicy.notch(0f, 1f, AccentHue.STEP), 1e-6f)
        assertEquals("连续量均分二十段", .05f, WhaleHapticPolicy.notch(0f, 1f, 0f), 1e-6f)
        assertEquals("量程是空的就不震", 0f, WhaleHapticPolicy.notch(1f, 1f, .1f), 0f)
    }

    private fun slide(values: List<Float>, min: Float, max: Float, step: Float): List<WhaleHaptic> =
        values.zipWithNext().mapNotNull { (a, b) -> WhaleHapticPolicy.whileSliding(a, b, min, max, step) }

    @Test fun slidingAcrossTheAccentBarTicksEvenlyAndLandsHarder() {
        val right = (0..AccentHue.SLOTS).map { (it * AccentHue.STEP).coerceAtMost(1f) }
        val felt = slide(right, 0f, 1f, AccentHue.STEP)
        assertEquals("35 下轻的", 35, felt.count { it == WhaleHaptic.TICK })
        assertEquals("到头一下重的", listOf(WhaleHaptic.PICK), felt.filterNot { it == WhaleHaptic.TICK })
        assertEquals(WhaleHaptic.PICK, felt.last())
        val back = slide(right.reversed(), 0f, 1f, AccentHue.STEP)
        assertEquals("往回拖也是一格一格的", 36, back.count { it == WhaleHaptic.TICK })
        assertEquals("撞到另一头再来一下重的", WhaleHaptic.PICK, back.last())
    }

    @Test fun standingStillNeverBuzzes() {
        assertNull(WhaleHapticPolicy.whileSliding(3f, 3f, -12f, 12f, 1f))
        assertNull("已经在头上，再往外推不震", WhaleHapticPolicy.whileSliding(12f, 12f, -12f, 12f, 1f))
        assertNull("同一个刻度里", WhaleHapticPolicy.whileSliding(.51f, .53f, 0f, 1f, .01f))
        assertNull(WhaleHapticPolicy.whileSliding(Float.NaN, .5f, 0f, 1f, .01f))
        assertEquals(WhaleHaptic.TICK, WhaleHapticPolicy.whileSliding(-1f, 0f, -12f, 12f, 1f))
    }

    @Test fun fastSwipesDoNotTurnIntoOneLongBuzz() {
        assertFalse(WhaleHapticPolicy.tickDue(nowMs = 1_000L, lastMs = 1_000L - WhaleHapticPolicy.TICK_GAP_MS + 1))
        assertTrue(WhaleHapticPolicy.tickDue(nowMs = 1_000L, lastMs = 1_000L - WhaleHapticPolicy.TICK_GAP_MS))
        assertTrue("刚开机也能震", WhaleHapticPolicy.tickDue(nowMs = 500L, lastMs = 0L))
    }
}
