package com.rvc.app.island

import org.junit.Assert.*
import org.junit.Test

class IslandWindowPolicyTest {
    /** 「仅音量键」的小点也能按住拖走；任何形态都不能变成点不到的窗口。 */
    @Test fun everyModeStaysTouchable() {
        for (mode in IslandTriggerMode.entries) for (expanded in listOf(true, false)) {
            val flags = IslandWindowPolicy.islandFlags(expanded, mode)
            assertEquals(0, flags and android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            assertNotEquals("不抢输入法和返回键", 0, flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }

    @Test fun onlyTheVolumeKeyModeShrinksToAMicroDot() {
        assertEquals(listOf(IslandTriggerMode.VOLUME_KEY_ONLY), IslandTriggerMode.entries.filter(IslandTriggerPolicy::isMicroDot))
        assertEquals(8f, IslandCapsuleLayout.MICRO_DOT_DP, 0f)
    }

    @Test fun expandedSafeTopFallsBackToDimenAndFloorWhenServiceInsetsAreZero() {
        // Service context on Android 14–17 may return 0 insets and null cutout.
        val withDimen = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 0, insetStatusBarPx = 0, dimenStatusBarPx = 128, density = 3f)
        assertEquals(128 + 24, withDimen)
        val allZero = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 0, insetStatusBarPx = 0, dimenStatusBarPx = 0, density = 3f)
        assertEquals(108 + 24, allZero)
    }

    @Test fun expandedSafeTopHonorsLargerCutoutOrStatusBarInset() {
        val top = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 150, insetStatusBarPx = 120, dimenStatusBarPx = 110, density = 3.5f)
        assertEquals(150 + 28, top)
    }

    /** T-129：少了「允许越界」，系统会把控制台按回屏幕里，贴不到真正的边角；窗口外的点按仍只有控制台要知道。 */
    @Test fun bothShapesMayReachTheScreenEdgeAndOnlyThePanelHearsOutsideTouches() {
        val noLimits = android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val watchOutside = android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        for (mode in IslandTriggerMode.entries) {
            val expandedFlags = IslandWindowPolicy.islandFlags(expanded = true, mode = mode)
            val collapsedFlags = IslandWindowPolicy.islandFlags(expanded = false, mode = mode)
            assertNotEquals(0, expandedFlags and noLimits)
            assertNotEquals(0, collapsedFlags and noLimits)
            assertNotEquals(0, expandedFlags and watchOutside)
            assertEquals(0, collapsedFlags and watchOutside)
        }
    }

    /** 横屏游戏里状态栏是收着的：贴着上沿展开。竖屏照旧让到状态栏下面。 */
    @Test fun landscapeOpensAtTheVeryTopInsteadOfLeavingRoomForAStatusBar() {
        val bar = IslandWindowPolicy.statusBarPx(cutoutTopPx = 100, insetStatusBarPx = 126, dimenStatusBarPx = 120, density = 3.5f)
        assertEquals(126, bar)
        val safe = IslandWindowPolicy.expandedSafeTopPx(cutoutTopPx = 100, insetStatusBarPx = 126, dimenStatusBarPx = 120, density = 3.5f)
        assertEquals("状态栏下沿再空 8dp", bar + 28, safe)
        assertEquals(safe, IslandWindowPolicy.panelTopPx(landscape = false, expandedSafeTopPx = safe, density = 3.5f))
        assertEquals("只留 8dp", 28, IslandWindowPolicy.panelTopPx(landscape = true, expandedSafeTopPx = safe, density = 3.5f))
    }
}
