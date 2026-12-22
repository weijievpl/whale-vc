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

    @Test fun expandedFlagsOmitNoLimitsWhileCollapsedRetainsCutoutPlacement() {
        val expandedFlags = IslandWindowPolicy.islandFlags(expanded = true, mode = IslandTriggerMode.HYBRID)
        val collapsedFlags = IslandWindowPolicy.islandFlags(expanded = false, mode = IslandTriggerMode.HYBRID)
        val noLimits = android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val watchOutside = android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        assertEquals(0, expandedFlags and noLimits)
        assertNotEquals(0, expandedFlags and watchOutside)
        assertNotEquals(0, collapsedFlags and noLimits)
    }
}
