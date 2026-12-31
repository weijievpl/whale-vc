/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：一键变声首启加速——验签结果沿用、会话同时开、后台预热、启动分段。 */
class FastStartTest {
    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun <R> inTempDir(block: (File) -> R): R {
        val dir = Files.createTempDirectory("fast-start-").toFile()
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- 验签结果沿用 ----

    private fun stamp(size: Long = 10, modified: Long = 1_000, changed: Long? = 1_000, key: Any? = "inode-1") =
        DigestMemo.Stamp(size, FileTime.fromMillis(modified), changed?.let(FileTime::fromMillis), key)

    @Test fun anUntouchedFileIsHashedOnceAndAnyDifferenceHashesItAgain() {
        var now = stamp()
        var hashed = 0
        val memo = DigestMemo(stampOf = { now }, nowMs = { 60_000L }) { hashed++; "sha-$hashed" }
        val file = File("role/a.onnx")
        assertEquals("sha-1", memo.digest(file))
        assertEquals("没动过：沿用", "sha-1", memo.digest(file))
        assertEquals("sha-2", memo.digest(File("role/b.onnx")))
        val changes = listOf(
            stamp(size = 11), stamp(modified = 2_000), stamp(changed = 2_000), stamp(changed = null), stamp(key = "inode-2"),
        )
        for ((i, changed) in changes.withIndex()) {
            now = changed
            assertEquals("第 $i 种变化要重算", "sha-${3 + i}", memo.digest(file))
            assertEquals("重算后又可以沿用", "sha-${3 + i}", memo.digest(file))
        }
    }

    @Test fun freshlyWrittenShiftingOrUnreadableFilesAreNeverRemembered() {
        fun hashesOf(stamps: Iterator<DigestMemo.Stamp?>, nowMs: Long): Int {
            var hashed = 0
            val memo = DigestMemo(stampOf = { stamps.next() }, nowMs = { nowMs }) { hashed++; "sha" }
            repeat(3) { memo.digest(File("x")) }
            return hashed
        }
        fun repeated(stamp: DigestMemo.Stamp?) = List(6) { stamp }.iterator()
        val steady = stamp(modified = 1_000, changed = 5_000)
        assertEquals("刚写完不到 2 秒", 3, hashesOf(repeated(steady), 5_000 + DigestMemo.SETTLED_MS - 1))
        assertEquals("放稳之后", 1, hashesOf(repeated(steady), 5_000 + DigestMemo.SETTLED_MS))
        assertEquals("手机时间比文件时间还早", 3, hashesOf(repeated(steady), 0))
        assertEquals("边算边在变", 3, hashesOf(List(6) { stamp(size = it.toLong()) }.iterator(), 60_000))
        assertEquals("读不到属性", 3, hashesOf(repeated(null), 60_000))
    }

    @Test fun theSecondCallerWaitsForTheDigestInProgress() {
        val hashed = AtomicInteger()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val memo = DigestMemo(stampOf = { stamp() }, nowMs = { 60_000L }) {
            hashed.incrementAndGet()
            started.countDown()
            finish.await(10, TimeUnit.SECONDS)
            "sha"
        }
        val results = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val warm = Thread { results += memo.digest(File("a")) }.apply { start() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val tap = Thread { results += memo.digest(File("a")) }.apply { start() }
        finish.countDown()
        warm.join(10_000)
        tap.join(10_000)
        assertEquals(listOf("sha", "sha"), results.toList())
        assertEquals("撞上时只算一遍", 1, hashed.get())
    }

    @Test fun rewritingAFileInPlaceIsNoticedEvenWhenItsTimeIsPutBack() = inTempDir { dir ->
        val file = File(dir, "a.bin").apply { writeBytes(ByteArray(64) { 1 }) }
        val modified = 1_700_000_000_000L
        assertTrue(file.setLastModified(modified))
        val before = DigestMemo.readStamp(file)
        assertEquals("没动过就一样", before, DigestMemo.readStamp(file))
        Thread.sleep(50)
        file.writeBytes(ByteArray(64) { 2 })
        assertTrue(file.setLastModified(modified))
        assertNotEquals("同样大小、改回修改时间也看得出来", before, DigestMemo.readStamp(file))
        assertEquals(null, DigestMemo.readStamp(File(dir, "missing")))
    }

    @Test fun aRolePackageTamperedBetweenTwoStartsIsStillRejected() = inTempDir { root ->
        val dir = File(root, "mira").apply { mkdirs() }
        val generator = File(dir, "mira_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val sha = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 2, 3)).joinToString("") { "%02x".format(it) }
        File(dir, "manifest.json").writeText(
            JSONObject().put("model_id", "mira").put("runtime", "stream-qdq").put("sr", 48000).put("rvc_version", 2)
                .put("generator", generator.name)
                .put("files", JSONArray().put(JSONObject().put("name", generator.name).put("sha256", sha))).toString(),
        )
        // 等文件放稳，第一次的结果真的被记住，再看改动能不能被发现。
        Thread.sleep(DigestMemo.SETTLED_MS + 200)
        repeat(2) { assertEquals(sha, StreamQdqRole.open(dir).generatorSha256(generator)) }
        val modified = generator.lastModified()
        generator.writeBytes(byteArrayOf(1, 2, 4))
        generator.setLastModified(modified)
        val refused = assertThrows(StreamQdqRoleException::class.java) { StreamQdqRole.open(dir) }
        assertTrue(refused.message.orEmpty(), refused.message.orEmpty().contains("SHA-256 不符"))
    }

    // ---- 会话同时开 ----

    @Test fun anEarlyOpenRunsOnItsOwnThreadAndHandsOverOwnership() {
        val discarded = AtomicInteger()
        var openedOn = ""
        val early = EarlyOpen(true, "whale-open-test", { _: String -> discarded.incrementAndGet() }) {
            openedOn = Thread.currentThread().name
            "session"
        }
        assertEquals("session", early.take())
        assertEquals("whale-open-test", openedOn)
        early.abandon()
        assertEquals("取走之后归调用方，这里不再关", 0, discarded.get())
    }

    @Test fun withoutTheHeadStartItOpensInlineOnlyWhenTaken() {
        val opened = AtomicInteger()
        var openedOn: Thread? = null
        val open = { opened.incrementAndGet(); openedOn = Thread.currentThread(); "session" }
        val taken = EarlyOpen(false, "unused", { _: String -> }, open)
        assertEquals("没取之前什么都不做", 0, opened.get())
        assertEquals("session", taken.take())
        assertSame("就在调用线程上开", Thread.currentThread(), openedOn)
        EarlyOpen(false, "unused", { _: String -> throw AssertionError("没开过，没有东西可关") }, open).abandon()
        assertEquals("放弃时不会白开一次", 1, opened.get())
    }

    @Test fun anAbandonedOpenIsClosedExactlyOnceAfterItFinishes() {
        val finish = CountDownLatch(1)
        val discarded = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val early = EarlyOpen(true, "whale-open-test", { s: String -> discarded += s }) {
            finish.await(10, TimeUnit.SECONDS)
            "late"
        }
        val abandoned = CountDownLatch(1)
        Thread { early.abandon(); early.abandon(); abandoned.countDown() }.start()
        assertFalse("还没开完就不算收尾", abandoned.await(100, TimeUnit.MILLISECONDS))
        finish.countDown()
        assertTrue(abandoned.await(10, TimeUnit.SECONDS))
        assertEquals(listOf("late"), discarded.toList())
    }

    @Test fun aFailedOpenThrowsTheOriginalErrorAndLeavesNothingBehind() {
        val cause = IllegalStateException("模型文件损坏")
        val early = EarlyOpen<String>(true, "whale-open-test", { throw AssertionError("没有东西可关") }) { throw cause }
        assertSame(cause, assertThrows(IllegalStateException::class.java) { early.take() })
        early.abandon()
    }

    @Test fun anInterruptedWaitCountsAsACancelledStartAndStillCleansUp() {
        val finish = CountDownLatch(1)
        val discarded = AtomicInteger()
        val interruptedFlag = AtomicBoolean()
        var message = ""
        val early = EarlyOpen(true, "whale-open-test", { _: String -> discarded.incrementAndGet() }) {
            finish.await(10, TimeUnit.SECONDS)
            "late"
        }
        val starter = Thread {
            try {
                early.take()
            } catch (e: NativeEngineException) {
                message = e.message.orEmpty()
                interruptedFlag.set(Thread.currentThread().isInterrupted)
                early.abandon()
            }
        }
        starter.start()
        starter.interrupt()
        Thread.sleep(50)
        finish.countDown()
        starter.join(10_000)
        assertEquals("启动已取消", message)
        assertTrue("中断标记留给调用方", interruptedFlag.get())
        assertEquals(1, discarded.get())
    }

    // ---- 启动分段 ----

    @Test fun theTimelineShowsOverlapReadinessAndTheFirstBlockOnce() {
        var nowMs = 0L
        val line = StartTimeline(warmedUp = "角色验签 300ms（mira）") { nowMs * 1_000_000L }
        nowMs = 5
        line.step("角色校验") { nowMs = 25 }
        line.step("生成器") {
            line.step("特征模型") { nowMs = 65 }
            nowMs = 105
        }
        assertThrows(IllegalStateException::class.java) { line.step("检索索引") { nowMs = 125; error("坏索引") } }
        nowMs = 205
        line.ready()
        nowMs = 905
        line.firstOutput()
        nowMs = 1_205
        line.firstOutput()
        val text = line.describe()
        assertTrue(text, text.startsWith("角色校验 20ms@5 | "))
        for (part in listOf("生成器 80ms@25", "特征模型 40ms@25", "检索索引 20ms@105", "引擎就绪 205ms", "第一块合成好 905ms", "后台预热：角色验签 300ms（mira）")) {
            assertTrue("$part ← $text", text.contains(part))
        }
        assertEquals("", StartTimeline { 0L }.describe())
    }

    @Test fun theReportCarriesTheTimelineLine() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        assertTrue(telemetry.formatMarkdownReport().contains("- 启动分段（用时@开始时刻）: 未上报"))
        telemetry.updateStartSummary { "角色校验 3ms@0" }
        assertTrue(telemetry.formatMarkdownReport().contains("- 启动分段（用时@开始时刻）: 角色校验 3ms@0"))
    }

    // ---- 后台预热 ----

    @Test fun warmUpStepsRunInOrderSurviveFailuresAndGiveWayBetweenSteps() {
        var nowMs = 0L
        val ran = ArrayList<String>()
        fun step(label: String, cost: Long, note: String? = null) = WarmStart.Step(label) { ran += label; nowMs += cost; note }
        val warm = WarmStart { nowMs * 1_000_000L }
        assertEquals("还没做", warm.describe())
        assertEquals(0, warm.run(listOf(step("库", 1))) { false })
        assertEquals("一步没做就不改结论", "还没做", warm.describe())
        val broken = WarmStart.Step("环境") { ran += "环境"; throw UnsatisfiedLinkError("缺库") }
        assertEquals(3, warm.run(listOf(step("库", 80), broken, step("验签", 300, "mira"))) { true })
        assertEquals(listOf("库", "环境", "验签"), ran)
        assertEquals("库 80ms、环境 0ms（没做成（缺库））、验签 300ms（mira）", warm.describe())
        ran.clear()
        assertEquals("用户点了开始：做完手上这一步就让路", 1, warm.run(listOf(step("库", 1), step("环境", 1), step("验签", 1))) { ran.isEmpty() })
        assertEquals(listOf("库"), ran)
        assertEquals("库 1ms、做到「环境」之前让路", warm.describe())
    }

    @Test fun readingAheadCoversEveryByteAndStopsWhenAsked() = inTempDir { dir ->
        val big = File(dir, "big.ort").apply { writeBytes(ByteArray((5 shl 20) / 2)) }
        val small = File(dir, "small.ort").apply { writeBytes(ByteArray(7)) }
        val files = listOf(big, File(dir, "missing.ort"), small)
        assertEquals(big.length() + small.length(), WarmStart.readThrough(files) { true })
        var asked = 0
        assertEquals("中途让路", 1L shl 20, WarmStart.readThrough(files) { ++asked <= 1 })
    }

    // ---- 接线 ----

    @Test fun theEngineOpensTheSessionsTogetherOnlyWhenBothCachesExist() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        val start = engine.substringAfter("private fun startEngine() {").substringBefore("\n    }\n")
        assertTrue("头一次优化很吃内存，不同时来", start.contains("val together = NativeOrtLoad.isCached(hubertFile) && NativeOrtLoad.isCached(f0File)"))
        assertEquals(2, Regex("= earlySession\\(together, ").findAll(start).count())
        assertEquals("开了就要登记，失败时才有人收", 2, Regex("\\.also \\{ openings \\+= it \\}").findAll(start).count())
        val generator = start.indexOf("timeline.step(\"生成器\")")
        assertTrue("先放出去再开生成器", start.indexOf("earlySession(together, \"音高模型\"") in 0 until generator)
        assertTrue("开完生成器再取", generator < start.indexOf("hubertOpening.take()") && start.indexOf("hubertOpening.take()") < start.indexOf("f0Opening.take()"))
        val failure = start.substringAfter("} catch (t: Throwable) {")
        assertTrue("失败路径把没取走的关掉", failure.indexOf("openings.forEach { it.abandon() }") in 0 until failure.indexOf("closeSessions()"))
        val helper = engine.substringAfter("private fun <S : Any> earlySession(").substringBefore("\n    }\n")
        assertTrue(
            "ORT 工作线程继承建会话线程的优先级",
            helper.indexOf("Process.setThreadPriority(nice)") in 0 until helper.indexOf("timeline.step(label, open)"),
        )
    }

    @Test fun oneBuilderPerCacheFileAndTheWaiterReusesTheResult() {
        val load = source("nativeengine/NativeOrtLoad.kt")
        assertTrue(
            "拿到锁先再看一眼缓存",
            load.contains("return synchronized(builders.getOrPut(c.absolutePath) { Any() }) { mapped(env, f, c, mk) ?: firstLoad(env, f, c, mk) }"),
        )
        val phase = source("nativeengine/PhaseLock.kt")
        assertTrue(phase.contains("return synchronized(writers.getOrPut(model.absolutePath) { Any() }) { rewriteOnce(model, sourceSha256) }"))
        assertEquals("原图用自己的摘要", "abc", PhaseLock.cacheIdentity(File("g.onnx"), File("g.onnx"), "abc"))
        assertEquals("pl${PhaseLock.VERSION}-abc", PhaseLock.cacheIdentity(File("g.onnx"), File("g.pl.onnx"), "abc"))
        assertEquals(null, PhaseLock.cacheIdentity(File("g.onnx"), File("g.onnx"), null))
        for (file in listOf("nativeengine/NativeRvcEngine.kt", "nativeengine/EngineWarmUp.kt")) {
            assertTrue("$file 用同一套身份", source(file).contains("PhaseLock.cacheIdentity("))
        }
        assertTrue(source("nativeengine/StreamQdqRole.kt").contains("val actual = verifiedDigests.digest(f)"))
    }

    @Test fun warmUpHoldsNoSessionTouchesNoAudioDeviceAndYieldsToTheUser() {
        val warm = source("nativeengine/EngineWarmUp.kt")
        for (banned in listOf("AudioRecord", "AudioTrack", "AppAudioPreview", "startEngine", "NativeRvcEngine(")) assertFalse(banned, warm.contains(banned))
        assertEquals("建完就关", 1, Regex("NativeOrtLoad\\.create\\(env, file\\) \\{ cpuSessionOptions\\(1\\) \\}\\.closeOwned\\(\\)").findAll(warm).count())
        assertTrue("生成器会话照样走额度账", warm.contains("OwnedGenerator.reserve(GeneratorBudget.process, \"warm\", 0L, closer = { s: OrtSession -> s.closeOwned() })"))
        assertTrue(warm.substringAfter("OwnedGenerator.reserve(").contains("owner.close()"))
        assertEquals("内存不够就留到开始时", 3, Regex("freeMemory\\(\\) < BUILD_FREE_BYTES").findAll(warm).count())
        assertTrue("线程优先级还回去", warm.contains("if (before != null) runCatching { Process.setThreadPriority(before) }"))

        val vm = source("RvcViewModel.kt")
        val keep = vm.substringAfter("private suspend fun keepWarm() {").substringBefore("\n    }\n")
        assertTrue("在后台线程上做", keep.indexOf("withContext(Dispatchers.IO) {") in 0 until keep.indexOf("warmUp.run("))
        assertTrue(keep.contains("{ isActive && mayWarmUp() }"))
        val may = vm.substringAfter("private fun mayWarmUp(): Boolean =").substringBefore("private var voiceStopJob")
        for (busy in listOf(
            "!AppAudioPreview.isRunning()", "voiceStartJob?.isActive != true", "!_downloading.value", "!roleDeletionInProgress", "!PreviewSession.isDiagActive()",
        )) assertTrue(busy, may.contains(busy))
        assertTrue("删角色要等预热放手", vm.contains("warmUp.excluding { RoleManager.deleteRole(core.filesDir, core.prefs, modelId) }"))
        assertTrue(warm.contains("synchronized(fileLock) { steps.run(plan(roleDir, stillWanted), stillWanted) }"))
        assertTrue("从点下那一刻开始计时", vm.indexOf("StartTimeline(warmedUp = warmUp.describe())") in 0 until vm.indexOf("timeline.step(\"角色校验\")"))
        assertTrue("第一块由合成回调记", source("AppAudioPreview.kt").substringAfter("onOutput = { output ->").substringBefore("written\n").contains("steps.firstOutput()"))
    }
}
