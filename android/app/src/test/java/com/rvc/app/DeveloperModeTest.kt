/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-229：连点 7 次版本号才有「开发者选项」；摆出来不等于展开，藏起来时别的页面也不留原始读数。 */
class DeveloperModeTest {
    @Before @After fun clean() = DeveloperMode.hide()

    /** 从头连点 [times] 下，每两下隔 [gap] 毫秒。 */
    private fun tapped(times: Int, gap: Long = 200L): List<VersionTaps> =
        generateSequence(VersionTaps().tap(10_000L)) { it.tap(it.at + gap) }.take(times).toList()

    @Test fun sevenQuickTapsAreEnoughAndTheLastFourCountDown() {
        val taps = tapped(7)
        assertEquals((1..7).toList(), taps.map { it.count })
        assertEquals(
            listOf(null, null, "再点 4 次开启开发者选项", "再点 3 次开启开发者选项", "再点 2 次开启开发者选项", "再点 1 次开启开发者选项", null),
            taps.map { it.hint(shown = false) },
        )
        assertEquals("只有第七下才算够", listOf(false, false, false, false, false, false, true), taps.map { it.enough })
        assertNull("没点过就是版本号", VersionTaps().hint(shown = false))
    }

    @Test fun stoppingTooLongStartsOver() {
        val six = tapped(6).last()
        assertTrue("刚好卡在点上还算连着", six.tap(six.at + VersionTaps.GAP_MS).enough)
        val late = six.tap(six.at + VersionTaps.GAP_MS + 1)
        assertEquals("隔久了从第一下数起", 1, late.count)
        assertNull(late.hint(shown = false))
        assertEquals("时钟往回走也从头数", 1, six.tap(six.at - 1).count)
        assertFalse("一下一下慢慢点，点多少下都不开", tapped(50, gap = VersionTaps.GAP_MS + 1).any { it.enough || it.hint(shown = false) != null })
    }

    @Test fun onceItIsThereMoreTapsOnlySaySo() {
        val hints = tapped(9).map { it.hint(shown = true) }
        assertEquals(listOf(null, null), hints.take(2))
        assertEquals("不再倒数", setOf("开发者选项已经开着了"), hints.drop(2).toSet())
    }

    @Test fun showingItNeverUnfoldsItAndHidingFoldsItToo() {
        assertFalse(DeveloperMode.shown.value)
        DeveloperMode.toggle()
        assertFalse("没摆出来就展不开", DeveloperMode.unlocked.value)
        DeveloperMode.show()
        assertTrue(DeveloperMode.shown.value)
        assertFalse("点够 7 下只是摆出来，别的页面还是平常的样子", DeveloperMode.unlocked.value)
        DeveloperMode.toggle()
        assertTrue(DeveloperMode.unlocked.value)
        DeveloperMode.hide()
        assertEquals("藏起来就一起收", false to false, DeveloperMode.shown.value to DeveloperMode.unlocked.value)
        DeveloperMode.show()
        assertFalse("再打开时又是收着的", DeveloperMode.unlocked.value)
    }
}
