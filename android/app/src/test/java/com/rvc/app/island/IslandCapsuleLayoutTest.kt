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

/** 第三波 6b：收起态胶囊按物理挖孔左右对称分栏 + 3 柱 ≤20Hz 绘制期实时电平。 */
class IslandCapsuleLayoutTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/island/$rel").readText().replace("\r\n", "\n")

    @Test
    fun gapFollowsThePhysicalPunchHole() {
        assertEquals(IslandCapsuleLayout.MIN_GAP_DP, IslandCapsuleLayout.gapDp(null, 3f), 0f)
        assertEquals(IslandCapsuleLayout.MIN_GAP_DP, IslandCapsuleLayout.gapDp(0, 3f), 0f)
        // 90px 挖孔 @3x = 30dp：+ 两侧各 6dp 留白，扣掉 Row 在留空两侧已加的两份间距。
        assertEquals(30f + 2 * IslandCapsuleLayout.HOLE_MARGIN_DP - 2 * IslandCapsuleLayout.SPACING_DP, IslandCapsuleLayout.gapDp(90, 3f), 1e-4f)
        assertEquals("极小挖孔也至少留一道缝", IslandCapsuleLayout.MIN_GAP_DP, IslandCapsuleLayout.gapDp(3, 3f), 0f)
    }

    @Test
    fun gapCenterIsAlwaysTheCapsuleCenterSoTheCameraSitsInTheGap() {
        // 真机验收后改回对称：两栏等宽，留空区中心即胶囊中心，左右两侧量得一样。
        for (gap in listOf(4f, 28f, 40f)) {
            for (side in listOf(IslandCapsuleLayout.SIDE_MIN_DP, 60f, IslandCapsuleLayout.SIDE_MAX_DP)) {
                val width = IslandCapsuleLayout.widthDp(gap, side)
                val center = IslandCapsuleLayout.gapCenterDp(gap, side)
                assertEquals(width / 2f, center, 1e-4f)
                val holeLeft = center - gap / 2f - IslandCapsuleLayout.SPACING_DP
                assertEquals("左栏右缘到挖孔左缘的距离", IslandCapsuleLayout.PADDING_DP + side, holeLeft, 1e-4f)
                val holeRight = width - center - gap / 2f - IslandCapsuleLayout.SPACING_DP
                assertEquals("挖孔右缘到右栏外缘的距离", side + IslandCapsuleLayout.PADDING_DP, holeRight, 1e-4f)
            }
        }
    }

    @Test
    fun meterAnimatesOnlyWhileRunningVisibleAndAwake() {
        assertTrue(IslandMeterPolicy.shouldAnimate(engineRunning = true, faded = false, microDot = false, screenOn = true))
        assertFalse(IslandMeterPolicy.shouldAnimate(engineRunning = false, faded = false, microDot = false, screenOn = true))
        assertFalse("淡出后不刷新", IslandMeterPolicy.shouldAnimate(engineRunning = true, faded = true, microDot = false, screenOn = true))
        assertFalse("灭屏零循环", IslandMeterPolicy.shouldAnimate(engineRunning = true, faded = false, microDot = false, screenOn = false))
        assertFalse(IslandMeterPolicy.shouldAnimate(engineRunning = true, faded = false, microDot = true, screenOn = true))
        assertTrue("≤20Hz", IslandMeterPolicy.INTERVAL_MS >= 50L)
    }

    @Test
    fun barsAttackInstantlyReleaseSmoothlyAndNeverVanish() {
        val bars = FloatArray(IslandMeterPolicy.BARS)
        IslandMeterPolicy.step(bars, 0.25f)
        assertTrue("中间柱最高，三柱有起伏", bars[1] > bars[0] && bars[1] > bars[2])
        val peak = bars[1]
        IslandMeterPolicy.step(bars, 0f)
        assertTrue("回落平滑", bars[1] in 0f..peak && bars[1] > 0f)
        IslandMeterPolicy.step(bars, Float.NaN)
        assertTrue(bars.all { !it.isNaN() })
        assertEquals(IslandMeterPolicy.MIN_BAR_FRACTION, IslandMeterPolicy.barFraction(0f), 0f)
        assertEquals(1f, IslandMeterPolicy.barFraction(2f), 0f)
    }

    @Test
    fun capsuleSplitsAroundTheHoleAndHostSharesTheSameWidth() {
        val console = source("IslandConsole.kt")
        val capsule = console.substringAfter("fun IslandCollapsedCapsule(").substringBefore("private fun ActionPill(")
        assertFalse("不再 take(8) 硬截断", capsule.contains("take(8)"))
        assertFalse("不再用不会动的装饰字形", capsule.contains("〰"))
        assertTrue(capsule.contains("overflow = TextOverflow.Ellipsis"))
        assertTrue(capsule.contains("Spacer(Modifier.width(holeGapDp.dp))"))
        assertTrue("左栏宽由宿主给出", capsule.contains("Row(Modifier.width(sideColumnDp.dp)"))
        assertTrue("右栏与左栏等宽", capsule.contains("Box(Modifier.width(sideColumnDp.dp)"))
        val meter = console.substringAfter("private fun IslandLevelMeter(")
        assertTrue("只读输入电平", meter.contains("com.rvc.app.AppAudioPreview.inputLevel"))
        assertFalse("绝不写音频侧状态", Regex("AppAudioPreview\\.[A-Za-z]+\\s*=").containsMatchIn(meter))
        assertTrue(meter.contains("kotlinx.coroutines.delay(IslandMeterPolicy.INTERVAL_MS)"))
        val draw = meter.indexOf(".drawBehind {")
        assertTrue("节拍只在绘制阶段读取", draw >= 0 && meter.indexOf("tick.intValue // 绘制阶段读取") > draw)
        assertTrue("灭屏感知", meter.contains("android.content.Intent.ACTION_SCREEN_OFF"))
        val host = source("FloatingIslandHost.kt")
        assertTrue(host.contains("val gap = capsuleGapDp\n"))
        assertEquals("胶囊与控制台底下那一份留同一道空", 2, Regex("holeGapDp = gap,").findAll(host).count())
        assertTrue("每次挂窗口都按物理挖孔重算留空", host.substringAfter("private fun measureDisplay() {").substringBefore("\n    }\n")
            .contains("capsuleGapDp = IslandCapsuleLayout.gapDp(topCutoutWidthPx(), context.resources.displayMetrics.density)"))
        assertFalse("不再按 128dp 估算胶囊宽", host.contains("128f * context.resources.displayMetrics.density"))
        assertTrue(host.contains("IslandCapsuleLayout.widthDp(capsuleGapDp, capsuleSideDp)"))
    }
}
