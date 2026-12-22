/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：「此刻在不在鲸变里」决定灵动岛收不收，任何一次误判都会让岛在应用里闪一下。 */
class AppForegroundTest {

    private val away = ForegroundState()
    private val inside = away.started(smallWindow = false)

    @Test fun openingAndLeavingTheApp() {
        assertFalse(away.inApp)
        assertTrue(inside.inApp)
        assertFalse(inside.stopped(changingConfigurations = false).inApp)
    }

    /** 从别的应用里打开音色包会多出一个界面实例：新的先亮、旧的后停，迟到的停止不算离开。 */
    @Test fun aLateStopFromTheOldInstanceIsNotLeaving() {
        val settled = inside.started(smallWindow = false).stopped(changingConfigurations = false)
        assertTrue(settled.inApp)
        assertFalse(settled.stopped(changingConfigurations = false).inApp)
    }

    /** 旋转屏幕会把界面拆掉重建，中间那一小段没有任何界面亮着，也还算在应用里。 */
    @Test fun rebuildingTheScreenIsNotLeaving() {
        val gap = inside.stopped(changingConfigurations = true)
        assertEquals(0, gap.visible)
        assertTrue(gap.inApp)
        val rebuilt = gap.started(smallWindow = false)
        assertTrue(rebuilt.inApp)
        assertFalse("重建完再离开，不会还记着上一次重建", rebuilt.stopped(changingConfigurations = false).inApp)
    }

    @Test fun smallWindowAndSplitScreenCountAsOutside() {
        val floating = inside.windowed(smallWindow = true)
        assertFalse("小窗旁边就是别的应用，岛该出来", floating.inApp)
        assertTrue("放大回全屏又收起", floating.windowed(smallWindow = false).inApp)
        assertFalse("一打开就是小窗", away.started(smallWindow = true).inApp)
        assertFalse("在小窗里重建界面", floating.stopped(changingConfigurations = true).inApp)
    }

    @Test fun unbalancedStopsNeverGoNegative() {
        val extra = away.stopped(changingConfigurations = false).stopped(changingConfigurations = false)
        assertEquals(0, extra.visible)
        assertTrue("多出来的停止不欠账，下次打开照样认得出", extra.started(smallWindow = false).inApp)
    }

    @Test fun theSignalFollowsTheActivityCallbacks() {
        assertFalse(AppForeground.inApp.value)
        AppForeground.onStart(smallWindow = false)
        assertTrue(AppForeground.inApp.value)
        AppForeground.onWindowModeChanged(smallWindow = true)
        assertFalse(AppForeground.inApp.value)
        AppForeground.onWindowModeChanged(smallWindow = false)
        assertTrue(AppForeground.inApp.value)
        AppForeground.onStop(changingConfigurations = false)
        assertFalse(AppForeground.inApp.value)
    }

    @Test fun onlyTheActivityReportsForegroundChanges() {
        val root = File("src/main/java/com/rvc/app")
        val writers = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.readText().contains("AppForeground.on") }.map { it.name }.toSet()
        assertEquals(setOf("RvcComposeActivity.kt"), writers)
        val activity = File(root, "RvcComposeActivity.kt").readText().replace("\r\n", "\n")
        fun body(start: String): String {
            assertTrue("缺少 $start", activity.contains(start))
            return activity.substringAfter(start).substringBefore("\n    }\n")
        }
        assertTrue(body("override fun onStart() {").contains("AppForeground.onStart(isInMultiWindowMode)"))
        assertTrue(body("override fun onStop() {").contains("AppForeground.onStop(isChangingConfigurations)"))
        assertTrue(body("override fun onMultiWindowModeChanged(").contains("AppForeground.onWindowModeChanged(isInMultiWindowMode)"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertEquals("应用只有这一个界面；再加界面时也要上报前后台", 1, Regex("<activity\\b(?!-)").findAll(manifest).count())
    }
}
