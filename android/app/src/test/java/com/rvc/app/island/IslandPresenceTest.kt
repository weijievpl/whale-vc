/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：应用内自动隐藏、切出去现身，以及中途反悔时的走法。 */
class IslandPresenceTest {

    private val yesNo = listOf(true, false)

    private fun target(
        expanded: Boolean = false,
        autoHide: Boolean = true,
        inApp: Boolean = false,
        floating: Boolean = true,
        permitted: Boolean = true,
        mode: IslandTriggerMode = IslandTriggerMode.HYBRID,
    ) = IslandPresencePolicy.target(floating, permitted, mode, expanded, autoHide, inApp)

    @Test fun hidesInsideTheAppAndAppearsOutsideByDefault() {
        assertTrue("默认开启", IslandPresencePolicy.AUTO_HIDE_DEFAULT && IslandSnapshot().autoHideInApp)
        for (mode in IslandTriggerMode.entries) {
            assertEquals(IslandPresence.HIDDEN, target(inApp = true, mode = mode))
            assertEquals(IslandPresence.CAPSULE, target(inApp = false, mode = mode))
            assertEquals("关掉这个开关：在应用里也一直显示", IslandPresence.CAPSULE, target(autoHide = false, inApp = true, mode = mode))
        }
    }

    @Test fun theMasterSwitchAndThePermissionAlwaysWin() {
        for (expanded in yesNo) for (autoHide in yesNo) for (inApp in yesNo) {
            assertEquals("总开关关着", IslandPresence.HIDDEN, target(expanded, autoHide, inApp, floating = false))
            assertEquals("没有悬浮窗权限", IslandPresence.HIDDEN, target(expanded, autoHide, inApp, permitted = false))
        }
    }

    /** 在鲸变里按音量键唤出控制台是用户当场的意思，照样打开；收起之后回到隐藏，不留胶囊。 */
    @Test fun theVolumeKeyStillOpensThePanelInsideTheApp() {
        assertEquals(IslandPresence.PANEL, target(expanded = true, inApp = true))
        assertEquals(IslandPresence.HIDDEN, target(expanded = false, inApp = true))
    }

    @Test fun comingBackAlsoClosesAPanelLeftOpen() {
        for (autoHide in yesNo) for (inApp in yesNo) for (expanded in yesNo) {
            assertEquals(autoHide && inApp && expanded, IslandPresencePolicy.collapseOnReturn(autoHide, inApp, expanded))
        }
    }

    /** 宿主的骨架：只留「屏幕上那扇窗口」和「正在缩回去」，[finish] 代表动画走完。 */
    private class Stage {
        var window: IslandPresence? = null
            private set
        var leaving = false
            private set
        var built = 0
            private set
        private var wanted = IslandPresence.HIDDEN

        fun present(next: IslandPresence) {
            wanted = next
            when (IslandStagePolicy.step(window, next)) {
                IslandStagePolicy.Step.NOTHING -> Unit
                IslandStagePolicy.Step.ATTACH -> attach(next)
                IslandStagePolicy.Step.LEAVE -> leaving = true
                IslandStagePolicy.Step.STAY -> leaving = false
            }
        }

        fun finish() {
            val shown = window
            if (!leaving || shown == null) return
            val next = IslandStagePolicy.afterLeaving(shown, wanted)
            if (next != IslandPresence.HIDDEN) return attach(next)
            window = null
            leaving = false
        }

        private fun attach(kind: IslandPresence) {
            window = kind
            leaving = false
            built++
        }
    }

    @Test fun leavingTheAppShowsTheCapsuleAndReturningPullsItBackIntoTheHole() {
        val stage = Stage()
        stage.present(target(inApp = true))
        assertNullWindow(stage)
        stage.present(target(inApp = false))
        assertEquals(IslandPresence.CAPSULE, stage.window)
        stage.present(target(inApp = true))
        assertTrue("先播缩回动画，窗口还在", stage.leaving && stage.window == IslandPresence.CAPSULE)
        stage.finish()
        assertNullWindow(stage)
    }

    /** 刚回来又切出去：胶囊在半路掉头，不拆不建，所以不会闪。 */
    @Test fun changingAppsQuicklyTurnsAroundWithoutRebuilding() {
        val stage = Stage()
        stage.present(IslandPresence.CAPSULE)
        repeat(3) {
            stage.present(IslandPresence.HIDDEN)
            stage.present(IslandPresence.CAPSULE)
        }
        assertEquals(1, stage.built)
        assertFalse(stage.leaving)
        stage.finish()
        assertEquals("迟到的「缩完了」不能把它收走", IslandPresence.CAPSULE, stage.window)
    }

    @Test fun closingThePanelLeavesACapsuleOutsideAndNothingInside() {
        val outside = Stage()
        outside.present(IslandPresence.CAPSULE)
        outside.present(IslandPresence.PANEL)
        outside.present(IslandPresence.CAPSULE)
        assertEquals("控制台先飞回挖孔", IslandPresence.PANEL, outside.window)
        outside.finish()
        assertEquals(IslandPresence.CAPSULE, outside.window)

        val inside = Stage()
        inside.present(IslandPresence.PANEL)
        inside.present(IslandPresence.HIDDEN)
        inside.finish()
        assertNullWindow(inside)

        val returning = Stage()
        returning.present(IslandPresence.PANEL)
        returning.present(IslandPresence.CAPSULE)
        returning.present(IslandPresence.HIDDEN)
        returning.finish()
        assertNullWindow(returning)
    }

    /** 任意三步、任意打断，最后都停在想要的样子上，没有留在屏幕上的半截窗口。 */
    @Test fun everySequenceEndsWhereItWasAskedTo() {
        val kinds = IslandPresence.entries
        for (a in kinds) for (b in kinds) for (c in kinds) for (pauseA in yesNo) for (pauseB in yesNo) {
            val stage = Stage()
            stage.present(a)
            if (pauseA) stage.finish()
            stage.present(b)
            if (pauseB) stage.finish()
            stage.present(c)
            stage.finish()
            assertEquals("$a → $b → $c", c.takeIf { it != IslandPresence.HIDDEN }, stage.window)
            assertFalse(stage.leaving)
        }
    }

    private fun assertNullWindow(stage: Stage) {
        assertNull(stage.window)
        assertFalse(stage.leaving)
    }
}
