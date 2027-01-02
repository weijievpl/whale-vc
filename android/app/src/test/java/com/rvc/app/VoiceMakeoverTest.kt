/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** T-237：改名字、换头像，都在真的音色目录上做一遍。只有解码那一步是假的：单测里没有系统的图片解码器。 */
class VoiceMakeoverTest {
    private val files = Files.createTempDirectory("whale-makeover").toFile()
    private val covers = MutableStateFlow(0L)
    private var squeeze: (File) -> ByteArray = { "小图:".toByteArray() + it.readBytes() }
    private val makeover = VoiceMakeover({ files }, covers) { squeeze(it) }

    @After fun clean() {
        files.deleteRecursively()
    }

    private fun voice(id: String, name: String): File = File(RoleManager.rolesDir(files), id).apply {
        mkdirs()
        File(this, "manifest.json").writeText(
            """{"model_id":"$id","name":"$name","generator":"$id.onnx","files":[{"name":"$id.onnx","sha256":"${"ab".repeat(32)}"}],"output_sr":{"$id.onnx":48000},"别人写的":{"留着":[1,2]}}""",
        )
        File(this, "$id.onnx").writeText("weights")
    }

    private fun manifest(dir: File) = JSONObject(File(dir, "manifest.json").readText())
    private fun cover(dir: File) = File(dir, CustomCoverPolicy.FILE_NAME)
    private fun left(dir: File) = dir.list()!!.toSortedSet()

    /** 调音、配方、快照都按编号和模型摘要认音色：这两样不变，就都还在。 */
    @Test fun aNewNameChangesNothingElse() {
        val dir = voice("mira", "Mira_v2_e200")
        val before = manifest(dir)
        val was = left(dir)
        assertNull(makeover.rename("mira", "Mira_v2_e200", "全音域小鲸"))
        val after = manifest(dir)
        assertEquals("全音域小鲸", after.getString("name"))
        assertEquals("除了名字，一个字都没动", before.apply { put("name", "") }.toString(), after.apply { put("name", "") }.toString())
        assertEquals(was, left(dir))
        assertEquals("weights", File(dir, "mira.onnx").readText())
        assertEquals("换名字不算换图片", 0L, covers.value)
    }

    /** 没调过的音色，音调是照名字里的 `_p+12` 来的。 */
    @Test fun thePitchWrittenInTheOldNameStays() {
        voice("hutao", "胡桃_p+12")
        assertEquals(12, PresetStore.resolve(files, "hutao", "胡桃_p+12").key)
        assertNull(makeover.rename("hutao", "胡桃_p+12", "小胡桃"))
        assertEquals("名字里没有了，声音还和原来一样", 12, PresetStore.resolve(files, "hutao", "小胡桃").key)
        voice("plain", "平常")
        assertNull(makeover.rename("plain", "平常", "平常_p-4"))
        assertEquals("新名字里像是写着音调，也不照它变", 0, PresetStore.resolve(files, "plain", "平常_p-4").key)
    }

    /** 存预设的文件名把中文都换成了下划线，「甲」和「乙」是同一个；钉住的音调不能串过去。 */
    @Test fun aKeptPitchBelongsToOneVoiceOnly() {
        voice("甲", "甲_p+12")
        voice("乙", "乙")
        assertNull(makeover.rename("甲", "甲_p+12", "甲"))
        assertEquals(listOf(12, 0), listOf("甲", "乙").map { PresetStore.resolve(files, it, it).key })
        assertEquals("名字里已经没写了，不能再提示「按音色名里写的移调」", "builtin", PresetStore.resolve(files, "甲", "甲").source)
        PresetStore.unpin(files, "甲")
        assertEquals("删掉以后再装一个同名的，从头来", 0, PresetStore.resolve(files, "甲", "甲").key)
    }

    @Test fun aPitchThatCannotBeKeptStopsTheRename() {
        val dir = voice("hutao", "胡桃_p+12")
        File(files, "presets").writeText("存预设的地方被占了")
        assertNotNull(makeover.rename("hutao", "胡桃_p+12", "小胡桃"))
        assertEquals("名字没改，声音也就没变", "胡桃_p+12", manifest(dir).getString("name"))
        assertNull("音调不受影响的名字照样能改", makeover.rename("hutao", "胡桃_p+12", "小胡桃_p+12"))
    }

    @Test fun anOrdinaryNameLeavesNoPresetBehind() {
        voice("mira", "Mira")
        assertNull(makeover.rename("mira", "Mira", "小鲸"))
        assertEquals(emptyList<String>(), File(files, "presets").list().orEmpty().toList())
    }

    @Test fun onlyVoicesOfOurOwnAreTouched() {
        val outside = File(files, "onnx/hutao").apply { mkdirs() }
        File(outside, "manifest.json").writeText("""{"model_id":"hutao","name":"外面的"}""")
        for (id in listOf("disk:hutao", "nobody", "../onnx/hutao", "", ".", "..")) {
            assertEquals(id, VoiceMakeover.ELSEWHERE, makeover.rename(id, "外面的", "新名字"))
            assertEquals(id, VoiceMakeover.ELSEWHERE, makeover.wear(id, byteArrayOf(1)))
            assertNull(id, makeover.bare(id))
        }
        assertEquals("外面的", manifest(outside).getString("name"))
        assertEquals(setOf("manifest.json"), left(outside))
        assertEquals(0L, covers.value)
    }

    /** 页面认的是这个号：换上、去掉都加一，没换成不加。 */
    @Test fun everyChangeOfPictureMovesTheNumberPagesWatch() {
        val dir = voice("mira", "Mira")
        assertNull(makeover.wear("mira", "甲".toByteArray()))
        assertEquals("小图:甲", cover(dir).readText())
        assertEquals(1L, covers.value)
        assertNull(makeover.wear("mira", "乙".toByteArray()))
        assertEquals("小图:乙", cover(dir).readText())
        assertEquals(2L, covers.value)
        assertEquals("页面找得到的就是这一张", cover(dir), RoleAvatar.find(dir))
        assertEquals(true, makeover.bare("mira"))
        assertEquals(3L, covers.value)
        assertNull(RoleAvatar.find(dir))
        assertEquals("本来就没有", false, makeover.bare("mira"))
        assertEquals(3L, covers.value)
        assertEquals("旁边不留半成品", setOf("manifest.json", "mira.onnx"), left(dir))
    }

    @Test fun aPictureThatFailsLeavesTheOldOne() {
        val dir = voice("mira", "Mira")
        assertNull(makeover.wear("mira", "原来的".toByteArray()))
        val was = left(dir)
        squeeze = { throw IllegalArgumentException("图片过于细长（9000×10），请先裁剪一下") }
        assertEquals("图片过于细长（9000×10），请先裁剪一下", makeover.wear("mira", "新的".toByteArray()))
        squeeze = { throw IllegalStateException("/data/user/0/secret") }
        val said = makeover.wear("mira", "新的".toByteArray())
        assertNotNull(said)
        assertFalse("不把里面的原话给对方", "secret" in said.orEmpty())
        assertEquals("小图:原来的", cover(dir).readText())
        assertEquals("没换成，页面不用重新读", 1L, covers.value)
        assertEquals(was, left(dir))
    }
}
