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
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 断了接着下：接得上的一个字节都不重下，接不上的老实从头来；拼出来的东西 SHA-256 不对，绝不交出去。 */
class PartDownloadTest {
    private val root = Files.createTempDirectory("parts").toFile()
    private val parts = File(root, "parts")
    private val dest = File(root, "work/voice.pth")
    private val file = Random(7).nextBytes(1_500_000)
    private val sha = MessageDigest.getInstance("SHA-256").digest(file).joinToString("") { "%02x".format(it) }
    private val part = File(parts, "$sha.part")

    /** 每次是从第几个字节要起的。 */
    private val asked = ArrayList<Long>()
    private val progress = ArrayList<Long>()
    private var cancelAt = Long.MAX_VALUE

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    /** 给完 [bytes] 就断线；[cut] 为 false 是好好地结束。 */
    private fun stream(bytes: ByteArray, cut: Boolean): InputStream = object : InputStream() {
        private var at = 0
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at == bytes.size) return if (cut) throw IOException("unexpected end of stream") else -1
            val count = minOf(len, 10_000, bytes.size - at)
            bytes.copyInto(b, off, at, at + count)
            at += count
            return count
        }
    }

    /** 老实的服务器：要哪段给哪段。最多给到第 [until] 个字节就断。 */
    private fun honest(from: Long, until: Int = file.size): PartReply {
        val body = stream(file.copyOfRange(from.toInt(), until), cut = until < file.size)
        return if (from == 0L) PartReply(200, null, file.size.toLong(), { body })
        else PartReply(206, "bytes $from-${file.size - 1}/${file.size}", file.size - from, { body })
    }

    private fun page(code: Int, bytes: ByteArray = ByteArray(0), range: String? = null, length: Long = bytes.size.toLong()) = PartReply(code, range, length, { stream(bytes, cut = false) })

    private fun download(inspect: (ByteArray) -> Unit = {}, size: Long = file.size.toLong()) = PartDownload(
        parts, size, sha.uppercase(), checkActive = { if ((progress.lastOrNull() ?: 0L) >= cancelAt) throw CancellationException("取消") }, inspect = inspect,
        onProgress = { done, total -> assertEquals(size, total); progress += done },
    )

    private fun PartDownload.from(open: (Long) -> PartReply) = fetch(dest) { from -> asked += from; open(from) }
    private fun failure(run: () -> Unit): Throwable = runCatching(run).exceptionOrNull() ?: throw AssertionError("本该失败")

    private fun arrived() {
        assertArrayEquals(file, dest.readBytes())
        assertFalse("交出去了就不留半截", part.exists())
        assertEquals(file.size.toLong(), progress.last())
    }

    /** 先下到第 [bytes] 个字节断掉，留下半截。 */
    private fun leaveHalf(bytes: Int = 100_000) {
        failure { download().from { honest(it, bytes) } }
        assertEquals(bytes.toLong(), part.length())
        asked.clear()
        progress.clear()
    }

    @Test fun anUnbrokenDownloadAsksOnce() {
        download().from { honest(it) }
        arrived()
        assertEquals(listOf(0L), asked)
        assertEquals("进度只往前走", progress.sorted(), progress)
    }

    @Test fun aDropWithProgressCarriesOnByItself() {
        var cuts = listOf(600_000, 1_100_000)
        download().from { from -> honest(from, cuts.firstOrNull() ?: file.size).also { cuts = cuts.drop(1) } }
        arrived()
        assertEquals("从断的地方接，不重下", listOf(0L, 600_000L, 1_100_000L), asked)
        assertEquals(progress.sorted(), progress)
    }

    @Test fun aDeadLineStopsAndKeepsWhatArrived() {
        val said = failure { download().from { from -> if (from == 0L) honest(0, 100_000) else throw IOException("Unable to resolve host") } }
        assertEquals(PartDownload.DROPPED, PlainWords.why(said))
        assertEquals(100_000L, part.length())
        assertFalse(dest.exists())
        asked.clear()
        download().from { honest(it) }
        arrived()
        assertEquals("下一次点，从留下的地方接", listOf(100_000L), asked)
    }

    @Test fun nothingArrivedMeansThePlainNetworkMessage() {
        val said = failure { download().from { throw IOException("Unable to resolve host modelscope.cn") } }
        assertEquals("一个字节都没有，不能说留着", "连不上下载地址，请检查网络后再试", PlainWords.why(said))
        leaveHalf()
        val full = failure { download().from { throw IOException("write failed: ENOSPC (No space left on device)") } }
        assertEquals("手机存满了，再点一次也没用", PthImportErrors.ERR_NO_DISK, PlainWords.why(full))
    }

    @Test fun aLineThatKeepsDroppingIsNotRetriedForever() {
        val step = PartDownload.WORTH.toInt()
        failure { download().from { from -> honest(from, (from.toInt() + step).coerceAtMost(file.size - 1)) } }
        assertEquals(PartDownload.RETRIES + 1, asked.size)
        assertEquals("收到的都还在", (PartDownload.RETRIES + 1L) * step, part.length())
    }

    @Test fun cancellingKeepsTheHalfForNextTime() {
        cancelAt = 400_000
        assertTrue(failure { download().from { honest(it) } } is CancellationException)
        val kept = part.length()
        assertTrue("$kept", kept in 400_000L..<file.size)
        cancelAt = Long.MAX_VALUE
        asked.clear()
        download().from { honest(it) }
        arrived()
        assertEquals(listOf(kept), asked)
    }

    /** 不支持从中间给的服务器，回 200 和整个文件：不能接在半截后面。 */
    @Test fun aWholeFileInAnswerToAHalfReplacesIt() {
        leaveHalf()
        download().from { honest(0) }
        arrived()
        assertEquals(listOf(100_000L), asked)
    }

    @Test fun aPieceThatDoesNotFitIsNeverGluedOn() {
        val rest = file.copyOfRange(100_000, file.size)
        val wrong = mapOf(
            "从别处开始" to page(206, rest, "bytes 90000-${file.size - 1}/${file.size}"),
            "总长对不上" to page(206, rest, "bytes 100000-${file.size - 1}/${file.size + 1}"),
            "没说总长" to page(206, rest, "bytes 100000-${file.size - 1}/*"),
            "没说是哪一段" to page(206, rest, null),
            "说没有这一段" to page(416, range = "bytes */${file.size}"),
        )
        for ((why, reply) in wrong) {
            leaveHalf()
            download().from { from -> if (from > 0) reply else honest(0) }
            assertEquals("$why：整个重新要一次", listOf(100_000L, 0L), asked)
            arrived()
            dest.delete()
        }
    }

    /** 只肯一小段一小段给的，接着要后面的。 */
    @Test fun aShortPieceIsFollowedByTheNext() {
        leaveHalf()
        download().from { from ->
            val end = minOf(from.toInt() + 700_000, file.size)
            page(206, file.copyOfRange(from.toInt(), end), "bytes $from-${end - 1}/${file.size}")
        }
        arrived()
        assertEquals(listOf(100_000L, 800_000L), asked)
    }

    /** 酒店、地铁的网要先登录，会拿一张网页冒充文件。 */
    @Test fun aLoginPageDoesNotWipeWhatIsAlreadyHere() {
        leaveHalf()
        assertEquals(PartDownload.WRONG_SIZE, PlainWords.why(failure { download().from { page(200, "<html>请先登录</html>".toByteArray()) } }))
        assertEquals("已经下好的没动", 100_000L, part.length())
        download().from { honest(it) }
        arrived()
    }

    @Test fun aRefusalFromTheSiteKeepsTheHalfAndSaysWhoseFault() {
        leaveHalf()
        for ((code, words) in mapOf(503 to "对方平台暂时出了问题，不是你的网络，过一会儿再试", 429 to "对方说问得太勤，过一会儿再试", 404 to "这个地址上没有文件，可能已经下架")) {
            assertEquals(words, PlainWords.why(failure { download().from { page(code) } }))
            assertEquals("$code", 100_000L, part.length())
        }
    }

    @Test fun aSpoiledHalfIsCaughtAndThrownAway() {
        leaveHalf()
        part.writeBytes(part.readBytes().also { it[50_000] = (it[50_000] + 1).toByte() })
        val download = download()
        assertEquals("文件不完整或已损坏，请重新获取", PlainWords.why(failure { download.from { honest(it) } }))
        assertTrue("换个地址再问也一样", download.settled)
        assertFalse("坏的不留着，下次从头来", part.exists())
        assertFalse(dest.exists())
    }

    @Test fun aHalfThatIsAlreadyWholeNeedsNoNetwork() {
        parts.mkdirs()
        part.writeBytes(file)
        download().from { throw AssertionError("不用再问") }
        arrived()
        part.writeBytes(file + ByteArray(1))
        asked.clear()
        download().from { honest(it) }
        assertEquals("比说好的还长，接不上了", listOf(0L), asked)
        arrived()
    }

    @Test fun moreBytesThanPromisedIsRefused() {
        val download = download()
        failure { download.from { page(200, file + ByteArray(20_000), length = -1) } }
        assertTrue(download.settled)
        assertFalse(part.exists() || dest.exists())
    }

    @Test fun fewerBytesThanPromisedIsRefused() {
        failure { download().from { page(200, file.copyOf(700_000), length = -1) } }
        assertEquals("对方说给完了，那就是另一个文件，别一遍遍要", listOf(0L), asked)
        assertFalse(part.exists() || dest.exists())
    }

    /** 不是 RVC 的模型看开头就知道，不等几十 MB 下完。 */
    @Test fun theHeadIsLookedAtBeforeTheRestArrives() {
        val heads = ArrayList<ByteArray>()
        download({ heads += it }).from { from -> if (from == 0L) honest(0, 300_000) else honest(from) }
        assertArrayEquals(file.copyOf(PthHead.BYTES), heads.single())
        dest.delete()
        progress.clear()
        val download = download({ error(PthImportErrors.ERR_ENCRYPTED) })
        assertEquals(PthImportErrors.ERR_ENCRYPTED, failure { download.from { honest(it) } }.message)
        assertTrue("头一口就停了", progress.isEmpty())
        assertTrue(download.settled)
        assertFalse(part.exists())
    }

    /** HuggingFace 官网断在半路，镜像接着给：两边是同一个文件。 */
    @Test fun theMirrorCarriesOnWhereTheHomeSiteStopped() {
        val hosts = MirrorHosts(listOf("home", "mirror"))
        val seen = ArrayList<Pair<String, Long>>()
        fun run(download: PartDownload, home: (Long) -> PartReply) = hosts.ask({ !download.settled }) { host ->
            download.fetch(dest) { from -> seen += host to from; if (host == "home") home(from) else honest(from) }
        }
        run(download()) { from -> if (from == 0L) honest(0, 100_000) else throw IOException("Connection reset") }
        arrived()
        assertEquals(listOf("home" to 0L, "mirror" to 100_000L), seen)
        seen.clear()
        hosts.answered("home")
        failure { run(download({ error(PthImportErrors.ERR_GPT_SOVITS) })) { honest(it) } }
        assertEquals("文件本身不对，不去镜像再下一遍", listOf("home" to 0L), seen)
    }

    @Test fun onlyAFewLeftoversStay() {
        parts.mkdirs()
        val now = System.currentTimeMillis()
        val ages = mapOf("a" to 1_000L, "b" to 2_000L, "c" to 3_000L, "d" to PartDownload.KEEP_MS + 60_000)
        for ((name, age) in ages) File(parts, "$name.part").apply { writeText(name) }.setLastModified(now - age)
        download().from { honest(it) }
        assertEquals("最近的两个留着", setOf("a.part", "b.part"), parts.list().orEmpty().toSet())
        File(parts, "a.part").setLastModified(now - PartDownload.KEEP_MS - 60_000)
        dest.delete()
        download().from { honest(it) }
        assertEquals("放太久的也不留", setOf("b.part"), parts.list().orEmpty().toSet())
    }

    /** 刚点了取消又马上重下：前一次还卡在最后一口上，两边不能写同一个文件。 */
    @Test fun aSecondTryWaitsForTheFirstToLetGo() {
        val stuck = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = thread {
            runCatching {
                PartDownload(parts, file.size.toLong(), sha, { if (release.count == 0L) throw CancellationException("取消") }, onProgress = { _, _ -> stuck.countDown(); release.await(5, TimeUnit.SECONDS) })
                    .fetch(dest) { honest(it) }
            }
        }
        assertTrue(stuck.await(5, TimeUnit.SECONDS))
        val second = thread { download().from { honest(it) } }
        Thread.sleep(150)
        assertTrue("前一次没放手，这一次不动", asked.isEmpty())
        release.countDown()
        first.join(5_000)
        second.join(5_000)
        assertEquals("接着前一次留下的", listOf(10_000L), asked)
        arrived()
    }
}
