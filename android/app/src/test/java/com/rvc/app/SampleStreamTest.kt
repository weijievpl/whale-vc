/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 样音只进内存：先问多长，再整个要；说的和给的对不上就不放；等着读的人一定有人叫醒。 */
class SampleStreamTest {
    /** 像真的一样：一块 ID3，再是一帧帧的声音。 */
    private fun mp3(size: Int) = ByteArray(size) { (it * 31).toByte() }.also { bytes ->
        byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 0x23).copyInto(bytes, 0, 0, minOf(10, size))
    }

    private inner class Site(val data: ByteArray) {
        val asked = ArrayList<String?>()
        var hungUp = 0
        var probe: () -> SampleReply = { reply(206, byteArrayOf(data[0]), "bytes 0-0/${data.size}") }
        var whole: () -> SampleReply = { reply(200, data) }

        fun reply(code: Int, body: ByteArray, range: String? = null, length: Long = body.size.toLong(), type: String? = "audio/mpeg", encoding: String? = null, stream: () -> InputStream = { ByteArrayInputStream(body) }) =
            SampleReply(code, type, encoding, range, length, stream) { hungUp++ }

        fun fetch(onTank: (SampleTank) -> Unit = {}): SampleTank? {
            var got: SampleTank? = null
            SampleFetch { _, range, _ ->
                asked += range
                if (range != null) probe() else whole()
            }.run("https://x.example/a.mp3", PartCord(), still = {}) { got = it; onTank(it) }
            return got
        }

        fun fails(): String = checkNotNull(runCatching { fetch() }.exceptionOrNull() as? SampleRefused) { "该拒绝却没有拒绝" }.message.orEmpty()
    }

    private fun SampleTank.all(): ByteArray = ByteArray(size).also { into ->
        var at = 0
        while (at < size) at += read(at.toLong(), into, at, size - at).also { check(it > 0) }
    }

    @Test fun oneByteFirstThenTheWholeThing() {
        val site = Site(mp3(20_289))
        val tank = checkNotNull(site.fetch())
        assertEquals(listOf("bytes=0-0", null), site.asked)
        assertEquals("两次都断开了", 2, site.hungUp)
        assertArrayEquals(site.data, tank.all())
        assertEquals("读到头了", -1, tank.read(20_289L, ByteArray(4), 0, 4))
    }

    @Test fun aSiteThatIgnoresRangesIsNotAskedTwice() {
        val site = Site(mp3(20_000)).apply { probe = { reply(200, data) } }
        assertArrayEquals(site.data, checkNotNull(site.fetch()).all())
        assertEquals(listOf<String?>("bytes=0-0"), site.asked)
    }

    @Test fun theLimitIsExactlyThreeMillionBytes() {
        val most = SampleFetch.MAX_BYTES.toInt()
        assertEquals(most, Site(mp3(most)).fetch()?.size)
        assertEquals(SampleFetch.UNFIT, Site(mp3(most + 1)).fails())
        val whole = Site(mp3(most + 1)).apply { probe = { reply(200, data) } }
        assertEquals(SampleFetch.UNFIT, whole.fails())
        assertEquals("太大的，正文一个字都不读", 1, whole.hungUp)
    }

    @Test fun anythingThatDoesNotAddUpIsRefused() {
        fun probe(make: Site.() -> SampleReply) = Site(mp3(20_000)).run { probe = { make() }; fails().also { assertEquals("不再问第二次", 1, asked.size); assertEquals(1, hungUp) } }
        fun whole(make: Site.() -> SampleReply) = Site(mp3(20_000)).run { whole = { make() }; fails().also { assertEquals(2, hungUp) } }
        val one = byteArrayOf(0x49)
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, "bytes 0-0/*") })
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, "bytes 1-1/20000") })
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, null) })
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, "bytes 0-0/0") })
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, "bytes 0-0/99999999999999999999") })
        assertEquals("说有却没给", SampleFetch.CUT, probe { reply(206, ByteArray(0), "bytes 0-0/20000") })
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, "bytes 0-0/20000", type = "text/html") })
        assertEquals(SampleFetch.UNFIT, probe { reply(206, one, "bytes 0-0/20000", encoding = "gzip") })
        for (gone in listOf(403, 404, 410)) assertEquals(SampleFetch.GONE, probe { reply(gone, one) })
        for (code in listOf(302, 416, 429, 500, 503)) assertEquals("跳转也不跟着去", SampleFetch.CUT, probe { reply(code, one) })

        assertEquals("和先前说的不一样长", SampleFetch.UNFIT, whole { reply(200, data.copyOf(19_999)) })
        assertEquals("没说多长", SampleFetch.UNFIT, whole { reply(200, data, length = -1L) })
        assertEquals("要整个却给一段", SampleFetch.CUT, whole { reply(206, data) })
        assertEquals("网页冒充声音", SampleFetch.UNFIT, whole { reply(200, ByteArray(20_000) { '<'.code.toByte() }) })
        assertEquals(SampleFetch.UNFIT, whole { reply(200, data, type = null) })
        assertEquals("没给完", SampleFetch.CUT, whole { reply(200, data.copyOf(15_000), length = 20_000L) })
        assertEquals("给多了", SampleFetch.UNFIT, whole { reply(200, data + data, length = 20_000L) })
    }

    @Test fun theHeadTellsSoundFromOtherThings() {
        fun fits(vararg bytes: Int, size: Int = 20_000) = Mp3Head.fits(ByteArray(10) { (bytes.getOrNull(it) ?: 0).toByte() }, minOf(bytes.size, 10), size)
        val id3 = intArrayOf('I'.code, 'D'.code, '3'.code, 4, 0, 0, 0, 0, 0, 35)
        assertEquals(true, fits(*id3))
        assertNull("还不够看", fits(*id3.copyOf(9)))
        assertEquals("歌名占满了，没有声音", false, fits(*id3, size = 48))
        assertEquals(true, fits(*id3, size = 49))
        assertEquals("长度写得不对", false, fits(*id3.copyOf().also { it[6] = 0x80 }))
        assertEquals(true, fits(0xff, 0xfb, 0x90, 0x00))
        assertEquals(true, fits(0xff, 0xf3, 0x40, 0xc4))
        for (bad in listOf(intArrayOf(0xff, 0xeb, 0x90, 0), intArrayOf(0xff, 0xf9, 0x90, 0), intArrayOf(0xff, 0xfb, 0xf0, 0), intArrayOf(0xff, 0xfb, 0x00, 0), intArrayOf(0xff, 0xfb, 0x9c, 0), intArrayOf('<'.code, 'h'.code, 't'.code, 'm'.code))) {
            assertEquals(bad.joinToString(), false, fits(*bad))
        }
        assertEquals("总共就这么点，看不出来就是不行", false, fits(0xff, 0xfb, size = 2))
    }

    /** 开头到了就能放，不用等整段；播放器读到还没来的地方就等着，来了马上接上。 */
    @Test fun playingStartsBeforeTheEndArrives() {
        val data = mp3(40_000)
        val later = CountDownLatch(1)
        val handed = CountDownLatch(1)
        val site = Site(data)
        site.whole = {
            site.reply(200, data, stream = {
                object : ByteArrayInputStream(data) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= 8_000) later.await(10, TimeUnit.SECONDS)
                        return super.read(b, off, minOf(len, 8_000))
                    }
                }
            })
        }
        var tank: SampleTank? = null
        val network = thread { site.fetch { tank = it; handed.countDown() } }
        assertTrue(handed.await(10, TimeUnit.SECONDS))
        val into = ByteArray(16)
        assertEquals(16, checkNotNull(tank).read(100L, into, 0, 16))
        assertArrayEquals(data.copyOfRange(100, 116), into)
        var far = 0
        val player = thread { far = checkNotNull(tank).read(39_990L, ByteArray(100), 0, 100) }
        while (checkNotNull(tank).waiting == 0) Thread.sleep(1)
        later.countDown()
        player.join(10_000)
        network.join(10_000)
        assertEquals("读到末尾有几个给几个", 10, far)
        assertEquals(0, checkNotNull(tank).waiting)
    }

    @Test fun nobodyIsLeftWaiting() {
        for (how in listOf<(SampleTank) -> Unit>({ it.close() }, { it.fail(IOException("断了")) })) {
            val tank = SampleTank(1_000)
            tank.put(ByteArray(10), 10)
            val said = arrayOfNulls<Result<Int>>(3)
            val readers = said.indices.map { i -> thread { said[i] = runCatching { tank.read(500L, ByteArray(4), 0, 4) } } }
            while (tank.waiting < 3) Thread.sleep(1)
            how(tank)
            readers.forEach { it.join(10_000) }
            assertEquals(0, tank.waiting)
            assertTrue(said.all { it != null && (it.getOrNull() == -1 || it.exceptionOrNull() is IOException) })
        }
        val closed = SampleTank(10).apply { close() }
        closed.put(ByteArray(10), 10)
        assertEquals("停了以后来的不要", 0, closed.got)
        assertEquals(-1, closed.read(0L, ByteArray(4), 0, 4))
    }
}
