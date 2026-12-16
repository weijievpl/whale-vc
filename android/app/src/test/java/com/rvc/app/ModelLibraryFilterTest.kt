/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelLibraryFilterTest {
    private data class Item(val id: String, val name: String, val tags: Set<String> = emptySet(), val lastUsed: Long? = null)

    private val items = listOf(
        Item("a", "Hu_Tao", setOf("女声", "角色"), lastUsed = 300L),
        Item("b", "老王", setOf("male")),
        Item("c", "Local Import"),
        Item("d", "Raiden", setOf("female"), lastUsed = 900L),
        Item("e", "Zhongli", setOf("男声", "character"), lastUsed = 100L),
    )

    private fun run(filter: LibraryFilter, query: String = "") = ModelLibraryFilter.apply(
        items, filter, query, name = { it.name }, tags = { it.tags }, lastUsedAtMs = { it.lastUsed },
    ).map { it.id }

    @Test fun allKeepsOriginalOrder() {
        assertEquals(listOf("a", "b", "c", "d", "e"), run(LibraryFilter.ALL))
    }

    @Test fun maleAndFemaleUseNormalizedAliases() {
        assertEquals(listOf("b", "e"), run(LibraryFilter.MALE))
        assertEquals(listOf("a", "d"), run(LibraryFilter.FEMALE))
    }

    @Test fun characterMatchesChineseAndEnglishAliases() {
        assertEquals(listOf("a", "e"), run(LibraryFilter.CHARACTER))
    }

    @Test fun untaggedLocalImportOnlyAppearsUnderAll() {
        LibraryFilter.entries.filter { it != LibraryFilter.ALL }.forEach { filter ->
            assertTrue("$filter 不应包含无标签模型", "c" !in run(filter))
        }
        assertTrue("c" in run(LibraryFilter.ALL))
    }

    @Test fun recentShowsOnlyUsedModelsNewestFirst() {
        assertEquals(listOf("d", "a", "e"), run(LibraryFilter.RECENT))
    }

    @Test fun recentIgnoresZeroOrNegativeTimestamps() {
        val odd = listOf(Item("x", "X", lastUsed = 0L), Item("y", "Y", lastUsed = -5L), Item("z", "Z", lastUsed = 5L))
        val out = ModelLibraryFilter.apply(odd, LibraryFilter.RECENT, "", { it.name }, { it.tags }, { it.lastUsed })
        assertEquals(listOf("z"), out.map { it.id })
    }

    @Test fun searchIsCaseInsensitiveAndTreatsUnderscoreAsSpace() {
        assertEquals(listOf("a"), run(LibraryFilter.ALL, "hu tao"))
        assertEquals(listOf("a"), run(LibraryFilter.ALL, "  HU_TAO "))
        assertEquals(listOf("b"), run(LibraryFilter.ALL, "老王"))
    }

    @Test fun searchCombinesWithFilter() {
        assertEquals(listOf("e"), run(LibraryFilter.MALE, "zhong"))
        assertEquals(emptyList<String>(), run(LibraryFilter.FEMALE, "zhong"))
    }

    @Test fun blankQueryMatchesEverything() {
        assertTrue(ModelLibraryFilter.matchesQuery("任何名字", "   "))
    }

    @Test fun filterLabelsMatchVisualSpecOrder() {
        assertEquals(listOf("全部", "男声", "女声", "角色", "全音域", "最近使用"), LibraryFilter.entries.map { it.label })
    }

    @Test fun tagNormalizationMapsAliasesAndKeepsCustomTags() {
        assertEquals(RoleTags.MALE, RoleTags.normalize(" Male "))
        assertEquals(RoleTags.FEMALE, RoleTags.normalize("女"))
        assertEquals(RoleTags.CHARACTER, RoleTags.normalize("二次元"))
        assertEquals("低音炮", RoleTags.normalize("低音炮"))
        assertNull(RoleTags.normalize("   "))
        assertEquals(RoleTags.MAX_TAG_LENGTH, RoleTags.normalize("x".repeat(40))!!.length)
    }

    @Test fun normalizeAllDeduplicatesAndCapsCount() {
        assertEquals(setOf(RoleTags.MALE), RoleTags.normalizeAll(listOf("male", "男", "男声")))
        val many = (1..20).map { "t$it" }
        assertEquals(RoleTags.MAX_TAGS, RoleTags.normalizeAll(many).size)
    }
}
