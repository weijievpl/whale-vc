/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.audio.Tuning
import com.rvc.app.rack.Band
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.ProRack
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-235：AI 每次动手之前的样子记得住、退得回，关掉应用也在。 */
class McpBookTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = 1_000L
    private val file by lazy { File(folder.root, "book.json") }
    private fun open(at: File = file) = McpBook({ at }, { now })
    private val blank = Tuning(0, 0.3f, 0.33f, 1f, 0f, EchidnaRack.Params())
    private fun past(pitch: Int, id: String = "a") = PastTuning(id, "音色 $id", blank.copy(pitch = pitch))
    private fun McpBook.edit(from: Int, to: Int, id: String = "a", epoch: String = "e1") = settle(id, blank.copy(pitch = to), touch("调", epoch, past(from, id)))
    private fun McpBook.undone(): List<Int?> = back { emptyList() }.tunings.map { it.tuning.pitch }

    /** 边听边调，一连十几下是一件事：退一次就回到头一下之前。 */
    @Test fun aRunOfSmallStepsIsOneThing() {
        val book = open()
        book.edit(0, 3)
        now += 60_000
        book.edit(3, 5)
        book.edit(5, 9, epoch = "e1")
        assertEquals(1, book.depth())
        assertEquals(listOf<Int?>(0), book.undone())
        assertEquals(0, book.depth())
        assertNull(book.last.value)
    }

    @Test fun whatTheUserDidInBetweenIsNotLost() {
        val book = open()
        book.edit(0, 3)
        // 用户自己把 3 改成了 6。
        book.edit(6, 9)
        assertEquals(2, book.depth())
        assertEquals("先退回到用户自己定的", listOf<Int?>(6), book.undone())
        assertEquals(listOf<Int?>(0), book.undone())
    }

    @Test fun aLongPauseOrANewConnectionStartsOver() {
        val book = open()
        book.edit(0, 3)
        now += 11 * 60_000
        book.edit(3, 5)
        book.edit(5, 7, epoch = "e2")
        assertEquals(3, book.depth())
    }

    /** 换了音色就是另一件事：退 b 的时候碰不到 a，用户中间在 a 上改的也就不会丢。 */
    @Test fun eachVoiceGoesBackOnItsOwn() {
        val book = open()
        book.edit(0, 3, "a")
        book.edit(1, 4, "b")
        book.edit(3, 8, "a")
        assertEquals(listOf("a" to 3, "b" to 1, "a" to 0), List(3) { book.back { emptyList() }.tunings.single().let { it.roleId to it.tuning.pitch } })
    }

    @Test fun aTouchThatChangedNothingLeavesNoTrace() {
        val book = open()
        book.edit(4, 4)
        assertEquals(0, book.depth())
        // 动到一半出了错，不知道变没变：留着退路。
        book.settle("a", null, book.touch("调", "e1", past(4)))
        assertEquals(1, book.depth())
        // 看不出后来的 5 是谁改的，就当是用户改的。
        book.edit(5, 9)
        assertEquals(listOf<Int?>(5), book.undone())
    }

    @Test fun nothingSlipsIntoAnOlderStepAfterAnEmptyOne() {
        val book = open()
        book.edit(0, 2)
        // 用户改成 5；AI 说了一句等于没说的；再真的动一下。
        book.edit(5, 5)
        book.edit(5, 6)
        assertEquals(listOf<Int?>(5), book.undone())
        assertEquals(listOf<Int?>(0), book.undone())
    }

    /** 退过以后再调，是新的一件事，不能并进更早的那一件里一起退掉。 */
    @Test fun aStepAfterGoingBackIsNew() {
        val book = open()
        book.edit(0, 3)
        book.edit(6, 9)
        book.undone()
        book.edit(6, 11)
        assertEquals(listOf<Int?>(6), book.undone())
        assertEquals(listOf<Int?>(0), book.undone())
    }

    @Test fun everythingOutlivesTheApp() {
        val rack = EchidnaRack.Params().copy(masterEnabled = true, reverbOn = true, reverbWetPercent = 12f, pro = ProRack(listOf(Band(95.5f, -3.3f, 1.25f, BandShape.LOW_SHELF)), Exciter(3_000f), 2f))
        val tuned = Tuning(7, 0.61f, 0.2f, 0.45f, 0.37f, rack, formantExact = true, vitality = 80)
        val page = BookPage("备注", "领夹麦", "宿舍", "c_12345678", listOf(BookShot("唱歌", "a", "小鲸", "WV1.码", 99L)))
        open().turn("改个人档案", "e1", page, listOf(PastTuning("a", "小鲸", tuned)))
        val later = open()
        assertEquals(page, later.page())
        assertEquals(1, later.depth())
        assertEquals("改个人档案", later.last.value?.say)
        val back = later.back { emptyList() }
        assertEquals(tuned, back.tunings.single().tuning)
        assertEquals("档案也回到改之前", BookPage(), later.page())
        assertEquals(BookPage(), open().page())
        assertEquals(0, open().depth())
    }

    @Test fun onlyTheLastTenAreKept() {
        val book = open()
        repeat(14) { book.turn("第 $it 次", "e1", BookPage(note = "$it")) }
        assertEquals(10, open().depth())
        repeat(10) { book.back { emptyList() } }
        assertEquals("最早能退到第 4 次之前", "3", book.page().note)
        assertEquals(McpNo.MISSING, assertThrows(McpNo::class.java) { book.back { emptyList() } }.code)
    }

    /** 手机上没换回去，就不能说退过了。 */
    @Test fun aFailedReturnCanBeTriedAgain() {
        val book = open()
        book.turn("改", "e1", BookPage(note = "新的"), listOf(past(3)))
        assertEquals(McpNo.CLOSED, assertThrows(McpNo::class.java) { book.back { throw McpNo(McpNo.CLOSED, "断开了") } }.code)
        assertEquals(1, book.depth())
        assertEquals("新的", book.page().note)
        assertEquals(listOf<Int?>(3), book.undone())
    }

    @Test fun whatCannotBeSavedDoesNotHappen() {
        // 上一层是个文件，建不了目录，也就写不进去。
        val book = open(File(folder.newFile("blocked"), "book.json"))
        assertEquals(McpNo.BROKE, assertThrows(McpNo::class.java) { book.turn("改", "e1", BookPage(note = "新的")) }.code)
        assertEquals(BookPage(), book.page())
        assertEquals(0, book.depth())
        assertNotNull("边听边调的那种，这次开着应用时还退得回去", book.touch("调", "e1", past(3)))
        assertEquals(listOf<Int?>(3), book.undone())
    }

    /** 退的时候没写进去：这次退成了，以后也要补上，不能重开应用又冒出来。 */
    @Test fun whatWasNotWrittenIsWrittenLater() {
        val book = open()
        book.turn("改", "e1", BookPage(note = "新的"))
        val kept = file.readBytes()
        // 同名的目录占住临时文件的位置，写不进去。
        val block = File(folder.root, "book.json.part/x").apply { mkdirs() }
        book.back { emptyList() }
        assertEquals(BookPage(), book.page())
        assertArrayEquals(kept, file.readBytes())
        block.parentFile.deleteRecursively()
        assertEquals(0, book.depth())
        assertEquals(BookPage(), open().page())
    }

    /** 文件在、可是读不出来，和没有文件是两回事：不能拿空的去盖掉它。 */
    @Test fun aFileThatCannotBeReadIsNotReplaced() {
        file.mkdirs()
        val book = open()
        assertEquals(McpNo.BROKE, assertThrows(McpNo::class.java) { book.turn("改", "e1", BookPage(note = "新的")) }.code)
        assertTrue(file.isDirectory)
        file.delete()
        open().turn("改", "e1", BookPage(note = "原来就有的"))
        assertEquals("读得出来以后照旧", "原来就有的", book.page().note)
    }

    /** 两个音色只退成了一个：留下没退成的那个，已经退成的和档案都不再动。 */
    @Test fun whatCouldNotGoBackWaitsForAnotherTry() {
        val book = open()
        book.turn("导入", "e1", BookPage(note = "新的"), listOf(past(1, "a"), past(2, "b")))
        book.back { it.tunings.takeLast(1) }
        assertEquals("档案退了", BookPage(), book.page())
        assertEquals(1, book.depth())
        book.turn("改", "e1", BookPage(note = "后来写的"))
        book.back { emptyList() }
        val again = open().back { emptyList() }
        assertEquals(listOf("b"), again.tunings.map { it.roleId })
        assertNull("重开应用也记得，而且不带着旧档案", again.page)
    }

    /** 用户点头的是那一次，这会儿最近的已经不是它：不退。 */
    @Test fun onlyTheStepThatWasShownGoesBack() {
        val book = open()
        book.edit(0, 3)
        val shown = book.last.value
        book.edit(1, 4, "b")
        assertEquals(McpNo.BUSY, assertThrows(McpNo::class.java) { book.back(shown) { emptyList() } }.code)
        assertEquals(2, book.depth())
        assertEquals("b", book.back(book.last.value) { emptyList() }.tunings.single().roleId)
    }

    /** 正在退的时候来了一笔新的：等退完再记，两边都算数。 */
    @Test fun aChangeWaitsForTheOneBeforeIt() {
        val book = open()
        book.turn("改", "e1", BookPage(note = "一"))
        lateinit var next: Queued<BookPast>
        book.back {
            next = Queued { book.turn("又改", "e1", BookPage(note = "二")) }
            emptyList()
        }
        assertEquals(BookPage(), next.get().page)
        assertEquals("二", book.page().note)
        assertEquals(1, book.depth())
    }

    @Test fun aTornFileIsAFreshStart() {
        open().turn("改", "e1", BookPage(note = "一句"))
        file.writeText(file.readText().dropLast(9))
        assertEquals(BookPage(), open().page())
        assertEquals(0, open().depth())
        for (odd in listOf("", "[]", """{"v":2,"page":{},"pasts":[]}""", """{"v":1,"page":{"shots":[7]},"pasts":[]}""")) {
            file.writeText(odd)
            assertEquals(odd, BookPage(), open().page())
        }
        open().turn("改", "e1", BookPage(note = "又能用了"))
        assertEquals("又能用了", open().page().note)
    }
}
