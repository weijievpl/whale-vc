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

/** 第二波 5a：音色库三 Tab 共用搜索词、魔搭首次进入自动搜、标题下控件压成两行。 */
class ModelSearchPolicyTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun communityQueryTrimsAndFallsBackToDefault() {
        assertEquals("派蒙", ModelSearchPolicy.communityQuery("  派蒙 "))
        assertEquals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ModelSearchPolicy.communityQuery(""))
        assertEquals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ModelSearchPolicy.communityQuery("   "))
    }

    @Test
    fun autoSearchOnlyOnFirstEntryOrWhenTheSharedQueryChanged() {
        assertTrue("首次进入魔搭自动搜一次", ModelSearchPolicy.shouldAutoSearch(null, ""))
        assertTrue(ModelSearchPolicy.shouldAutoSearch(null, "派蒙"))
        assertFalse("搜索词没变：保留上次结果，不重复请求", ModelSearchPolicy.shouldAutoSearch("派蒙", " 派蒙 "))
        assertTrue("在别的 Tab 改了搜索词：切入时按新词重搜", ModelSearchPolicy.shouldAutoSearch("RVC", "钟离"))
        assertFalse("清空搜索词不触发重搜", ModelSearchPolicy.shouldAutoSearch("钟离", ""))
    }

    @Test
    fun eachTabHasItsOwnHintOnTheSharedField() {
        assertEquals("搜索我的模型", ModelSearchPolicy.hint(0))
        assertEquals("搜索内置音色", ModelSearchPolicy.hint(1))
        assertTrue(ModelSearchPolicy.hint(2).contains("魔搭社区") && ModelSearchPolicy.hint(2).contains(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY))
    }

    @Test
    fun screenSharesOneQueryAcrossTabsAndAutoSearchesCommunity() {
        val screen = source("GlassRealModelScreen.kt")
        assertEquals("只有一个共用搜索词", 1, Regex("var query by remember \\{ mutableStateOf\\(\"\"\\) \\}").findAll(screen).count())
        assertFalse(screen.contains("libraryQuery") || screen.contains("modelQuery"))
        assertTrue(screen.contains("ModelSearchPolicy.communityQuery(query)"))
        val effect = screen.substringAfter("LaunchedEffect(sourceTab) {").substringBefore("\n    }\n")
        assertTrue("切到魔搭按策略自动搜", effect.contains("ModelSearchPolicy.shouldAutoSearch(lastCommunityQuery, query)") && effect.contains("searchModels()"))
        val search = screen.substringAfter("fullSpan(\"search\")").substringBefore("\n            }\n")
        assertTrue("搜索区完整包含导入和社区操作", search.contains("if (sourceTab == 0)") && search.contains("else if (sourceTab == 2)"))
        assertTrue("筛选和计数一起收进搜索区", search.contains("ModelFilterButton("))
        assertTrue(search.contains("导入本机模型"))
        assertTrue(search.contains("\$sectionLabel · \$sectionCount"))
        assertTrue(search.contains("ModelSearchPolicy.hint(sourceTab)"))
        assertFalse("不再单独占一整行筛选胶囊", screen.contains("fullSpan(\"filters\")"))
    }

    @Test
    fun filterButtonReusesChipsInABlurFreePopup() {
        val library = source("GlassModelLibrary.kt")
        val button = library.substringAfter("internal fun ModelFilterButton(").substringBefore("/** 卡片右下角")
        assertTrue(button.contains("androidx.compose.ui.window.Popup("))
        assertTrue("浮层复用原筛选胶囊（保留 Role.Tab 读屏语义）", button.contains("ModelFilterChips(selected, onSelect)"))
        assertTrue(button.contains("stateDescription = \"筛选：\${selected.label}\""))
        for (banned in listOf("blur(", "RenderEffect", "Haze", "layerBackdrop", "Color(0x", "▾", "▴")) {
            assertFalse("筛选胶囊不得出现 $banned", button.contains(banned))
        }
        assertTrue(ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP >= 48f)
        assertTrue(ModelLibraryGeometry.FILTER_POPUP_OFFSET_DP > ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP)
    }
}
