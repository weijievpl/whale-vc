/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 没下完的文件怎么记账：几段不多不少拼成整个文件；账有一点对不上就当没有；记号和等待时间按规矩读。 */
class PartLedgerTest {
    private val sha = "a".repeat(64)
    private val mib = 1024L * 1024

    @Test fun thePartsCoverTheFileExactlyOnce() {
        for (size in listOf(1L, 3L, 4 * mib - 1, 4 * mib, 4 * mib + 3, 2048 * mib)) {
            val spans = PartLedger.plan(size)
            assertEquals("$size", if (size < 4 * mib) 1 else 4, spans.size)
            assertEquals(0L, spans.first().start)
            assertEquals("最后一个字节也有人管", size - 1, spans.last().end)
            spans.zipWithNext { a, b -> assertEquals("不重叠也不漏", a.end + 1, b.start) }
            val lengths = spans.map { it.end - it.start + 1 }
            assertTrue("差不多一样长", lengths.max() - lengths.min() <= 1)
            assertEquals(size, lengths.sum())
        }
    }

    private fun book(etag: String? = "\"v1\"", size: Long = 4 * mib) = PartLedger(sha, size, etag, "place", PartLedger.plan(size))

    @Test fun whatWasWrittenDownComesBack() {
        val nexts = listOf(700L, mib, 3 * mib, 3 * mib + 9)
        val back = checkNotNull(PartLedger.read(book().write(nexts), sha, 4 * mib, onDisk = 3 * mib + 9))
        assertEquals(nexts, back.spans.map { it.next })
        assertEquals("\"v1\"" to "place", back.etag to back.place)
        assertEquals("只数各段真正收到的", 700L + mib + 9, back.done)
        assertEquals(listOf(false, false, true, false), back.spans.map { it.full })
    }

    @Test fun aLedgerThatDoesNotAddUpIsIgnored() {
        val nexts = listOf(700L, mib, 2 * mib, 3 * mib + 9)
        val good = book().write(nexts)
        fun read(text: String = good, sha256: String = sha, size: Long = 4 * mib, onDisk: Long = 4 * mib) = PartLedger.read(text, sha256, size, onDisk)
        assertNotNull(read())
        assertNull("别的文件", read(sha256 = "b".repeat(64)))
        assertNull("大小变了", read(size = 4 * mib + 1))
        assertNull("手机里存的没有账上写的多", read(onDisk = 3 * mib + 8))
        assertNull("以前的记法", read(good.replace("\"v\":2", "\"v\":1")))
        assertNull("写到一半", read(good.dropLast(5)))
        assertNull("中间缺一块", read(good.replace("[$mib,", "[${mib + 1},")))
        assertNull("走过头了", read(book().write(listOf(mib + 1, mib, 2 * mib, 3 * mib))))
        assertNull("还没开始就往回走", read(book().write(listOf(0L, mib - 1, 2 * mib, 3 * mib))))
        assertNull("记号靠不住", read(good.replace("\\\"v1\\\"", "W/\\\"v1\\\"")))
        for (junk in listOf("", "null", "[]", "{}", "<html>")) assertNull(junk, read(junk))
    }

    @Test fun onlyAStrongMarkCanJoinTwoHalves() {
        assertEquals("\"abc-4\"", PartLedger.strong(" \"abc-4\" "))
        for (weak in listOf(null, "", "abc", "\"\"", "W/\"abc\"", "\"a\"b\"", "\"a b\"", "\"${"x".repeat(300)}\"")) assertNull("$weak", PartLedger.strong(weak))
    }

    @Test fun waitingTimesComeInTwoSpellings() {
        val noon = 1_798_545_600_000L // 2026-12-29 12:00:00 GMT
        assertEquals(7_000L, PartLedger.waitMs(" 7 ", noon))
        assertEquals(90_000L, PartLedger.waitMs("Tue, 29 Dec 2026 12:01:30 GMT", noon))
        assertEquals("已经过去了就不用等", 0L, PartLedger.waitMs("Tue, 29 Dec 2026 11:00:00 GMT", noon))
        assertEquals("再长也按一天算", 86_400_000L, PartLedger.waitMs("99999999999999999999", noon))
        for (none in listOf(null, "", "soon", "-5", "1.5")) assertNull("$none", PartLedger.waitMs(none, noon))
    }

    @Test fun thePlaceKeepsNoAddress() {
        val place = PartLedger.placeOf("/prod/lfs-objects/38/21/de84")
        assertEquals(32, place.length)
        assertNotEquals(place, PartLedger.placeOf("/prod/lfs-objects/38/21/de85"))
    }
}
