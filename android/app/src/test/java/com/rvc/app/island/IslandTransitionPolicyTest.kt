/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第三波 6a：灵动岛展开 / 收起平滑过渡，且完整保留 #107 / #121 的物理屏、容差防抖与重建窗口守卫。 */
class IslandTransitionPolicyTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/island/$rel").readText().replace("\r\n", "\n")

    @Test
    fun pivotFollowsTheCapsuleCenterAndClamps() {
        assertEquals(0.5f, IslandTransitionPolicy.pivotFraction(capsuleCenterPx = 540f, panelLeftPx = 120f, panelWidthPx = 840f), 1e-4f)
        assertEquals(0f, IslandTransitionPolicy.pivotFraction(50f, 120f, 840f), 0f)
        assertEquals(1f, IslandTransitionPolicy.pivotFraction(2000f, 120f, 840f), 0f)
        assertEquals("宽度未知时居中", 0.5f, IslandTransitionPolicy.pivotFraction(300f, 0f, 0f), 0f)
    }

    @Test
    fun startScaleMatchesTheCapsuleWidthWithinBounds() {
        assertEquals(128f / 420f, IslandTransitionPolicy.startScaleX(128f, 420f), 1e-4f)
        assertEquals(IslandTransitionPolicy.MIN_START_SCALE_X, IslandTransitionPolicy.startScaleX(8f, 420f), 0f)
        assertEquals(IslandTransitionPolicy.MIN_START_SCALE_X, IslandTransitionPolicy.startScaleX(0f, 420f), 0f)
        assertEquals(1f, IslandTransitionPolicy.startScaleX(500f, 420f), 0f)
        val g = IslandTransitionPolicy.enterGeometry(capsuleCenterPx = 540f, pillWidthPx = 128f * 3, panelLeftPx = 0f, panelWidthPx = 1080f)
        assertEquals(0.5f, g.pivotFractionX, 1e-4f)
        assertEquals(384f / 1080f, g.startScaleX, 1e-4f)
    }

    @Test
    fun onlyExpandedToCollapsedWaitsForTheReverseAnimation() {
        assertTrue(IslandTransitionPolicy.shouldDeferCollapse(wasExpanded = true, wantExpanded = false))
        assertFalse(IslandTransitionPolicy.shouldDeferCollapse(wasExpanded = false, wantExpanded = true))
        assertFalse(IslandTransitionPolicy.shouldDeferCollapse(wasExpanded = true, wantExpanded = true))
        assertFalse(IslandTransitionPolicy.shouldDeferCollapse(wasExpanded = false, wantExpanded = false))
        assertEquals(0.5f, IslandTransitionPolicy.lerp(0f, 1f, 0.5f), 0f)
        assertTrue("交接延时只有几帧，远短于收起动画", IslandTransitionPolicy.HANDOFF_MS < IslandTransitionPolicy.EXIT_MS)
    }

    @Test
    fun hostAttachesTheNewWindowBeforeRetiringTheOldOne() {
        val host = source("FloatingIslandHost.kt")
        val show = host.substringAfter("fun show(").substringBefore("fun onConfigurationChanged()")
        assertFalse("不得先拆旧窗口再挂新窗口", show.contains("if (view != null) hide()"))
        val add = show.indexOf("wm.addView(compose, lp)")
        val retire = show.indexOf("previous?.let { retireAfterHandoff(it.first, it.second) }")
        assertTrue("新窗口挂上之后才安排拆旧窗口", add in 0 until retire)
        assertTrue("每次形态切换仍重建 ComposeView（防半截）", show.contains("val compose = ComposeView(context)"))
        assertTrue(show.contains("IslandConsole(enter = enterGeometry)"))
        val retireBody = host.substringAfter("private fun retireAfterHandoff(").substringBefore("private fun disposeWindow(")
        assertTrue(retireBody.contains("IslandTransitionPolicy.HANDOFF_MS"))
        val hide = host.substringAfter("fun hide() {").substringBefore("private fun retireAfterHandoff(")
        assertTrue("hide() 连交接中的旧窗口一起回收", hide.contains("staleWindows.toList().forEach"))
    }

    @Test
    fun physicalDisplayToleranceAndRebuildGuardsFromPr107And121StayIntact() {
        val host = source("FloatingIslandHost.kt")
        assertTrue(host.contains("wm.maximumWindowMetrics.bounds"))
        assertFalse(host.contains("currentWindowMetrics.bounds"))
        assertTrue(host.contains("if (!IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)) return"))
        assertTrue(host.contains("IslandLayoutStabilityPolicy.movedBeyondTolerance(lp.x, lp.y, target.x, target.y)"))
        assertTrue(host.contains("IslandLayoutStabilityPolicy.canAutoRecenter("))
        assertTrue(host.contains("attachedExpanded != expanded"))
        assertFalse("不得在动画里逐帧改窗口布局", host.contains("withFrameNanos") || host.contains("withFrameMillis"))
    }

    @Test
    fun serviceDefersOnlyTheCollapseWindowSwap() {
        val svc = source("IslandOverlayService.kt")
        val set = svc.substringAfter("private fun setExpanded(expanded: Boolean) {").substringBefore("private fun setTriggerMode")
        assertTrue(set.contains("IslandTransitionPolicy.shouldDeferCollapse(snapshot.expanded, expanded)"))
        assertTrue(set.contains("if (seq == collapseSeq && !IslandStateBus.snapshot.value.expanded) applyVisibility()"))
        assertTrue(set.contains("IslandTransitionPolicy.EXIT_MS"))
        assertTrue("新的切换先作废排队中的换窗", set.indexOf("collapseSeq++") < set.indexOf("shouldDeferCollapse"))
        assertTrue("服务销毁也作废排队中的换窗", svc.substringAfter("override fun onDestroy()").contains("collapseSeq++"))
    }

    @Test
    fun panelMotionIsLayerOnlyAndBlurFree() {
        val console = source("IslandConsole.kt")
        assertTrue(console.contains("LaunchedEffect(state.expanded, reduceMotion)"))
        assertTrue(console.contains("transformOrigin = TransformOrigin(enter.pivotFractionX, 0f)"))
        assertTrue(console.contains("compositingStrategy = CompositingStrategy.ModulateAlpha"))
        assertTrue("收回后的胶囊淡入", console.contains("alpha = restingAlpha * appear.value"))
        for (file in listOf("IslandConsole.kt", "FloatingIslandHost.kt", "IslandOverlayService.kt")) {
            val text = source(file)
            for (banned in listOf("FLAG_BLUR_BEHIND", "setBlurBehindRadius", "RenderEffect", "Haze", ".blur(", "CompositingStrategy.Offscreen")) {
                assertFalse("$file 禁止 $banned", text.contains(banned))
            }
        }
    }
}
