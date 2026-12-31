/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-224：开发者选项展开以后先是四行，各开各的。 */
class DeveloperGroupsTest {
    @Test fun openingOneGroupLeavesTheOthersAlone() {
        val (watch, engine) = DeveloperGroups.Group.entries
        assertTrue("一开始全收着", DeveloperGroups.NONE_OPEN.isEmpty())
        val one = DeveloperGroups.toggled(DeveloperGroups.NONE_OPEN, engine)
        val two = DeveloperGroups.toggled(one, watch)
        assertEquals("正在看的那组不会被合上", setOf(watch, engine), two)
        assertEquals(setOf(watch), DeveloperGroups.toggled(two, engine))
        assertEquals("再点一次就收起", DeveloperGroups.NONE_OPEN, DeveloperGroups.toggled(one, engine))
    }
}
