/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.RoleInfo
import com.rvc.app.RoleManager
import com.rvc.app.nativeengine.FaissIvfIndex
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-239：从选好音色到装进音色库，整条路走一遍。只有「真的算一小段」那一步是假的。 */
class VoiceBlenderTest {
    @get:Rule val folder = TemporaryFolder()
    private val home by lazy { folder.newFolder() }
    private val fixtures by lazy { BlendFixtures(folder.newFolder()) }
    private val probed = ArrayList<String>()
    private var verdict: (File) -> ModelCheck.DryRun = { file -> ModelCheck.DryRun(null, (if ("b50" in file.name) 55L else 35L) * 480) }
    private val blender by lazy { VoiceBlender(home, { file, features -> assertEquals(768, features); probed += file.name; verdict(file) }) }

    private val quiet = object : VoiceBlender.Watch {}
    private fun names() = fixtures.voices(home).map { it.name }.toSet()
    private fun mix(vararg parts: Pair<RoleInfo, Double>, name: String = "暮色", index: Boolean = true, watch: VoiceBlender.Watch = quiet) =
        blender.make(parts.toList(), name, index, names(), watch)

    private fun snapshot(): Map<String, String> = RoleManager.rolesDir(home).walkTopDown().filter { it.isFile }.associate { it.relativeTo(home).path to sha256Of(it) }

    @Test fun theNewVoiceIsAnOrdinaryInstalledVoice() {
        val a = fixtures.install(home, "御姐", seed = 1, rows = 400)
        val b = fixtures.install(home, "少年", seed = 2, rows = 400)
        val before = snapshot()
        val steps = ArrayList<Int>()
        val made = mix(a to 3.0, b to 1.0, watch = object : VoiceBlender.Watch {
            override fun step(stage: String, percent: Int) { steps += percent }
            override fun paint(staged: File) { File(staged, "cover_custom.webp").writeText("渐变封面") }
        })
        assertTrue("进度只往前走", steps.zipWithNext().all { (x, y) -> y >= x } && steps.all { it in 0..99 })
        assertEquals(listOf(0.75, 0.25), made.recipe.parts.map { it.share })
        assertEquals(48_000, made.sampleRate)
        assertTrue(made.hasIndex && made.hasFastDecoder && made.notes.isEmpty())

        val role = fixtures.voices(home).first { it.modelId == made.id }
        assertEquals("暮色", role.name)
        assertEquals(listOf("御姐", "少年"), role.recipe!!.parts.map { it.name })
        assertEquals(a.passport!!.version to 48_000, role.passport!!.version to role.passport!!.sampleRate)
        assertEquals(800, role.passport!!.indexVectors)
        assertNotNull("快速声码器和模型是一对", FastDecoder.find(role.dir).pack)
        assertEquals(InitializerDigests.read(File(role.dir, "${made.id}_stream_qdq.onnx"), setOf("n.dec.ups.0.weight")).values.single(), FastDecoder.find(role.dir).pack!!.voice)
        assertTrue(File(role.dir, "cover_custom.webp").isFile)
        assertEquals("原来的音色一个字节都没动", before, snapshot().filterKeys { it in before })
        assertNull("普通音色没有配方", fixtures.voices(home).first { it.modelId == a.modelId }.recipe)
    }

    @Test fun aVoiceThatSoundsWrongIsNeverInstalled() {
        val a = fixtures.install(home, "a", seed = 1)
        val b = fixtures.install(home, "b", seed = 2)
        val before = snapshot()
        for (bad in listOf(ModelCheck.DryRun("干跑 audio 输出含 NaN/Inf（第 3 个值）", 0), ModelCheck.DryRun("干跑浊音探针输出全零", 16_800), ModelCheck.DryRun(null, 35L * 400), ModelCheck.DryRun(null, 1))) {
            verdict = { bad }
            assertTrue(assertThrows(BlendRefused::class.java) { mix(a to 0.5, b to 0.5) }.message!!.startsWith("调出来的声音不正常"))
            assertEquals(before, snapshot())
        }
        assertEquals("每次都真的试了", 4, probed.size)
    }

    @Test fun stoppingAtAnyPointLeavesNothingBehind() {
        val a = fixtures.install(home, "a", seed = 1, rows = 40)
        val b = fixtures.install(home, "b", seed = 2, rows = 40)
        val before = snapshot()
        var total = 0
        mix(a to 0.5, b to 0.5, name = "数一数", watch = object : VoiceBlender.Watch { override fun stopped(): Boolean { total++; return false } })
        RoleManager.rolesDir(home).resolve("数一数").deleteRecursively()
        for (at in listOf(1, 2, total / 3, total * 2 / 3, total - 1, total)) {
            var asked = 0
            assertThrows(PthImportCancelled::class.java) { mix(a to 0.5, b to 0.5, watch = object : VoiceBlender.Watch { override fun stopped() = ++asked == at }) }
            assertEquals("停在第 $at 步", before, snapshot())
        }
        assertThrows(PthImportCancelled::class.java) { mix(a to 0.5, b to 0.5, watch = object : VoiceBlender.Watch { override fun registering() { throw PthImportCancelled() } }) }
        assertEquals(before, snapshot())
        assertThrows("画头像的时候取消", PthImportCancelled::class.java) { mix(a to 0.5, b to 0.5, watch = object : VoiceBlender.Watch { override fun paint(staged: File) { throw PthImportCancelled() } }) }
        var stop = false
        assertThrows("画头像的工夫里说了停", PthImportCancelled::class.java) {
            mix(a to 0.5, b to 0.5, watch = object : VoiceBlender.Watch {
                override fun stopped() = stop
                override fun paint(staged: File) { stop = true }
            })
        }
        assertEquals(before, snapshot())
        assertEquals("连暂存的文件夹也没剩", setOf("a", "b"), RoleManager.rolesDir(home).list()!!.toSet())
    }

    @Test fun aTakenNameGetsANumberAndNothingIsOverwritten() {
        val a = fixtures.install(home, "a", seed = 1, fast = false)
        val b = fixtures.install(home, "b", seed = 2, fast = false)
        val first = mix(a to 0.5, b to 0.5)
        val kept = snapshot()
        val again = mix(a to 0.5, b to 0.5)
        assertEquals("暮色" to "暮色 2", first.name to again.name)
        assertNotEquals("同一份配方调两次也是两个音色", first.id, again.id)
        assertEquals(kept, snapshot().filterKeys { it in kept })
        assertEquals("a 2", mix(a to 0.5, b to 0.5, name = "a").name)
    }

    @Test fun aNameCannotReachOutsideTheVoiceFolder() {
        val a = fixtures.install(home, "a", seed = 1, fast = false)
        val b = fixtures.install(home, "b", seed = 2, fast = false)
        val outside = home.parentFile!!.list()!!.toSet()
        for (name in listOf("../../evil", "..", "a/b\\c", "V1.5 御姐", "\uD83D\uDC69\u200D\uD83C\uDFA4")) {
            val made = mix(a to 0.5, b to 0.5, name = name)
            assertEquals(name, made.name)
            assertEquals(RoleManager.rolesDir(home).canonicalFile, fixtures.voices(home).first { it.modelId == made.id }.dir.parentFile)
        }
        assertEquals(outside, home.parentFile!!.list()!!.toSet())
        for (bad in listOf("", "   ", "一\n二", "长".repeat(33), "\u200B", "御\u200B姐", "\u202E暮色", "\u200D\u200D")) assertThrows(BlendRefused::class.java) { mix(a to 0.5, b to 0.5, name = bad) }
    }

    @Test fun whatASourceLacksIsLeftOut() {
        val a = fixtures.install(home, "a", seed = 1, rows = 400)
        val plain = fixtures.install(home, "b", seed = 2, fast = false)
        val made = mix(a to 0.2, plain to 0.8)
        assertFalse(made.hasFastDecoder)
        assertTrue("有一个带索引就有索引", made.hasIndex)
        val dir = fixtures.voices(home).first { it.modelId == made.id }.dir
        assertFalse(File(dir, FastDecoder.FILE).exists())
        assertTrue(FastDecoder.find(dir).reason!!.contains("「b」没有快速声码器"))
        assertEquals(400, FaissIvfIndex.vectorCount(File(dir, IndexConvert.FILE_NAME)))
        val without = mix(a to 0.2, plain to 0.8, index = false)
        assertFalse(without.hasIndex)
        assertEquals(0, fixtures.voices(home).first { it.modelId == without.id }.passport!!.indexVectors)
    }

    /** 压缩包里带来的索引，维数可能和模型对不上：只有它一份时也不能原样抄过去、说有索引。 */
    @Test fun anIndexOfTheWrongSizeIsNotPassedOn() {
        val a = fixtures.install(home, "a", seed = 1, rows = 400, fast = false)
        val b = fixtures.install(home, "b", seed = 2, fast = false)
        RandomAccessFile(File(a.dir, IndexConvert.FILE_NAME), "rw").use { it.seek(12); it.write(byteArrayOf(0, 1, 0, 0)) }
        val made = mix(a to 0.5, b to 0.5)
        assertFalse(made.hasIndex)
        assertEquals("说一声，不当没事", 1, made.notes.size)
        assertFalse(File(fixtures.voices(home).first { it.modelId == made.id }.dir, IndexConvert.FILE_NAME).exists())
    }

    @Test fun tiersFollowWhatTheSourcesHave() {
        val both = fixtures.install(home, "both", seed = 1, tiers = listOf("L35", "L55"), fast = false)
        val long = fixtures.install(home, "long", seed = 2, tiers = listOf("L55"), fast = false)
        val short = fixtures.install(home, "short", seed = 3, tiers = listOf("L35"), fast = false)
        fun tiers(made: BlendMade) = fixtures.voices(home).first { it.modelId == made.id }.dir.list()!!.filter { it.endsWith(".onnx") }.map { it.removePrefix(made.id) }.sorted()
        assertEquals("都有的才做", listOf("_stream_b50_qdq.onnx"), tiers(mix(both to 0.5, long to 0.5)))
        assertEquals(listOf("_stream_b50_qdq.onnx", "_stream_qdq.onnx"), tiers(mix(both to 0.5, fixtures.install(home, "two", seed = 4, tiers = listOf("L35", "L55"), fast = false) to 0.5)))
        assertEquals("凑不出共同的就做其中一档", listOf("_stream_qdq.onnx"), tiers(mix(long to 0.5, short to 0.5)))
    }

    @Test fun voicesOfDifferentMakesAreTurnedAwayBeforeAnyWork() {
        val a = fixtures.install(home, "a", seed = 1, fast = false)
        val other = fixtures.install(home, "b", base = "v2_40k", seed = 2, fast = false)
        val before = snapshot()
        val said = assertThrows(BlendRefused::class.java) { mix(a to 0.5, other to 0.5) }.message!!
        assertTrue(said, said.contains("「b」") && said.contains("40 kHz"))
        assertThrows(BlendRefused::class.java) { mix(a to 1.0) }
        assertThrows(BlendRefused::class.java) { mix(a to 0.5, a.copy(passport = null, modelId = "old") to 0.5) }
        assertEquals(before, snapshot())
        assertTrue(probed.isEmpty())
    }
}
