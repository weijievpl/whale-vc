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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 启动后自己查更新：什么时候查、查到什么才拿给人看、下载和安装怎么接。 */
class UpdatePromptTest {
    private class Notes : UpdateMemory {
        override var checkedAtMs = 0L
        override var skippedCode = 0L
        override var skippedName: String? = null
    }

    private val hour = 3_600_000L
    private val memory = Notes()
    private var clock = 1_000 * hour
    private var asked = 0
    private var downloads = 0
    private lateinit var updates: UpdateDownloads
    private val installed = ArrayList<File>()
    private val apk = File.createTempFile("update", ".apk")
    private var answer: suspend () -> Updater.Result = { newer("0.9.8", 260) }
    private var download: suspend ((Int) -> Unit) -> File = { apk }

    private fun info(version: String, code: Long) = Updater.Info("v$version", version, "- 说明", "https://github.com/a", 1_000L, "a".repeat(64), code, null, "https://github.com/b")
    private fun newer(version: String, code: Long) = Updater.Result.Newer(info(version, code))

    /** 每次都像重新打开应用：记忆留着，别的从头来。 */
    private fun open(): UpdatePrompt {
        updates = UpdateDownloads(CoroutineScope(Dispatchers.Unconfined), fetch = { _, onPercent -> downloads++; download(onPercent) }, install = { installed += it; true })
        return UpdatePrompt(memory, currentCode = 259, check = { asked++; answer() }, downloads = updates, now = { clock })
    }

    private val UpdatePrompt.step: Step get() = updates.step(offer.value!!)

    private fun UpdatePrompt.looked(firstOpen: Boolean = false) = apply { runBlocking { look(firstOpen) } }

    @After fun clean() {
        apk.delete()
    }

    // ---- 什么时候查 ----

    @Test fun theVeryFirstOpenIsLeftAlone() {
        val prompt = open().looked(firstOpen = true)
        assertEquals("引导还没走完，连查都不查", 0, asked)
        assertNull(prompt.offer.value)
        assertEquals("也不占掉今天那一次", 0L, memory.checkedAtMs)
        assertEquals("0.9.8", open().looked().offer.value?.version)
    }

    @Test fun itAsksAtMostOnceADay() {
        answer = { Updater.Result.Latest("x") }
        open().looked()
        for (later in listOf(0L, hour, 22 * hour)) { clock += later; open().looked() }
        assertEquals("一天里开多少次都只问一次", 1, asked)
        clock += hour
        open().looked()
        assertEquals("满 24 小时再问", 2, asked)
        clock -= 500 * hour
        open().looked()
        assertEquals("手机时间往回调过，不能从此不查", 3, asked)
    }

    @Test fun failuresStaySilentAndStillCount() {
        for (bad in listOf<suspend () -> Updater.Result>({ Updater.Result.Fail("连不上") }, { throw IOException("timeout") }, { throw IllegalArgumentException("更新地址有问题") })) {
            answer = bad
            clock += 24 * hour
            val before = asked
            val prompt = open().looked()
            assertNull(prompt.offer.value)
            open().looked()
            assertEquals("没查成也算今天的一次", before + 1, asked)
        }
    }

    // ---- 拿不拿给人看 ----

    @Test fun onlyAHigherVersionCodeCounts() {
        for (code in listOf(258L, 259L)) {
            clock += 24 * hour
            answer = { newer("9.9.9", code) }
            assertNull("名字再新，versionCode 没涨也不提", open().looked().offer.value)
        }
        clock += 24 * hour
        answer = { newer("0.9.8", 260) }
        assertEquals(260L, open().looked().offer.value?.versionCode)
    }

    @Test fun aSkippedVersionIsNotMentionedAgainButTheNextOneIs() {
        val prompt = open().looked()
        prompt.skip()
        assertNull(prompt.offer.value)
        assertEquals(260L, memory.skippedCode)
        clock += 24 * hour
        assertNull(open().looked().offer.value)
        clock += 24 * hour
        answer = { newer("0.9.9", 261) }
        assertEquals("0.9.9", open().looked().offer.value?.version)
    }

    @Test fun skippingGoesByNumberNotByName() {
        open().looked().skip()
        fun shown(version: String, code: Long): Long? {
            clock += 24 * hour
            answer = { newer(version, code) }
            return open().looked().offer.value?.versionCode
        }
        assertNull("同一个包改了名字，还是跳过的那个", shown("0.9.8 正式版", 260))
        assertEquals("名字没变、包换了新的，要提", 261L, shown("0.9.8", 261))
        memory.skippedCode = 262
        assertNull("跳过了新的，发布退回旧的也不提", shown("0.9.8", 261))
    }

    @Test fun aSkipRememberedByAnOlderVersionStillCounts() {
        memory.skippedName = "0.9.8"
        assertNull(open().looked().offer.value)
        memory.skippedCode = 255
        clock += 24 * hour
        assertEquals("有了数字就只认数字", 260L, open().looked().offer.value?.versionCode)
    }

    @Test fun puttingItOffIsNotSkipping() {
        open().looked().close()
        assertEquals(0L, memory.skippedCode)
        clock += 24 * hour
        assertEquals("0.9.8", open().looked().offer.value?.version)
    }

    // ---- 下载和安装 ----

    @Test fun oneTapDownloadsAndHandsOver() {
        val prompt = open().looked()
        val seen = ArrayList<Step>()
        download = { percent -> seen += prompt.step; percent(40); seen += prompt.step; apk }
        prompt.update()
        assertEquals(listOf<Step>(Step.Downloading(0), Step.Downloading(40)), seen)
        assertEquals(listOf(apk), installed)
        assertEquals(Step.Handed, prompt.step)
    }

    @Test fun aFailedDownloadSaysWhyAndCanBeRetried() {
        val prompt = open().looked()
        download = { throw IOException("SHA-256 校验失败（下载内容与发布信息不一致）") }
        prompt.update()
        assertTrue("没核对上的绝不交给系统安装", installed.isEmpty())
        val said = UpdateCopy.status(prompt.step, 1L)
        assertTrue(said, said.startsWith("没下成：") && PlainWords.isPlain(said))
        assertEquals("更新", UpdateCopy.action(prompt.step))
        download = { apk }
        prompt.update()
        assertEquals(1, installed.size)
    }

    @Test fun closingWhileDownloadingKeepsGoingAndAsksBeforeInstalling() {
        val prompt = open().looked()
        val gate = CompletableDeferred<Unit>()
        download = { gate.await(); apk }
        prompt.update()
        prompt.update()
        assertEquals("连点两下只下一份", 1, downloads)
        prompt.close()
        assertNull(prompt.offer.value)
        gate.complete(Unit)
        assertEquals("下好了把抽屉请回来", "0.9.8", prompt.offer.value?.version)
        assertTrue("人不在跟前，不突然跳出安装界面", installed.isEmpty())
        assertEquals(Step.Ready(Hint.FRESH), prompt.step)
        prompt.update()
        assertEquals(1 to 1, downloads to installed.size)
    }

    @Test fun itDoesNotAskAgainWhileSettingsIsDownloading() {
        val prompt = open()
        val gate = CompletableDeferred<Unit>()
        download = { gate.await(); apk }
        updates.get(info("0.9.8", 260))
        prompt.looked()
        assertEquals("设置里已经在下了，不再弹一个出来", 0, asked)
        assertNull(prompt.offer.value)
        gate.complete(Unit)
        assertEquals("设置页也没人看着，下好了请人来装", 260L, prompt.offer.value?.versionCode)
    }

    // ---- 更新摘要 ----

    @Test fun releaseNotesReadAsPlainLines() {
        val brief = UpdateNotes.brief(
            """
            > `versionCode=259`，包含 PR #185–#223。

            ### 重要修复
            - 每块不再丢 58 ms。**请重新核对移调。**
            * 见 [说明](https://github.com/a/b)

            ---
            ### 空的一节

            ### 新功能
            1. 可导入 `.zip`
            普通的一句
            """.trimIndent(),
        )
        assertEquals(
            listOf("#重要修复", "每块不再丢 58 ms。请重新核对移调。", "见 说明", "#新功能", "可导入 .zip", "普通的一句"),
            brief.lines.map { (if (it.heading) "#" else "") + it.text },
        )
        assertEquals(0, brief.left)
    }

    @Test fun longNotesAreCutAndSaySo() {
        val brief = UpdateNotes.brief("### 甲\n" + (1..11).joinToString("\n") { "- 第 $it 条" } + "\n### 乙\n- 最后一条")
        assertEquals(UpdateNotes.MAX_POINTS, brief.lines.count { !it.heading })
        assertEquals("后面那节一条都没列，标题也不摆", 1, brief.lines.count { it.heading })
        assertEquals(4, brief.left)
        assertTrue(UpdateNotes.brief(" \n> 只有引用").lines.isEmpty())
        assertFalse(UpdateNotes.brief("（无更新说明）").lines.isEmpty())
    }
}
