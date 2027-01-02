/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-235：试音的声音关在一个目录里，编号拿不到外面的东西，半个文件也不留。 */
class McpSandboxTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = 1_800_000_000_000L
    private val home by lazy { File(folder.root, "mcp_sandbox") }
    private val box by lazy { McpSandbox({ home }, { now }) }
    private val hum = SoundKit.wav(SoundKit.hum(220.0, 0.6, 8_000), 8_000)

    private fun take(name: String? = "一号", bytes: ByteArray = hum) = box.take(name) { it.write(bytes) }
    private fun files() = home.walk().filter { it.isFile }.map { it.name }.toList()
    private fun made() = File(box.workDir(), "made.wav").apply { writeBytes(hum) }
    private fun refused(work: () -> Any?): String = assertThrows(McpNo::class.java) { work() }.code

    @Test fun aClipIsKeptMeasuredAndTakenAway() {
        val clip = take()
        assertEquals(listOf(8_000, 1), listOf(clip.rate, clip.channels))
        assertEquals(listOf(hum.size.toLong(), now), listOf(clip.bytes, clip.at))
        assertEquals(220.0, clip.metrics["f0MedianHz"] as Double, 1.5)
        now += 1_000
        val second = take("二号")
        // 关掉应用再开，还是这两段，指标不用重算。
        val later = McpSandbox({ home }, { now }).clips()
        assertEquals(listOf("二号", "一号"), later.map { it.name })
        assertEquals(McpJson.write(clip.face()), McpJson.write(later[1].face()))
        assertTrue(hum.contentEquals(box.clipFile(clip.id).readBytes()))
        box.drop(clip.id)
        assertEquals(listOf(second.id), box.clips().map { it.id })
        assertTrue("说明也一起删掉", files().none { clip.id in it })
        assertEquals(McpNo.MISSING, refused { box.drop(clip.id) })
    }

    /** 对外只认编号。写成路径的、编码过的、指到别处的，一律说没有，也不透露外面有没有。 */
    @Test fun anIdNeverReachesOutside() {
        val outside = File(folder.root, "secret.wav").apply { writeBytes(hum) }
        val mine = take()
        for (id in listOf("../../secret", "..", "../secret", "..%2F..%2Fsecret", "..\\secret", "/etc/passwd", outside.path.removeSuffix(".wav"), "${mine.id}.wav", "${mine.id}/", "abc", "", "a".repeat(65), "c_录音录音", "c_1234\u0000", "clips/${mine.id}")) {
            assertEquals(id, McpNo.MISSING, refused { box.clipFile(id) })
            assertEquals(id, McpNo.MISSING, refused { box.outputFile(id) })
            assertEquals(id, McpNo.MISSING, refused { box.drop(id) })
        }
        assertTrue(outside.exists())
        // 编号的样子对，但其实是通到外面的一条链接。
        Files.createSymbolicLink(File(home, "clips/link1234.wav").toPath(), outside.toPath())
        assertEquals(McpNo.MISSING, refused { box.clipFile("link1234") })
        assertEquals("列出来的也没有它", listOf(mine.id), box.clips().map { it.id })
        assertEquals("录音的编号拿不到结果那边去用", McpNo.MISSING, refused { box.outputFile(mine.id) })
    }

    @Test fun whatIsRefusedLeavesNothingBehind() {
        assertEquals(McpNo.ARGUMENT, refused { take(bytes = ByteArray(0)) })
        assertEquals(McpNo.ARGUMENT, refused { take(bytes = ByteArray(5_000) { 7 }) })
        val part = ByteArray(1024 * 1024)
        var sent = 0
        assertEquals(McpNo.ARGUMENT, refused { box.take("太大") { out -> repeat(50) { out.write(part); sent++ } } })
        assertEquals("写到上限就停，不等它写完", McpSandbox.MOST_BYTES / part.size, sent)
        assertEquals(413, assertThrows(HttpTrouble::class.java) { box.take("断了") { it.write(hum); throw HttpTrouble(413, "请求太大") } }.status)
        assertEquals(emptyList<String>(), files())
    }

    @Test fun thereIsRoomForADozenClips() {
        repeat(McpSandbox.MOST_CLIPS) { take("$it") }
        assertEquals(McpNo.CANNOT, refused { take() })
        assertEquals("满了就是满了，不悄悄挤掉旧的", McpSandbox.MOST_CLIPS, box.clips().size)
        box.drop(box.clips().last().id)
        take()
    }

    @Test fun resultsCleanThemselvesUp() {
        val ids = List(McpSandbox.MOST_OUTPUTS + 2) {
            now += 60_000
            box.keep(made())
        }
        assertEquals("搬走了，不留两份", emptyList<String>(), box.workDir().list().orEmpty().toList())
        assertEquals(ids.takeLast(McpSandbox.MOST_OUTPUTS), ids.filter { runCatching { box.outputFile(it) }.isSuccess })
        now -= 3_600_000
        val late = box.keep(made())
        assertTrue("手机时间往回拨过，刚做好的也不会被当成最旧的清掉", box.outputFile(late).isFile)
        assertEquals(McpSandbox.MOST_OUTPUTS, File(home, "outputs").list().orEmpty().size)
        now += McpSandbox.KEEP_MS + 3_700_000
        assertEquals("过了一天就不给了，哪怕还没轮到清", McpNo.MISSING, refused { box.outputFile(ids.last()) })
        box.tidy()
        assertEquals(0, File(home, "outputs").list().orEmpty().size)
    }

    @Test fun theCleanerLeavesClipsAlone() {
        val clip = take()
        val torn = File(home, "clips/c_torn.part").apply { writeBytes(hum); setLastModified(now) }
        box.tidy()
        assertTrue("可能还在传", torn.exists())
        now += 30 * McpSandbox.KEEP_MS
        box.tidy()
        assertFalse("断在半路的清掉", torn.exists())
        assertEquals(listOf(clip.id), box.clips().map { it.id })
    }

    @Test fun namesAreCleanedAndALostNoteIsNoDisaster() {
        assertEquals("试音一号", take("试音\n一\u200B号").name)
        assertEquals(McpSandbox.MOST_NAME, take("长".repeat(99)).name.length)
        val key = McpKey.fresh().secret
        assertFalse(key in take("码 $key").name)
        val clip = take(null)
        assertTrue(clip.name.isNotBlank())
        File(home, "clips/${clip.id}.json").writeText("{坏的")
        val again = box.clip(clip.id)
        assertEquals(clip.seconds, again.seconds, 0.0)
        assertNull(again.metrics["rmsDbfs"])
    }
}
