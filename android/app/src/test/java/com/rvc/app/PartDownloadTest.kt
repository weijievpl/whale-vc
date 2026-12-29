/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.PthHead
import com.rvc.app.pthimport.PthImportErrors
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 断了接着下、大文件分四段下：接得上的不重下，接不上的老实从头来；拼出来的东西 SHA-256 不对，绝不交出去。
 * 对方是假的，写文件、开几条连接、停下来等齐都是真的。
 */
class PartDownloadTest {
    private val root = Files.createTempDirectory("parts").toFile()
    private val parts = File(root, "modelparts/v2")
    private val dest = File(root, "work/voice.pth")
    private val file = Random(7).nextBytes(4 * 1024 * 1024 + 3)
    private val spans = PartLedger.plan(file.size.toLong()).map { it.start..it.end }

    private val progress: MutableList<Long> = Collections.synchronizedList(ArrayList())
    private val said = ArrayList<String?>()
    private var cancelAt = Long.MAX_VALUE

    /** 假的钟：等多久都不真等，只记下来。 */
    private val clock = object : PartClock {
        var at = 0L
        override fun now(): Long = at
        override fun wall(): Long = at
        override fun sleep(ms: Long) {
            at += ms
        }
    }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun shaOf(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 给到第 [until] 个字节（不含）就抛出 [fall]；没有 [fall] 就是好好地结束。 */
    private class Body(private val data: ByteArray, from: Long, private val until: Long, private val fall: IOException?, private val step: (Long) -> Unit) : InputStream() {
        private var at = from.toInt()
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            step(at.toLong())
            if (at >= until) return if (fall != null) throw fall else -1
            val count = minOf(len, 50_000, until.toInt() - at)
            data.copyInto(b, off, at, at + count)
            at += count
            return count
        }
    }

    /** 老实的对方，几条连接一起来也行。[trick] 返回别的回答就用那个。 */
    private inner class Site(val data: ByteArray = file) {
        var etag: String? = "\"v1\""
        var place = "here"
        var trick: (PartAsk) -> PartReply? = { null }
        var step: (Long) -> Unit = {}

        /** 每次要的是哪一段，整个要的写 null。 */
        val asked: MutableList<String?> = Collections.synchronizedList(ArrayList())
        val marks: MutableList<String?> = Collections.synchronizedList(ArrayList())
        private val open = AtomicInteger()
        val most = AtomicInteger()

        fun answer(ask: PartAsk): PartReply {
            asked += ask.range
            if (ask.range != null) marks += ask.ifRange
            return trick(ask) ?: honest(ask)
        }

        fun honest(
            ask: PartAsk, until: Long = ask.end + 1, fall: IOException? = null, code: Int = if (ask.whole) 200 else 206,
            range: String? = if (ask.whole) null else "bytes ${ask.start}-${ask.end}/${data.size}", mark: String? = etag, encoding: String? = null,
            length: Long = ask.end - ask.start + 1,
        ): PartReply {
            val now = open.incrementAndGet()
            most.accumulateAndGet(now, ::maxOf)
            var here = true
            return PartReply(
                code, range, length, { Body(data, ask.start, until, fall, step) },
                hangUp = {
                    if (here) open.decrementAndGet()
                    here = false
                },
                etag = mark, encoding = encoding, place = place,
            )
        }

        /** 除了探路的那 1 个字节，一共要了多少。 */
        fun wanted(): Long = synchronized(asked) { asked.toList() }.filter { it != PROBE }.sumOf { range ->
            if (range == null) data.size.toLong() else range.removePrefix("bytes=").split('-').let { (a, b) -> b.toLong() - a.toLong() + 1 }
        }

        fun forget() {
            asked.clear()
            marks.clear()
            most.set(0)
        }
    }

    private fun refusal(code: Int, retryAfter: String? = null) = PartReply(code, null, 0L, { ByteArray(0).inputStream() }, retryAfter = retryAfter)

    private fun download(data: ByteArray = file, inspect: (ByteArray) -> Unit = {}, folder: File = parts, clock: PartClock = this.clock) = PartDownload(
        folder, data.size.toLong(), shaOf(data).uppercase(),
        checkActive = { if ((progress.lastOrNull() ?: 0L) >= cancelAt) throw CancellationException("取消") },
        inspect = inspect, say = { said += it }, clock = clock,
        onProgress = { done, total ->
            assertEquals(data.size.toLong(), total)
            progress += done
        },
    )

    private fun PartDownload.from(site: Site) = fetch(dest) { site.answer(it) }
    private fun failure(run: () -> Unit): Throwable = runCatching(run).exceptionOrNull() ?: throw AssertionError("本该失败")
    private fun left(data: ByteArray = file): PartLedger? = File(parts, "${shaOf(data)}.meta").takeIf { it.isFile }?.let { PartLedger.read(it.readText(), shaOf(data), data.size.toLong(), File(parts, "${shaOf(data)}.part").length()) }

    private fun arrived(data: ByteArray = file) {
        assertArrayEquals("和一条连接从头下的一模一样", data, dest.readBytes())
        assertEquals("交出去了就什么都不留", emptyList<String>(), parts.list().orEmpty().filter { it.startsWith(shaOf(data)) })
        assertEquals(data.size.toLong(), progress.last())
        assertTrue("没核对完之前不说下完了", progress.dropLast(1).all { it * 100 / data.size <= 99 && it < data.size })
    }

    /** 每一段收到 [bytes] 就卡住，直到这边断开；[free] 那一段不卡。 */
    private fun Site.stall(bytes: Long, free: Int = -1) {
        val gate = CountDownLatch(1)
        trick = { ask -> ask.cord.hold { gate.countDown() }; null }
        step = { at -> if (spans.withIndex().any { (i, span) -> i != free && at in span.first + bytes..span.last }) gate.await(10, TimeUnit.SECONDS) }
    }

    /** 四段各下到一半取消，留下半截。返回已经有了多少。 */
    private fun leaveHalf(): Long {
        cancelAt = 2_000_000L
        assertTrue(failure { download().from(Site().apply { stall(600_000L) }) } is CancellationException)
        cancelAt = Long.MAX_VALUE
        progress.clear()
        said.clear()
        return checkNotNull(left()).done.also { assertTrue("$it", it in 2_000_000L..<file.size) }
    }

    // ---- 分段 ----

    @Test fun aBigFileComesInFourPartsAtOnce() {
        val site = Site()
        val together = CountDownLatch(4)
        site.trick = { ask -> if (ask.range != PROBE) together.countDown(); null }
        // 每一段都等到四条连接齐了才往下走：一条一条来的话，这里会等到超时。
        var alone = false
        site.step = { at -> if (at !in spans.map { it.first } && at > 4 && !together.await(10, TimeUnit.SECONDS)) alone = true }
        download().from(site)
        arrived()
        assertFalse("四条是一起走的", alone)
        assertEquals("先只要 1 个字节探路", PROBE, site.asked.first())
        assertEquals(spans.map { "bytes=${it.first}-${it.last}" }.toSet(), site.asked.drop(1).toSet())
        assertEquals(5, site.asked.size)
        assertEquals("每一段都带着文件的记号去要", listOf(null, "\"v1\"", "\"v1\"", "\"v1\"", "\"v1\""), site.marks)
        assertEquals(4, site.most.get())
        assertEquals("进度只往前走", progress.sorted(), progress.toList())
        assertEquals("没什么特别的，就不说话", emptyList<String?>(), said)
    }

    @Test fun everySizeArrivesWhole() {
        for (size in listOf(1, 3, 4, 4 * 1024 * 1024 - 1, 4 * 1024 * 1024, file.size)) {
            val data = file.copyOf(size)
            val site = Site(data)
            progress.clear()
            download(data).from(site)
            arrived(data)
            val big = size >= 4 * 1024 * 1024
            assertEquals("$size：小文件一次要完，不探路", if (big) 5 else 1, site.asked.size)
            assertTrue(site.most.get() <= if (big) 4 else 1)
            dest.delete()
        }
    }

    /** 后面的先到、前面的后到，拼出来还是一样。 */
    @Test fun thePartsMayFinishInAnyOrder() {
        val site = Site()
        val last = CountDownLatch(1)
        site.step = { at ->
            if (at in spans[0] && at > 4) last.await(10, TimeUnit.SECONDS)
            if (at == spans[3].last + 1) last.countDown()
        }
        download().from(site)
        arrived()
    }

    /** 不是 RVC 的模型看开头就知道：开头没看过，别的几段都不动。 */
    @Test fun theHeadIsLookedAtBeforeTheOthersStart() {
        val site = Site()
        val heads = ArrayList<ByteArray>()
        download(inspect = {
            assertEquals("看的时候只开了开头这一条", 2, site.asked.size)
            heads += it
        }).from(site)
        arrived()
        assertArrayEquals(file.copyOf(PthHead.BYTES), heads.single())

        dest.delete()
        site.forget()
        val refused = download(inspect = { error(PthImportErrors.ERR_ENCRYPTED) })
        assertEquals(PthImportErrors.ERR_ENCRYPTED, failure { refused.from(site) }.message)
        assertEquals(listOf(PROBE, "bytes=0-${spans[0].last}"), site.asked)
        assertTrue("换个地址再问也一样", refused.settled)
        assertEquals("用不了的不留", emptyList<String>(), parts.list().orEmpty().toList())
    }

    // ---- 停下来，再接着 ----

    @Test fun cancellingKeepsWhatArrivedAndOnlyTheRestIsAskedAgain() {
        val had = leaveHalf()
        val site = Site()
        val heads = ArrayList<ByteArray>()
        download(inspect = { heads += it }).from(site)
        arrived()
        assertEquals("要的正好是缺的", file.size - had, site.wanted())
        assertEquals("接着下之前，把开头再看一眼", 1, heads.size)
        assertTrue("进度从留下的地方起", progress.first() >= had * 99 / 100)
        assertEquals(emptyList<String?>(), said)
    }

    /** 应用被杀掉：没有机会收尾，靠平时记的账。账后面多写的那点重新要，账上有的一个字节都不重下。 */
    @Test fun beingKilledMidwayLosesOnlyTheUnrecordedTail() {
        val saved = File(root, "killed/v2")
        val site = Site().apply { stall(300_000L, free = 1) }
        val name = shaOf(file)
        val victim = PartDownload(
            parts, file.size.toLong(), name, checkActive = {
                if (!saved.exists() && File(parts, "$name.meta").exists()) {
                    // 账先抄，内容后抄：和真的断电一样，内容只会比账多。
                    val meta = File(parts, "$name.meta").readText()
                    saved.mkdirs()
                    File(parts, "$name.part").copyTo(File(saved, "$name.part"))
                    File(saved, "$name.meta").writeText(meta)
                    throw CancellationException("杀掉")
                }
            },
            clock = clock, onProgress = { _, _ -> },
        )
        failure { victim.from(site) }
        val kept = checkNotNull(PartLedger.read(File(saved, "$name.meta").readText(), name, file.size.toLong(), File(saved, "$name.part").length())).done
        assertTrue("至少有一段是完整的：$kept", kept in spans[1].last - spans[1].first + 1..<file.size)
        val again = Site()
        download(folder = saved).from(again)
        assertArrayEquals(file, dest.readBytes())
        assertEquals(file.size - kept, again.wanted())
    }

    /** 几段一起写，文件一下子就有那么长，中间全是空的：没有账就不能信它。 */
    @Test fun aFileThatOnlyLooksFullIsNotTrusted() {
        parts.mkdirs()
        val part = File(parts, "${shaOf(file)}.part")
        part.writeBytes(ByteArray(file.size).also { file.copyInto(it, 3_000_000, 3_000_000) })
        val site = Site()
        download().from(site)
        arrived()
        assertEquals(file.size.toLong(), site.wanted())

        dest.delete()
        progress.clear()
        part.writeBytes(file)
        site.forget()
        download().from(site)
        arrived()
        assertEquals("真的下满了的，不用再问", emptyList<String?>(), site.asked)
    }

    @Test fun halvesFromTheOldVersionStartOver() {
        val old = File(parts.parentFile, "${shaOf(file)}.part")
        parts.mkdirs()
        old.writeBytes(file.copyOf(1_000_000))
        val site = Site()
        download().from(site)
        arrived()
        assertEquals(file.size.toLong(), site.wanted())
        assertEquals("说清楚为什么从头", listOf<String?>(PartDownload.RESTART), said)
        assertFalse(old.exists())

        dest.delete()
        progress.clear()
        old.writeBytes(file)
        site.forget()
        download().from(site)
        arrived()
        assertEquals("已经下满的还能用", emptyList<String?>(), site.asked)
        assertFalse(old.exists())
    }

    @Test fun aSmallFileResumesOnOneLineOnlyWithAStrongMark() {
        val small = file.copyOf(3_000_000)
        for (mark in listOf("\"v1\"", "W/\"v1\"", null)) {
            val site = Site(small).apply { etag = mark }
            var cut = true
            site.trick = { ask -> if (cut) site.honest(ask, until = 1_000_000L, fall = IOException("unexpected end of stream")).also { cut = false } else null }
            progress.clear()
            download(small).from(site)
            arrived(small)
            assertEquals("$mark", if (mark == "\"v1\"") listOf(null, PROBE, "bytes=1000000-2999999") else listOf(null, null), site.asked)
            assertEquals(1, site.most.get())
            dest.delete()
        }
    }

    // ---- 断线 ----

    /** 四条里断了一条：别的照走，断的那段从断的地方接。 */
    @Test fun oneBrokenLineDoesNotDisturbTheOthers() {
        val site = Site()
        val from = spans[2].first
        var cut = true
        site.trick = { ask -> if (cut && ask.start == from) site.honest(ask, until = from + 100_000, fall = SocketException("Connection reset")).also { cut = false } else null }
        download().from(site)
        arrived()
        assertEquals("bytes=${from + 100_000}-${spans[2].last}", site.asked.single { it.orEmpty().startsWith("bytes=${from + 100_000}-") })
        assertEquals(6, site.asked.size)
        assertEquals("用户不用知道", emptyList<String?>(), said)
        assertEquals("也不用等", 0L, clock.at)
    }

    @Test fun twoBreaksInAShortTimeMeanOneLineAtATime() {
        val site = Site()
        var cuts = 2
        site.trick = { ask ->
            synchronized(site) {
                if (cuts > 0 && ask.start >= spans[1].first) {
                    cuts--
                    site.honest(ask, until = ask.start + 60_000, fall = SocketTimeoutException("Read timed out"))
                } else {
                    // 说过之后才数：从那时起一条一条来。
                    if (PartDownload.ONE_BY_ONE in said) site.most.set(0)
                    null
                }
            }
        }
        download().from(site)
        arrived()
        assertEquals(listOf<String?>(PartDownload.ONE_BY_ONE), said)
        assertEquals(1, site.most.get())
        assertTrue("歇一会儿再来", clock.at >= PartDownload.FIRST_WAIT_MS)
    }

    @Test fun aLineThatKeepsDroppingIsNotRetriedForever() {
        val site = Site()
        site.trick = { ask -> if (ask.range == PROBE) null else site.honest(ask, until = minOf(ask.end, ask.start + 60_000), fall = IOException("unexpected end of stream")) }
        val download = download()
        assertEquals(PartDownload.DROPPED, PlainWords.why(failure { download.from(site) }))
        assertEquals("2、4、8 秒，中间下得再多也不重新算", 14_000L, clock.at)
        assertFalse("别的地址也许行", download.settled)
        assertTrue("收到的都还在", checkNotNull(left()).done >= 4 * 60_000L)
        assertFalse(dest.exists())
    }

    @Test fun noNetworkStopsAtOnce() {
        val had = leaveHalf()
        val site = Site().apply { trick = { throw UnknownHostException("modelscope.cn") } }
        assertEquals(PartDownload.DROPPED, PlainWords.why(failure { download().from(site) }))
        assertEquals("不白等", 0L, clock.at)
        assertEquals(1, site.asked.size)
        assertEquals(had, checkNotNull(left()).done)
        parts.deleteRecursively()
        assertEquals("一个字节都没有，不能说留着", "连不上下载地址，请检查网络后再试", PlainWords.why(failure { download().from(site) }))
    }

    @Test fun aFullPhoneIsNotTheNetworksFault() {
        val site = Site()
        site.trick = { ask -> if (ask.range == PROBE) null else site.honest(ask, until = ask.start + 60_000, fall = IOException("write failed: ENOSPC (No space left on device)")) }
        val download = download()
        assertEquals(PthImportErrors.ERR_NO_DISK, PlainWords.why(failure { download.from(site) }))
        assertTrue("换个地址也一样存不下", download.settled)
        assertTrue("已经收到的还在", checkNotNull(left()).done >= 60_000L)
    }

    // ---- 对方不给、嫌太勤 ----

    @Test fun beingToldToWaitIsObeyedThenOneLineCarriesOn() {
        val had = leaveHalf()
        val site = Site()
        var busy = true
        site.trick = { ask -> if (busy && ask.range != PROBE) refusal(429, "3").also { busy = false } else null }
        download().from(site)
        arrived()
        assertEquals("倒数给人看", listOf("3 秒", "2 秒", "1 秒").map { "对方说问得太勤，$it" + "后接着下" } + null, said)
        assertEquals(3_000L, clock.at)
        val after = synchronized(site.asked) { site.asked.toList() }.let { it.drop(it.lastIndexOf(PROBE) + 1) }
        assertEquals("往后按顺序一条一条来", after.sortedBy { it.orEmpty().removePrefix("bytes=").substringBefore('-').toLong() }, after)
        assertTrue(site.wanted() >= file.size - had)
    }

    @Test fun refusalsAreCountedOnceForTheWholeFile() {
        for ((code, words) in mapOf(429 to "对方说问得太勤，过一会儿再试", 503 to "对方平台暂时出了问题，不是你的网络，过一会儿再试")) {
            leaveHalf()
            clock.at = 0L
            val site = Site().apply { trick = { refusal(code) } }
            val download = download()
            assertEquals(words, PlainWords.why(failure { download.from(site) }))
            assertEquals("没说等多久，就 2、4、8 秒", 14_000L, clock.at)
            assertEquals(4, site.asked.size)
            assertEquals("嫌太勤的，不换个地址绕开它", code == 429, download.settled)
            assertTrue(checkNotNull(left()).done > 0)
        }
    }

    @Test fun aLongWaitIsLeftToTheUser() {
        leaveHalf()
        val site = Site().apply { trick = { refusal(503, "150") } }
        val download = download()
        assertEquals("对方说问得太勤，要等 3 分钟，到时再点一次", PlainWords.why(failure { download.from(site) }))
        assertEquals("不在这里干等", 0L, clock.at)
        assertTrue(download.settled)
        assertTrue(checkNotNull(left()).done > 0)
    }

    @Test fun aClearNoIsFinal() {
        for ((code, words) in mapOf(404 to "这个地址上没有文件，可能已经下架", 403 to "对方平台没有给，可能要先登录，也可能已经下架")) {
            val site = Site().apply { trick = { refusal(code) } }
            val download = download()
            assertEquals(words, PlainWords.why(failure { download.from(site) }))
            assertEquals(1, site.asked.size)
            assertTrue(download.settled)
        }
    }

    // ---- 对方给错了 ----

    /** 给的不是要的那一段：几段都停下，已经收到的也不要了，一条连接从头整个下。 */
    @Test fun aPieceThatDoesNotFitIsNeverGluedOn() {
        val site = Site()
        val total = file.size
        val wrong = mapOf<String, (PartAsk) -> PartReply>(
            "整个给了过来" to { site.honest(it, code = 200, range = null) },
            "从别处开始" to { site.honest(it, range = "bytes ${it.start - 1}-${it.end}/$total") },
            "没给到头" to { site.honest(it, range = "bytes ${it.start}-${it.end - 1}/$total") },
            "总长对不上" to { site.honest(it, range = "bytes ${it.start}-${it.end}/${total + 1}") },
            "没说是哪一段" to { site.honest(it, range = null) },
            "说没有这一段" to { site.honest(it, code = 416, range = "bytes */$total") },
            "记号变了" to { site.honest(it, mark = "\"v2\"") },
            "记号靠不住" to { site.honest(it, mark = "W/\"v1\"") },
            "没有记号" to { site.honest(it, mark = null) },
            "压过了" to { site.honest(it, encoding = "gzip") },
            "长度不对" to { site.honest(it, length = 5L) },
        )
        for ((why, reply) in wrong) {
            site.forget()
            said.clear()
            site.trick = { ask -> if (ask.range != PROBE && ask.start == spans[1].first) reply(ask) else null }
            download().from(site)
            arrived()
            assertEquals("$why：最后整个要一次", 1, site.asked.count { it == null })
            assertEquals(null, site.asked.last())
            assertEquals(listOf<String?>(PartDownload.RESTART), said)
            dest.delete()
            progress.clear()
        }
    }

    @Test fun aSiteThatCannotSplitIsAskedForTheWholeFile() {
        val whole = Site()
        for ((why, reply) in mapOf<String, (PartAsk) -> PartReply>(
            "不认分段" to { whole.honest(it, code = 200, range = null, length = file.size.toLong()) },
            "没有记号" to { whole.honest(it, mark = null) },
            "记号靠不住" to { whole.honest(it, mark = "W/\"v1\"") },
            "不说总长" to { whole.honest(it, range = "bytes 0-0/*") },
            "多给了" to { whole.honest(it, until = 2L) },
        )) {
            whole.forget()
            progress.clear()
            whole.trick = { ask -> if (ask.range == PROBE) reply(ask) else null }
            download().from(whole)
            arrived()
            assertEquals(why, listOf(PROBE, null), whole.asked)
            dest.delete()
        }
    }

    @Test fun aNewVersionOnTheSiteIsNotJoinedToTheOldHalf() {
        for (change in listOf<Site.() -> Unit>({ etag = "\"v2\"" }, { place = "elsewhere" })) {
            leaveHalf()
            val site = Site().apply(change)
            download().from(site)
            arrived()
            assertEquals("旧的那一半不要了", file.size.toLong(), site.wanted())
            assertEquals(listOf<String?>(PartDownload.RESTART), said)
            dest.delete()
            progress.clear()
        }
    }

    @Test fun aFileOfAnotherSizeAsksTheUserToLookAgain() {
        val had = leaveHalf()
        val site = Site()
        site.trick = { ask -> site.honest(ask, range = "bytes 0-0/${file.size + 9}") }
        assertEquals(PartDownload.CHANGED, PlainWords.why(failure { download().from(site) }))
        assertEquals(had, checkNotNull(left()).done)
    }

    /** 酒店、地铁的网要先登录，会拿一张网页冒充文件。 */
    @Test fun aLoginPageDoesNotWipeWhatIsAlreadyHere() {
        val had = leaveHalf()
        val site = Site()
        val page = "<html>请先登录</html>".toByteArray()
        site.trick = { PartReply(200, null, page.size.toLong(), { page.inputStream() }) }
        assertEquals(PartDownload.WRONG_SIZE, PlainWords.why(failure { download().from(site) }))
        assertEquals("已经下好的没动", had, checkNotNull(left()).done)
        site.trick = { null }
        download().from(site)
        arrived()
    }

    @Test fun moreOrFewerBytesThanTheFileIsRefused() {
        val small = file.copyOf(700_000)
        for (sent in listOf(720_000, 650_000)) {
            val site = Site(file)
            site.trick = { ask -> site.honest(ask, until = sent.toLong(), length = -1L) }
            val download = download(small)
            assertEquals(PartDownload.WRONG_SIZE, PlainWords.why(failure { download.from(site) }))
            assertEquals("那是另一个文件，别一遍遍要", 1, site.asked.size)
            assertTrue(download.settled)
            assertEquals(emptyList<String>(), parts.list().orEmpty().toList())
        }
    }

    /** 最后一个字节被改过：不交出去，手机里原来的那个文件一直都在。 */
    @Test fun aTamperedByteIsCaughtAndTheOldFileStays() {
        dest.parentFile?.mkdirs()
        dest.writeText("原来的")
        val bad = file.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        val download = download()
        assertEquals("文件不完整或已损坏，请重新获取", PlainWords.why(failure { download.from(Site(bad)) }))
        assertTrue(download.settled)
        assertEquals("原来的", dest.readText())
        assertEquals("坏的不留着，下次从头来", emptyList<String>(), parts.list().orEmpty().toList())
        assertEquals("旁边也没有半成品", listOf(dest.name), dest.parentFile?.list().orEmpty().toList())
        download().from(Site())
        arrived()
        val site = Site()
        download().from(site)
        assertEquals("已经在那里、核对也对得上，就不用再下", emptyList<String?>(), site.asked)
    }

    // ---- 换镜像、留几个、同时来 ----

    @Test fun theMirrorCarriesOnOnlyWithTheSameFile() {
        val hosts = MirrorHosts(listOf("home", "mirror"))
        for (same in listOf(true, false)) {
            val had = leaveHalf()
            hosts.answered("home")
            val home = Site().apply { trick = { throw SocketException("Connection reset") } }
            val mirror = Site().apply { if (!same) place = "mirror's own copy" }
            val download = download()
            hosts.ask({ !download.settled }) { host -> download.from(if (host == "home") home else mirror) }
            arrived()
            assertEquals(if (same) file.size - had else file.size.toLong(), mirror.wanted())
            dest.delete()
            progress.clear()
        }
        hosts.answered("home")
        val mirror = Site()
        val refused = download(inspect = { error(PthImportErrors.ERR_GPT_SOVITS) })
        failure { hosts.ask({ !refused.settled }) { host -> refused.from(if (host == "home") Site() else mirror) } }
        assertEquals("文件本身不对，不去镜像再下一遍", emptyList<String?>(), mirror.asked)
    }

    @Test fun onlyAFewLeftoversStay() {
        parts.mkdirs()
        val now = System.currentTimeMillis()
        val ages = mapOf("a" to 1_000L, "b" to 2_000L, "c" to 3_000L, "d" to PartDownload.KEEP_MS + 60_000)
        for ((name, age) in ages) for (kind in listOf("part", "meta")) File(parts, "$name.$kind").apply { writeText(name) }.setLastModified(now - age)
        download().from(Site())
        assertEquals("最近的两个留着，半截和账本一起留、一起走", setOf("a.part", "a.meta", "b.part", "b.meta"), parts.list().orEmpty().toSet())
        for (kind in listOf("part", "meta")) File(parts, "a.$kind").setLastModified(now - PartDownload.KEEP_MS - 60_000)
        dest.delete()
        download().from(Site())
        assertEquals("放太久的也不留", setOf("b.part", "b.meta"), parts.list().orEmpty().toSet())
    }

    /** 刚点了取消又马上重下：前一次还没收拾完，两边不能写同一个文件。 */
    @Test fun aSecondTryWaitsForTheFirstToLetGo() {
        val stuck = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = Site()
        first.step = { at -> if (at in 100_000L..<spans[0].last) { stuck.countDown(); release.await(10, TimeUnit.SECONDS) } }
        val name = shaOf(file)
        val one = thread {
            runCatching {
                PartDownload(parts, file.size.toLong(), name, { if (stuck.count == 0L) throw CancellationException("取消") }, clock = PartClock.Real, onProgress = { _, _ -> })
                    .fetch(dest) { first.answer(it) }
            }
        }
        assertTrue(stuck.await(10, TimeUnit.SECONDS))
        val site = Site()
        val two = thread { download(clock = PartClock.Real).from(site) }
        Thread.sleep(300)
        assertTrue("前一次还有一条没停下来，这一次不动", site.asked.isEmpty())
        release.countDown()
        one.join(10_000)
        two.join(10_000)
        arrived()
        assertTrue("接着前一次留下的", site.wanted() < file.size)
    }

    /** 取消时正卡在等对方回话：绳子一拉就断开，不用等满超时。 */
    @Test fun cancellingHangsUpAtOnce() {
        val waiting = CountDownLatch(1)
        val cut = CountDownLatch(1)
        val began = System.nanoTime()
        val stopped = failure {
            PartDownload(parts, file.size.toLong(), shaOf(file), { if (waiting.count == 0L) throw CancellationException("取消") }, clock = clock, onProgress = { _, _ -> })
                .fetch(dest) { ask ->
                    ask.cord.hold { cut.countDown() }
                    waiting.countDown()
                    cut.await(20, TimeUnit.SECONDS)
                    throw SocketException("Socket closed")
                }
        }
        assertTrue("说的是取消，不是断线", stopped is CancellationException)
        assertTrue((System.nanoTime() - began) / 1_000_000L < 10_000L)
    }

    private companion object {
        const val PROBE = "bytes=0-0"
    }
}
