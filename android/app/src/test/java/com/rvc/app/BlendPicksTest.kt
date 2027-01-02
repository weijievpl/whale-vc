/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.ModelPassport
import com.rvc.app.ui.design.WhaleHaptic
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-239：调色盘上选音色、调比例、起名字的规矩，和头像怎么晕染。 */
class BlendPicksTest {
    private fun picked(vararg ids: String) = ids.fold(BlendPicks()) { now, id -> now.toggle(id) }
    private fun role(id: String, passport: ModelPassport? = v2) = RoleInfo(id, id, File("roles/$id"), passport)
    private val v2 = ModelPassport("v2", 48_000)

    @Test fun voicesArePickedOneByOne() {
        val one = picked("a")
        assertFalse(one.ready)
        val three = picked("a", "b", "c")
        assertEquals(listOf("a", "b", "c"), three.ids)
        three.shares.forEach { assertEquals(1 / 3.0, it, 1e-9) }
        assertEquals(BlendWheel.CENTRE, three.at)
        val six = picked("a", "b", "c", "d", "e", "f")
        assertTrue(six.full)
        assertSame("满了不再加", six, six.toggle("g"))
        assertEquals(listOf("a", "c"), three.toggle("b").ids)
        assertEquals(BlendPicks(), one.toggle("a"))
    }

    /** 调好了比例再加一个、去掉一个，剩下几个之间的比例不乱。 */
    @Test fun addingAndRemovingKeepsTheRestInProportion() {
        val two = picked("a", "b").set(0, .8)
        assertEquals(.8, two.shares[0], 1e-9)
        val three = two.toggle("c")
        assertEquals(1 / 3.0, three.shares[2], 1e-9)
        assertEquals(4.0, three.shares[0] / three.shares[1], 1e-6)
        assertEquals(.8, three.toggle("c").shares[0], 1e-9)
        val gone = three.keep(setOf("a", "c"))
        assertEquals("列表里删掉的不占份额", listOf("a", "c"), gone.ids)
        assertEquals(1.0, gone.shares.sum(), 1e-9)
        assertSame(three, three.keep(setOf("a", "b", "c", "d")))
    }

    @Test fun draggingStopsAtTheCentreAndTheRim() {
        val two = picked("a", "b")
        val up = two.drag(0f, -5f)
        assertEquals(BlendWheel.Spot(0f, -1f), up.at)
        assertEquals(.99, up.shares[0], 1e-9)
        val back = up.drag(.03f, -.02f)
        assertEquals(BlendWheel.CENTRE, back.at)
        assertEquals(listOf(.5, .5), back.shares)
        assertEquals(BlendPicks(), BlendPicks().drag(.5f, .5f))
    }

    @Test fun theHandFeelsTheCentreAndEveryFivePercent() {
        val two = picked("a", "b")
        val off = two.drag(0f, -.5f)
        assertEquals(WhaleHaptic.PICK, BlendPicks.felt(off, two))
        assertEquals(WhaleHaptic.TICK, BlendPicks.felt(two, off))
        assertNull("动得不够多", BlendPicks.felt(off, off.drag(0f, -.501f)))
        assertNull(BlendPicks.felt(two, two))
    }

    @Test fun aNameIsSuggested() {
        assertEquals("小鲸 × 御姐", BlendPicks.suggest(listOf("小鲸", "御姐")))
        assertEquals("", BlendPicks.suggest(emptyList()))
        assertEquals("来源名字里看不见的字不带过来", "小鲸 × 御姐", BlendPicks.suggest(listOf("小\u200B鲸", "御姐\n")))
        val long = BlendPicks.suggest(List(6) { "很长很长的音色名字$it" })
        assertTrue(long, long.startsWith("很长很长的音色名字0") && long.endsWith("等 6 个"))
        for (names in listOf(List(2) { "长".repeat(40) }, List(6) { "\uD83D\uDC33".repeat(20) })) {
            val said = BlendPicks.suggest(names)
            assertTrue(said, said.codePointCount(0, said.length) <= 32)
        }
        assertEquals("一个表情不会被切成两半", "\uD83D\uDC33", BlendPicks.cut("\uD83D\uDC33\uD83D\uDC33", 1))
    }

    @Test fun voicesThatCannotMixSayWhy() {
        val roles = listOf(
            role("a"), role("b"), role("c", v2.copy(sampleRate = 40_000)), role("d", v2.copy(version = "v1")), role("e", v2.copy(pitched = false)), role("f", null), role("g"),
        )
        val before = BlendShelf.groups(roles, setOf("g"), BlendPicks())
        assertEquals("多的在前，旧格式在最后", listOf("a", "b", "g") to BlendShelf.OLD, before.first().items.map { it.role.modelId } to before.last().title)
        assertEquals("还没选的时候，只有用不了的选不了", setOf("f", "g"), before.flatMap { it.items }.filter { it.reason != null }.map { it.role.modelId }.toSet())
        val after = BlendShelf.groups(roles, setOf("g"), picked("c"))
        assertEquals("选了谁都不换次序", before.map { it.title }, after.map { it.title })
        val reasons = after.flatMap { it.items }.associate { it.role.modelId to it.reason }
        assertNull(reasons["c"])
        assertTrue(reasons.toString(), (reasons - "c").values.all { it != null } && "48 kHz" in checkNotNull(reasons["a"]))
        val many = List(7) { role("r$it") }
        val full = BlendShelf.groups(many, emptySet(), picked(*Array(6) { "r$it" })).single().items
        assertEquals("满了，剩下的选不了，选着的还能去掉", listOf(false, true), listOf(full.take(6).any { it.reason != null }, full.last().reason != null))
    }

    /** 头像：每个音色的那一边是它的颜色，占得多的盖得大；没有透明的点。 */
    @Test fun theCoverIsAGradientOfTheVoices() {
        val red = 0xffe03020.toInt()
        val blue = 0xff2040e0.toInt()
        val side = 32
        fun at(pixels: IntArray, x: Int, y: Int) = pixels[y * side + x]
        fun redder(argb: Int) = (argb shr 16 and 0xff) > (argb and 0xff)
        val even = BlendCover.pixels(side, listOf(.5, .5), listOf(red, blue))
        assertTrue(even.size == side * side && even.all { it ushr 24 == 0xff })
        assertTrue("上面红，下面蓝", redder(at(even, 16, 1)) && !redder(at(even, 16, 30)))
        val mostly = BlendCover.pixels(side, listOf(.9, .1), listOf(red, blue))
        assertTrue("占得多的盖得大", mostly.count(::redder) > even.count(::redder) + side)
        assertEquals("只有一个颜色时就是它", List(side * side) { red }, BlendCover.pixels(side, listOf(1.0), listOf(red)).toList())
        assertEquals(red, BlendCover.mixed(listOf(1.0, 0.0), listOf(red, blue)))
        val half = BlendCover.mixed(listOf(.5, .5), listOf(red, blue))
        assertTrue((half shr 16 and 0xff) in 0x21..0xdf && (half and 0xff) in 0x21..0xdf)
    }
}
