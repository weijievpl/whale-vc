/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.OtherAppsGuide.Extra
import com.rvc.app.OtherAppsGuide.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用到微信 / QQ / 游戏之前：一次只让人做眼下这一步，没准备好就不放行。 */
class OtherAppsGuideTest {
    private val bare = OtherAppsFacts(sdk = 35, rooted = false, installed = false, running = false, allowed = false)

    @Test fun theStepsComeOneAtATime() {
        var facts = bare
        assertEquals(Step.INSTALL, OtherAppsGuide.next(facts))
        facts = facts.copy(installed = true)
        assertEquals(Step.START, OtherAppsGuide.next(facts))
        facts = facts.copy(running = true)
        assertEquals(Step.ALLOW, OtherAppsGuide.next(facts))
        facts = facts.copy(allowed = true)
        assertNull(OtherAppsGuide.next(facts))
        assertTrue(OtherAppsGuide.ready(facts))
    }

    @Test fun theHeadlineCountsWhatIsLeft() {
        assertEquals("还差 3 步", OtherAppsGuide.headline(bare))
        assertEquals("还差 1 步", OtherAppsGuide.headline(bare.copy(installed = true, running = true)))
        assertEquals("都准备好了", OtherAppsGuide.headline(bare.copy(installed = true, running = true, allowed = true)))
    }

    /** 手机重启后 Shizuku 停了，授权也查不到：回到「让它跑起来」，不让人重装。 */
    @Test fun afterARebootOnlyStartingIsLeftFirst() {
        val rebooted = bare.copy(installed = true)
        assertEquals(Step.START, OtherAppsGuide.next(rebooted))
        assertFalse(OtherAppsGuide.ready(rebooted))
        assertTrue(OtherAppsGuide.done(Step.INSTALL, rebooted))
    }

    @Test fun rootNeedsNoneOfIt() {
        val rooted = bare.copy(rooted = true)
        assertNull(OtherAppsGuide.next(rooted))
        assertTrue(OtherAppsGuide.ready(rooted))
        assertTrue("Shizuku 那条路被系统挡住也不影响 Root", OtherAppsGuide.ready(rooted.copy(allowed = true, blocked = "系统不允许")))
    }

    @Test fun aBlockedPhoneIsNotCalledReady() {
        val blocked = bare.copy(installed = true, running = true, allowed = true, blocked = "系统不允许")
        assertFalse(OtherAppsGuide.ready(blocked))
        assertEquals("这台手机暂时用不了", OtherAppsGuide.headline(blocked))
        assertEquals("还没做完步骤时先说步骤", "还差 1 步", OtherAppsGuide.headline(blocked.copy(allowed = false)))
    }

    /** 无线调试从 Android 11 才有；更早的手机要连电脑，不能照样教人去找一个不存在的开关。 */
    @Test fun android10IsToldItNeedsAComputer() {
        val old = OtherAppsGuide.note(Step.START, bare.copy(sdk = 29))
        assertTrue(old.contains("电脑") && !old.contains("通过无线调试启动"))
        for (sdk in listOf(30, 35)) assertTrue("$sdk", OtherAppsGuide.note(Step.START, bare.copy(sdk = sdk)).contains("通过无线调试启动"))
        for (step in Step.entries) for (sdk in listOf(29, 35)) assertTrue(PlainWords.isPlain(OtherAppsGuide.note(step, bare.copy(sdk = sdk))))
    }

    @Test fun suggestionsNeverHoldAnyoneBack() {
        val ready = bare.copy(installed = true, running = true, allowed = true)
        assertEquals(emptyList<Extra>(), OtherAppsGuide.missingExtras(ready))
        val lean = ready.copy(notifications = false, background = false)
        assertEquals(listOf(Extra.NOTIFICATIONS, Extra.BACKGROUND), OtherAppsGuide.missingExtras(lean))
        assertTrue("两项都不给也能用", OtherAppsGuide.ready(lean))
        assertEquals(listOf(Extra.BACKGROUND), OtherAppsGuide.missingExtras(lean.copy(notifications = true)))
    }
}
