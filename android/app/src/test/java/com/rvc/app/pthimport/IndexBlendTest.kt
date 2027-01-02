/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.nativeengine.FaissIvfIndex
import com.rvc.app.nativeengine.IndexPacker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-239：几份检索索引按份额合成一份。 */
class IndexBlendTest {
    @get:Rule val folder = TemporaryFolder()
    private val fixtures by lazy { BlendFixtures(folder.newFolder()) }
    private val dim = 8

    private fun source(mark: Int, share: Double, lists: Int = 4, each: Int = 250) =
        IndexBlend.Source(fixtures.index(folder.newFile(), dim, lists, each, mark.toFloat(), seed = mark.toLong()), share)

    /** 每条是谁的、是第几条。 */
    private fun owners(index: FaissIvfIndex): List<Pair<Int, Int>> {
        val row = FloatArray(dim)
        return (0 until index.nlist).flatMap { list ->
            (index.start(list) until index.start(list + 1)).map { slot -> index.feature(list, slot, row); row[0].toInt() to Math.round((row[0] - row[0].toInt()) * 65536) }
        }
    }

    @Test fun placesAreSharedOutByWeightAndAShortSourceGivesAllItHas() {
        assertEquals(listOf(7200, 3600, 1200), IndexBlend.quotas(listOf(50_000, 50_000, 50_000), listOf(0.6, 0.3, 0.1)))
        assertEquals(listOf(500, 6000), IndexBlend.quotas(listOf(500, 50_000), listOf(0.5, 0.5)))
        assertEquals("没有索引的那个不算在内", listOf(9000, 3000), IndexBlend.quotas(listOf(50_000, 50_000), listOf(0.45, 0.15)))
        assertTrue(IndexBlend.quotas(List(6) { 1_000_000 }, List(6) { 1.0 / 6 }).sum() <= IndexBlend.MOST)
    }

    @Test fun theMixHoldsEverySourceInProportionAndEvenlySpread() {
        val out = folder.newFile()
        val made = IndexBlend.write(listOf(source(1, 0.6), source(2, 0.3), source(3, 0.1)), dim, out, most = 500)
        assertEquals(listOf(300, 150, 50), made.taken)
        val index = FaissIvfIndex.load(out, dim)
        assertEquals(500, index.ntotal)
        val owners = owners(index)
        assertEquals("没有一条重复", 500, owners.toSet().size)
        assertEquals(mapOf(1 to 300, 2 to 150, 3 to 50), owners.groupingBy { it.first }.eachCount())
        // 原来四组一样大，挑出来每组也差不多一样多。
        for ((mark, total) in listOf(1 to 300, 2 to 150, 3 to 50)) {
            val perList = owners.filter { it.first == mark }.groupingBy { it.second / 250 }.eachCount()
            assertEquals(4, perList.size)
            assertTrue("$perList", perList.values.all { it in total / 4 - 1..total / 4 + 1 })
        }
    }

    @Test fun theSameInputsAlwaysGiveTheSameFile() {
        val sources = listOf(source(1, 0.7), source(2, 0.3))
        val (one, two) = List(2) { folder.newFile().also { out -> IndexBlend.write(sources, dim, out, most = 333) } }
        assertArrayEquals(one.readBytes(), two.readBytes())
    }

    @Test fun everyRowKeepsItsValuesAndFindsItselfAgain() {
        val sources = listOf(source(1, 0.5), source(2, 0.5))
        val out = folder.newFile()
        IndexBlend.write(sources, dim, out, most = 400)
        val index = FaissIvfIndex.load(out, dim)
        val originals = sources.flatMap { s -> FaissIvfIndex.load(s.file, dim).let { from -> FloatArray(dim).let { row -> (0 until from.nlist).flatMap { l -> (from.start(l) until from.start(l + 1)).map { from.feature(l, it, row); row.toList() } } } } }.toSet()
        val row = FloatArray(dim)
        for (list in 0 until index.nlist) for (slot in index.start(list) until index.start(list + 1) step 7) {
            index.feature(list, slot, row)
            assertTrue(row.toList() in originals)
            assertEquals("自己离自己最近", 0f, index.search(row.copyOf()).distances[0], 1e-6f)
        }
    }

    @Test fun eightBitSourcesAreReadToo() {
        val wide = source(1, 0.5)
        val small = folder.newFile().also { IndexPacker.pack(wide.file, it) }
        val (a, b) = FaissIvfIndex.load(wide.file, dim) to FaissIvfIndex.load(small, dim)
        assertTrue(b.packed)
        val (x, y) = FloatArray(dim) to FloatArray(dim)
        for (list in 0 until a.nlist) for (slot in a.start(list) until a.start(list + 1)) {
            a.feature(list, slot, x)
            b.feature(list, slot, y)
            assertArrayEquals(x, y, 2e-2f)
        }
        val made = IndexBlend.write(listOf(IndexBlend.Source(small, 0.5), source(2, 0.5)), dim, folder.newFile(), most = 200)
        assertEquals(listOf(100, 100), made.taken)
    }

    @Test fun tooManyGroupsAreMergedWithoutLosingRows() {
        val out = folder.newFile()
        val made = IndexBlend.write(listOf(source(1, 0.5, lists = 120, each = 10), source(2, 0.5, lists = 120, each = 10)), dim, out, most = 2400)
        assertTrue("${made.lists} 组", made.lists in 2..128)
        assertEquals(2400, FaissIvfIndex.load(out, dim).ntotal)
        assertEquals(2400, owners(FaissIvfIndex.load(out, dim)).toSet().size)
    }
}
