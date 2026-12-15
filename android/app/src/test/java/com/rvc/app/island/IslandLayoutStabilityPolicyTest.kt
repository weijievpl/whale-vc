package com.rvc.app.island

import com.rvc.app.island.IslandLayoutStabilityPolicy.DisplaySizePx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 小米小窗 / 分屏下灵动岛跳位闪烁的纯 JVM 回归（生产类 [IslandLayoutStabilityPolicy]）。 */
class IslandLayoutStabilityPolicyTest {
    @Test fun smallWindowConfigChangeKeepsIslandInPlace() {
        // 进程配置跟着主界面小窗在 720 / 960 / 1080 间变化，但物理屏一直是 1440×3200。
        val physical = DisplaySizePx(1440, 3200)
        repeat(3) { assertFalse(IslandLayoutStabilityPolicy.displayChanged(physical, DisplaySizePx(1440, 3200))) }
    }

    @Test fun rotationFoldOrFirstLayoutRecenters() {
        val portrait = DisplaySizePx(1440, 3200)
        assertTrue(IslandLayoutStabilityPolicy.displayChanged(portrait, DisplaySizePx(3200, 1440)))
        assertTrue("折叠屏展开", IslandLayoutStabilityPolicy.displayChanged(portrait, DisplaySizePx(2160, 1856)))
        assertTrue("从未排过版", IslandLayoutStabilityPolicy.displayChanged(null, portrait))
    }

    @Test fun autoRecenterOnlyForUnpersistedUndraggedCollapsedIsland() {
        assertTrue(IslandLayoutStabilityPolicy.canAutoRecenter(anchorPersisted = false, userDragged = false, collapsed = true))
        assertFalse("用户保存过的锚点不动", IslandLayoutStabilityPolicy.canAutoRecenter(true, false, true))
        assertFalse("拖动过 / 正在拖动不动", IslandLayoutStabilityPolicy.canAutoRecenter(false, true, true))
        assertFalse("展开面板不动", IslandLayoutStabilityPolicy.canAutoRecenter(false, false, false))
    }

    @Test fun subTwoPixelJitterNeverTriggersUpdate() {
        assertEquals(2, IslandLayoutStabilityPolicy.RELAYOUT_TOLERANCE_PX)
        assertFalse(IslandLayoutStabilityPolicy.movedBeyondTolerance(100, 20, 102, 22))
        assertFalse(IslandLayoutStabilityPolicy.movedBeyondTolerance(0, 0, -2, 2))
        assertTrue(IslandLayoutStabilityPolicy.movedBeyondTolerance(100, 20, 103, 20))
        assertTrue(IslandLayoutStabilityPolicy.movedBeyondTolerance(100, 20, 100, 17))
    }

    @Test fun layoutCallbackLoopConvergesAfterOneUpdate() {
        // 模拟「updateViewLayout → 重新布局 → 回调」：药丸宽度奇偶取整让目标在 ±1px 间来回。
        var x = 0
        var y = 0
        var updates = 0
        repeat(50) { i ->
            val targetX = if (i % 2 == 0) 656 else 657
            val targetY = if (i % 2 == 0) 18 else 19
            if (IslandLayoutStabilityPolicy.canAutoRecenter(false, false, true) &&
                IslandLayoutStabilityPolicy.movedBeyondTolerance(x, y, targetX, targetY)
            ) {
                x = targetX
                y = targetY
                updates++
            }
        }
        assertEquals("首次放置后不得再自激重排", 1, updates)
    }
}
