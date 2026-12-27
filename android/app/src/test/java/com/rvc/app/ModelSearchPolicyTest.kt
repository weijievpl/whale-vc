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

/** 第二波 5a：音色库两个标签各记各的搜索词；社区广场什么时候自动搜，见 [CommunityPlazaTest]。 */
class ModelSearchPolicyTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun communityQueryTrimsAndFallsBackToDefault() {
        assertEquals("派蒙", ModelSearchPolicy.communityQuery("  派蒙 "))
        assertEquals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ModelSearchPolicy.communityQuery(""))
        assertEquals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ModelSearchPolicy.communityQuery("   "))
    }

    @Test
    fun autoSearchOnlyOnFirstEntryOrWhenTheQueryChanged() {
        assertTrue("首次进入魔搭自动搜一次", ModelSearchPolicy.shouldAutoSearch(null, ""))
        assertTrue(ModelSearchPolicy.shouldAutoSearch(null, "派蒙"))
        assertFalse("搜索词没变：保留上次结果，不重复请求", ModelSearchPolicy.shouldAutoSearch("派蒙", " 派蒙 "))
        assertTrue("改了搜索词没按搜索就走开：切回来按新词重搜", ModelSearchPolicy.shouldAutoSearch("RVC", "钟离"))
        assertFalse("清空搜索词不触发重搜", ModelSearchPolicy.shouldAutoSearch("钟离", ""))
    }

    @Test
    fun eachTabHasItsOwnHint() {
        assertEquals("音色页只有两段，编号和文字对得上", listOf("我的音色", "社区广场"),
            listOf(ModelSearchPolicy.MINE, ModelSearchPolicy.COMMUNITY).map { ModelSearchPolicy.TABS[it] })
        assertEquals(2, ModelSearchPolicy.TABS.size)
        assertEquals("搜索我的音色", ModelSearchPolicy.hint(ModelSearchPolicy.MINE))
        assertEquals("搜音色，或贴魔搭 / HF 链接", ModelSearchPolicy.hint(ModelSearchPolicy.COMMUNITY))
    }

    @Test
    fun wordsTypedInTheCommunityTabNeverFilterTheOtherTabs() {
        val mine = ModelSearchPolicy.Queries().with(ModelSearchPolicy.MINE, "胡桃")
        val searched = mine.with(ModelSearchPolicy.COMMUNITY, "YinLai/yinlai-rvc-voices")
        assertEquals("胡桃", searched[ModelSearchPolicy.MINE])
        assertEquals("切回社区广场，词和结果还对得上", "YinLai/yinlai-rvc-voices", searched[ModelSearchPolicy.COMMUNITY])
        assertFalse(ModelSearchPolicy.shouldAutoSearch("YinLai/yinlai-rvc-voices", searched[ModelSearchPolicy.COMMUNITY]))
        assertEquals("清空只清自己的", "胡桃", searched.with(ModelSearchPolicy.COMMUNITY, "")[ModelSearchPolicy.MINE])
    }

    @Test
    fun filterButtonReusesChipsInABlurFreePopup() {
        val library = source("GlassModelLibrary.kt")
        val button = library.substringAfter("internal fun ModelFilterButton(").substringBefore("/** 筛选胶囊的小箭头")
        assertTrue(button.contains("androidx.compose.ui.window.Popup("))
        assertTrue("浮层复用原筛选胶囊（保留 Role.Tab 读屏语义）", button.contains("ModelFilterChips(selected, onSelect)"))
        assertTrue(button.contains("stateDescription = \"筛选：\${selected.label}\",") && button.contains("this.stateDescription = said"))
        for (banned in listOf("blur(", "RenderEffect", "Haze", "layerBackdrop", "Color(0x", "▾", "▴")) {
            assertFalse("筛选胶囊不得出现 $banned", button.contains(banned))
        }
        assertTrue(ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP >= 44f)
        assertTrue(ModelLibraryGeometry.FILTER_POPUP_OFFSET_DP > ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP)
    }
}
