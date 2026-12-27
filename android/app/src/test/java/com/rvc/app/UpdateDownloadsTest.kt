/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app


import com.rvc.app.UpdateDownloads.Hint
import com.rvc.app.UpdateDownloads.Step
import com.rvc.app.update.Updater
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 启动后的抽屉和设置里的「检查更新」共用一份下载：怎么交错着点，都只下一遍、只装一次，谁也不删谁的文件。 */
class UpdateDownloadsTest {
    /** 一次下载，由测试决定它什么时候下完。 */
    private class Fetch(val info: Updater.Info, val percent: (Int) -> Unit, val tmp: File) {
        val gate = CompletableDeferred<Unit>()
        fun finish() = gate.complete(Unit).let { }
        fun fail(e: Throwable) = gate.completeExceptionally(e).let { }
    }

    private val dir = Files.createTempDirectory("updates").toFile()
    private val fetches = ArrayList<Fetch>()
    private val installed = ArrayList<File>()
    private val unseen = ArrayList<Updater.Info>()
    private var allowed = true

    /** 真下载器管文件的那几步照样走：各开各的临时文件，下完改成正式的名字。 */
    private val updates = UpdateDownloads(
        CoroutineScope(Dispatchers.Unconfined),
        fetch = { info, percent ->
            val files = UpdateFiles(dir, installedCode = 259)
            val tmp = files.begin(info).apply { writeText("半个 ${info.version}") }
            try {
                Fetch(info, percent, tmp).also { fetches += it }.gate.await()
                assertTrue("下到一半，文件被别人删了", tmp.isFile)
                files.finished(info).also { assertTrue(tmp.renameTo(it)) }
            } finally {
                files.end(tmp)
            }
        },
        install = { installed += it; allowed },
    ).apply { whenUnseen = { unseen += it } }

    private fun info(code: Long, sha: Char = 'a', version: String = "0.9.$code") =
        Updater.Info("v$version", version, "- 说明", "https://github.com/a", 1_000L, sha.toString().repeat(64), code, null, "https://github.com/b")

    private val next = info(260)

    @After fun clean() {
        dir.deleteRecursively()
    }

    // ---- 两个入口交错 ----

    @Test fun startedInTheSheetAndFinishedFromSettings() {
        updates.watch("sheet", next)
        updates.get(next)
        updates.watch("sheet", null)
        // 设置里手动查到的是另一个对象，内容一样。
        val again = info(260)
        updates.watch("settings", again)
        fetches[0].percent(40)
        assertEquals("设置里看到的是同一份进度", Step.Downloading(40), updates.step(again))
        updates.get(again)
        updates.watch("sheet", next)
        updates.get(next)
        assertEquals("只取一次流", 1, fetches.size)
        assertTrue("先开始的那份文件没人动它", fetches[0].tmp.isFile)
        fetches[0].finish()
        assertEquals("两边都看着，也只交一次", 1, installed.size)
        assertEquals("半个 ${next.version}", installed[0].readText())
        assertEquals(Step.Handed, updates.step(next))
        assertTrue(unseen.isEmpty())
    }

    @Test fun startedInSettingsAndFinishedFromTheSheet() {
        updates.watch("settings", next)
        updates.get(next)
        updates.watch("sheet", next)
        updates.get(next)
        updates.watch("settings", null)
        fetches.single().finish()
        assertEquals(1, installed.size)
        assertTrue(unseen.isEmpty())
    }

    @Test fun leavingThePageNeitherStopsTheDownloadNorSurprisesAnyone() {
        updates.watch("settings", next)
        updates.get(next)
        assertEquals(next, updates.running)
        updates.watch("settings", null)
        fetches.single().finish()
        assertTrue("没人看着，不突然跳出安装界面", installed.isEmpty())
        assertEquals("把人请回来", listOf(next), unseen)
        assertEquals(Step.Ready(Hint.FRESH), updates.step(next))
        assertNull(updates.running)
        updates.watch("sheet", next)
        updates.get(next)
        assertEquals("点「安装」直接装，不再下一遍", 1 to 1, fetches.size to installed.size)
    }

    // ---- 不同的安装包 ----

    @Test fun differentVersionsTakeTurnsAndKeepTheirOwnFiles() {
        val later = info(261)
        updates.watch("sheet", next)
        updates.get(next)
        updates.watch("sheet", null)
        updates.watch("settings", later)
        updates.get(later)
        assertEquals("前一个还没下完", 1, fetches.size)
        assertEquals(Step.Queued, updates.step(later))
        assertEquals(later, updates.running)
        fetches[0].percent(70)
        assertEquals("各记各的进度", listOf(Step.Downloading(70), Step.Queued), listOf(next, later).map(updates::step))
        fetches[0].finish()
        assertEquals(Step.Ready(Hint.FRESH), updates.step(next))
        assertTrue("已经改要新的了，旧的下好了不来打扰", unseen.isEmpty() && installed.isEmpty())
        assertEquals("轮到它了", listOf(260L, 261L), fetches.map { it.info.versionCode })
        fetches[1].finish()
        assertEquals(listOf("半个 ${later.version}"), installed.map { it.readText() })
    }

    @Test fun theSameNumberWithAnotherDigestIsAnotherPackage() {
        val rebuilt = info(260, sha = 'b')
        updates.watch("sheet", next)
        updates.get(next)
        fetches[0].finish()
        updates.watch("sheet", rebuilt)
        updates.get(rebuilt)
        assertEquals("重新发布过，不能拿旧的那份去装", 2, fetches.size)
        assertEquals("摘要大小写不同，还是同一份", next.id, next.copy(sha256 = "A".repeat(64)).id)
    }

    @Test fun afterACancelOrAFailureTheNextOneStillGoes() {
        val later = info(261)
        updates.watch("sheet", next)
        updates.get(next)
        updates.get(later)
        fetches[0].fail(CancellationException("更新下载已取消"))
        assertEquals("取消了就当没点过", Step.Offered, updates.step(next))
        fetches[1].fail(IOException("SHA-256 校验失败（下载内容与发布信息不一致）"))
        assertTrue(updates.step(later) is Step.Failed)
        assertTrue("没核对上的绝不交给系统安装", installed.isEmpty())
        assertEquals("什么都没留下", emptyList<String>(), dir.list().orEmpty().toList())
        updates.get(next)
        fetches[2].finish()
        assertEquals(1, installed.size)
        updates.offer(later)
        assertEquals("重新拿给人看，不带着上回的失败", Step.Offered, updates.step(later))
    }

    // ---- 交给系统安装 ----

    @Test fun tappingInstallTwiceOpensTheInstallerOnce() {
        updates.watch("sheet", next)
        updates.get(next)
        fetches[0].finish()
        repeat(3) { updates.get(next) }
        assertEquals(1, installed.size)
        // 安装界面盖上来，人又从那边回来了。
        updates.front(false)
        updates.front(true)
        assertEquals(Step.Ready(Hint.AGAIN), updates.step(next))
        repeat(3) { updates.get(next) }
        assertEquals("回来以后再点，才交第二次", 1 to 2, fetches.size to installed.size)
    }

    @Test fun nothingPopsUpWhileTheAppIsInTheBackground() {
        updates.watch("sheet", next)
        updates.get(next)
        updates.front(false)
        fetches[0].finish()
        assertTrue("抽屉没关，但人已经在别的应用里了", installed.isEmpty())
        assertEquals(Step.Ready(Hint.FRESH), updates.step(next))
        updates.front(true)
        assertEquals("回到前台也不自己跳，等人点", 0, installed.size)
        updates.get(next)
        assertEquals(1, installed.size)
    }

    @Test fun aMissingPermissionLeavesTheButtonUsable() {
        allowed = false
        updates.watch("sheet", next)
        updates.get(next)
        fetches[0].finish()
        assertEquals(Step.Ready(Hint.PERMISSION), updates.step(next))
        updates.front(false)
        updates.front(true)
        assertEquals("从系统设置回来，那句话还在", Step.Ready(Hint.PERMISSION), updates.step(next))
        allowed = true
        updates.get(next)
        assertEquals(1 to 2, fetches.size to installed.size)
        updates.front(true)
        installed.last().delete()
        updates.get(next)
        assertEquals("安装包被系统清掉了，就老实重下", 2, fetches.size)
    }

    @Test fun everyStepHasItsOwnWordsAndOnlyIdleStepsCanBeTapped() {
        val steps = listOf(Step.Offered, Step.Queued, Step.Downloading(40), Step.Handed, Step.Failed("网络断了")) + Hint.entries.map { Step.Ready(it) }
        val said = steps.map { UpdateCopy.status(it, 1_048_576L) }
        assertEquals("每一步说的都不一样", steps.size, said.toSet().size)
        for (text in said + steps.map(UpdateCopy::action)) assertTrue(text, PlainWords.isPlain(text))
        assertEquals(listOf("排队中", "下载中", "安装"), steps.filter { it.busy }.map(UpdateCopy::action))
    }

    // ---- 缓存目录 ----

    @Test fun cleaningUpNeverTouchesAFileSomeoneIsStillWriting() {
        val files = UpdateFiles(dir, installedCode = 259)
        val stale = File(dir, "whalevc-260-aaaaaaaaaaaaaaaa.tmp.apk").apply { writeText("上次被杀掉留下的") }
        val old = File(dir, "whalevc-259-aaaaaaaaaaaaaaaa.apk").apply { writeText("已经装上的") }
        val waiting = File(dir, "whalevc-261-bbbbbbbbbbbbbbbb.apk").apply { writeText("下好了还没装") }
        val stranger = File(dir, "note.txt").apply { writeText("不是安装包") }
        val first = files.begin(next).apply { writeText("一") }
        val second = UpdateFiles(dir, installedCode = 259).begin(next).apply { writeText("二") }
        assertNotEquals("同一个版本也各写各的", first, second)
        assertTrue(first.name.endsWith(Updater.TMP_SUFFIX))
        assertEquals("一", first.readText())
        assertEquals(listOf(false, false, true, true), listOf(stale, old, waiting, stranger).map { it.isFile })
        files.end(second)
        assertTrue("只收自己的", first.isFile && !second.exists())
        files.end(first)
        assertFalse(first.exists())
        assertEquals("whalevc-260-aaaaaaaaaaaaaaaa.apk", files.finished(next).name)
    }
}
