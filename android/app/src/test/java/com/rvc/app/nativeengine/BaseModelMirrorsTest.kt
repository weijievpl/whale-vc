package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader
import com.rvc.app.SharedDownloader.Source
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 基础模型的多个下载地址：先后、换源、限速和续传，都走真实逻辑，只把网络换成假的。 */
class BaseModelMirrorsTest {
    private val a = Source("a", "https://example.com/a")
    private val b = Source("b", "https://example.com/b")
    private val origin = Source("origin", "https://example.org/x")
    private val plan = BaseModelMirrors.Plan(listOf(a, b), origin)
    private val noProgress: (Long, Long?) -> Unit = { _, _ -> }

    @Test fun losingTheOriginalRepositoryNoLongerStopsAnyModel() {
        for (kind in NativeBaseModels.Kind.entries) {
            val mirrors = kind.mirrors
            assertTrue("$kind 至少两个自己能管的地址", mirrors.own.size >= 2)
            assertEquals("$kind 地址不重复", mirrors.all.size, mirrors.all.map { it.url }.toSet().size)
            assertTrue("$kind 自己的地址都落在同一个发布文件上",
                mirrors.own.all { it.url.endsWith("github.com/weijievpl/whale-vc-models/releases/download/base-v1/${kind.assetName}") })
            assertFalse("$kind 原始地址不混进自己的地址", mirrors.own.any { "Taocrypt" in it.url })
            // 原始地址没了：其余都能下，照样成功。
            val used = BaseModelMirrors.run(mirrors, BaseModelMirrors.order(mirrors, null), { 0L }, noProgress) { s, _ -> s != mirrors.lastResort }
            assertTrue("$kind", used in mirrors.own)
        }
    }

    @Test fun ownAddressesGoFirstAndTheOriginalOnlyBacksThemUp() {
        assertEquals(listOf(b, a, origin), BaseModelMirrors.order(plan, fastestOwn = b))
        assertEquals("自己的一个都探不通，就别让人挨个等超时", listOf(origin, a, b), BaseModelMirrors.order(plan, fastestOwn = null))
        assertEquals("下到一半的接着下", listOf(origin, a, b), BaseModelMirrors.order(plan, fastestOwn = a, resumable = origin))
        assertEquals(listOf(b, a, origin), BaseModelMirrors.order(plan, fastestOwn = a, resumable = b))
    }

    @Test fun aFailedAddressIsSkippedAndTheFirstGoodOneEndsTheSearch() {
        val tried = ArrayList<Source>()
        fun go(good: Set<Source>) = BaseModelMirrors.run(plan, plan.all, { 0L }, noProgress) { s, _ -> tried += s; s in good }
        assertEquals(b, go(setOf(b, origin)))
        assertEquals("成了就不再碰后面的", listOf(a, b), tried)
        tried.clear()
        assertNull(go(emptySet()))
        assertEquals("全试过才算失败", plan.all, tried)
    }

    @Test fun aCrawlingAddressIsDroppedButTheLastOneMayTakeItsTime() {
        var now = 0L
        val finished = ArrayList<Source>()
        // 每秒 10 KB，跑两分钟。
        val used = BaseModelMirrors.run(plan, plan.all, { now }, noProgress) { s, progress ->
            for (i in 0..120) { progress(i * 10_240L, null); now += 1_000 }
            finished += s
            true
        }
        assertEquals("前两个判慢放弃，最后一个下完", origin, used)
        assertEquals(listOf(origin), finished)
        val quick = BaseModelMirrors.run(plan, plan.all, { now }, noProgress) { _, progress ->
            for (i in 0..120) { progress(i * 512_000L, null); now += 1_000 }
            true
        }
        assertEquals("够快就不换", a, quick)
    }

    @Test fun oncePronouncedSlowEveryDownloadThreadStops() {
        var now = 0L
        val gate = BaseModelMirrors.SpeedGate({ now }, minBytesPerSecond = 1_000, windowMs = 1_000)
        fun slow(done: Long) = try { gate.check(done); false } catch (_: BaseModelMirrors.TooSlow) { true }
        assertFalse(slow(0))
        now = 999
        assertFalse("还没满一个时间窗", slow(1))
        now = 1_000
        assertTrue("一秒只来了 10 个字节", slow(10))
        now = 2_000
        assertTrue("别的线程这时报上来再多也得停", slow(1_000_000_000))
    }

    @Test fun theDownloaderPassesTheSlowVerdictThrough() {
        var now = 0L
        val gate = BaseModelMirrors.SpeedGate({ now }, minBytesPerSecond = 1_000_000, windowMs = 1_000)
        val body = ByteArray(1_048_576)
        try {
            SharedDownloader.copyResponseBounded(ByteArrayInputStream(body), ByteArrayOutputStream(), 0L, body.size.toLong()) { now += 200; gate.check(it) }
            fail("64 KB / 200 ms 达不到 1 MB/s，应当放弃")
        } catch (_: BaseModelMirrors.TooSlow) { }
    }

    @Test fun anInterruptedDownloadIsMatchedToItsAddressByTheSavedRecord() {
        val dir = File(System.getProperty("java.io.tmpdir"), "mirrors-${System.nanoTime()}").apply { mkdirs() }
        try {
            val kind = NativeBaseModels.Kind.RMVPE
            val dest = File(dir, kind.targetName)
            val meta = File(dir, dest.name + ".part-source")
            assertNull("没下过", NativeBaseModels.resumable(kind, dest))
            for (source in kind.mirrors.all) {
                meta.writeText(SharedDownloader.resumeBindingKey(source.url, kind.size, kind.sha256))
                assertEquals(source, NativeBaseModels.resumable(kind, dest))
            }
            meta.writeText(SharedDownloader.resumeBindingKey(kind.mirrors.lastResort.url, kind.size, "a".repeat(64)))
            assertNull("文件换了版本就不接", NativeBaseModels.resumable(kind, dest))
        } finally { dir.deleteRecursively() }
    }
}
