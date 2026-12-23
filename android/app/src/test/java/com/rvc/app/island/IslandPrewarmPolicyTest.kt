/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import com.rvc.app.island.IslandPrewarmPolicy.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** T-129：控制台什么时候提前备好，备好的那一扇什么时候还能用。 */
class IslandPrewarmPolicyTest {

    private fun next(shown: IslandPresence? = IslandPresence.CAPSULE, leaving: Boolean = false, dragging: Boolean = false, ready: Boolean = false): Step =
        IslandPrewarmPolicy.next(shown, leaving, dragging, ready)

    @Test fun aSettledCapsulePreparesExactlyOnePanel() {
        assertEquals(Step.PREPARE, next())
        assertEquals("已经备好一扇了", Step.SKIP, next(ready = true))
    }

    @Test fun nothingIsPreparedWithoutACapsuleOnScreen() {
        for (shown in listOf(null, IslandPresence.HIDDEN, IslandPresence.PANEL)) for (dragging in listOf(false, true)) {
            assertEquals("屏幕上是 $shown", Step.SKIP, next(shown = shown, dragging = dragging))
        }
        assertEquals("正缩回挖孔", Step.SKIP, next(leaving = true))
    }

    /** 手指正拖着胶囊时不做重活，等松手再说。 */
    @Test fun theFingerComesFirst() {
        assertEquals(Step.LATER, next(dragging = true))
        assertEquals("备好了就不再排队", Step.SKIP, next(dragging = true, ready = true))
    }

    /** 排版时用到的任何一样变了，备好的那一扇都不能再用。 */
    @Test fun anyChangeInTheSurroundingsNeedsANewLayout() {
        val upright = IslandLayoutStabilityPolicy.DisplaySizePx(1440, 3200)
        val key = IslandPrewarmPolicy.Key(upright, density = 3.5f, fontScale = 1f, reduced = false, mode = IslandTriggerMode.HYBRID)
        assertEquals("什么都没变就接着用", key, IslandPrewarmPolicy.Key(IslandLayoutStabilityPolicy.DisplaySizePx(1440, 3200), 3.5f, 1f, false, IslandTriggerMode.HYBRID))
        val changed = listOf(
            key.copy(display = IslandLayoutStabilityPolicy.DisplaySizePx(3200, 1440)),
            key.copy(density = 3f),
            key.copy(fontScale = 1.15f),
            key.copy(reduced = true),
            key.copy(mode = IslandTriggerMode.VOLUME_KEY_ONLY),
        )
        for (other in changed) assertNotEquals(key, other)
    }
}
