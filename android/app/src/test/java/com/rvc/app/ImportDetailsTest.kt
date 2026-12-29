/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ImportDetails.Checked
import com.rvc.app.pthimport.FastDecoder
import com.rvc.app.pthimport.ModelPassport
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-198：导入卡的「查看详情」点开有真东西；没有可写的，就连那一行都不出现。 */
class ImportDetailsTest {
    @get:Rule val folder = TemporaryFolder()
    private val full = ModelPassport("v2", 40_000, speakers = 1, embedder = "contentvec", indexVectors = 12_345)
    private val ready = Checked(slow = null)

    private fun rows(
        passport: ModelPassport?, checked: Checked? = ready, from: ImportFrom = ImportFrom.LOCAL, file: String? = "yu01.pth", repo: ImportRepo? = null,
    ) = ImportDetails.rows(
        ImportCard.Voice(RoleInfo("yu01", "yu01", File("roles/yu01"), passport), null, file),
        ImportDone("导入1", from, ImportTally(), "", repo = repo), checked,
    )

    private fun List<ModelPassport.Row>.at(label: String) = single { it.label == label }

    @Test fun aHealthyVoiceShowsWhatWasReallyRead() {
        val said = rows(full).associate { it.label to (it.value to it.note.orEmpty()) }
        assertEquals(listOf("版本", "训练采样率", "索引文件", "快速声码器", "音调", "来源"), said.keys.toList())
        assertEquals("RVC v2" to "768 维特征", said["版本"])
        assertEquals("40 kHz", said.getValue("训练采样率").first)
        assertTrue(said.getValue("训练采样率").second.contains("每秒 100 帧"))
        assertEquals("12,345 条" to "每条 768 维", said["索引文件"])
        assertEquals("已就绪", said.getValue("快速声码器").first)
        assertEquals("上下各 24 个半音", said.getValue("音调").first)
        assertEquals("手机里的文件" to "yu01.pth", said["来源"])
    }

    @Test fun whateverIsMissingComesWithItsReason() {
        val slow = rows(full, Checked(FastDecoder.OLD_VOICE)).at("快速声码器")
        assertEquals("暂用常规路线" to FastDecoder.OLD_VOICE, slow.value to slow.note)
        assertEquals("还没翻完不能先说就绪", "正在看…", rows(full, checked = null).at("快速声码器").value)
        assertEquals("没有", rows(full.copy(indexVectors = 0)).at("索引文件").value)
        val unused = rows(full.copy(indexVectors = 0, indexNote = "是另一个音色的")).at("索引文件")
        assertEquals("没用上" to "是另一个音色的", unused.value to unused.note)
        assertEquals("读不出来", rows(full.copy(indexVectors = -1)).at("索引文件").value)
        assertEquals("不能移调", rows(full.copy(pitched = false)).at("音调").value)
        assertEquals("3 个", rows(full.copy(speakers = 3)).at("说话人").value)
        assertEquals("每条 256 维", rows(full.copy(version = "v1")).at("索引文件").note)
        val gone = rows(full, Checked(null, listOf("标准档模型", "索引文件"))).at("缺的文件")
        assertEquals("2 个" to "标准档模型、索引文件", gone.value to gone.note)
    }

    /** 旧格式的包没有体检记录，文件也齐：没什么可写，「查看详情」不摆出来；光知道从哪来的不算。 */
    @Test fun nothingToSayMeansNoRowAtAll() {
        assertEquals(emptyList<ModelPassport.Row>(), rows(null, checked = null))
        assertEquals(emptyList<ModelPassport.Row>(), rows(null, Checked(FastDecoder.OLD_VOICE)))
        assertEquals("缺了文件就要说", listOf("缺的文件", "来源"), rows(null, Checked(FastDecoder.OLD_VOICE, listOf("rmvpe.onnx"))).map { it.label })
    }

    @Test fun theSourceIsTheRealFileAndRepository() {
        fun source(from: ImportFrom, file: String?, repo: ImportRepo? = null) = rows(full, ready, from, file, repo).at("来源").let { it.value to it.note }
        val card = ModelScopeCatalog.ModelCard(
            "someone/voices", "voices", "someone", null, null, null, null, emptyList(), null,
            modelUrl = "https://huggingface.co/someone/voices", source = CommunitySource.HUGGINGFACE,
        )
        assertEquals("HuggingFace" to "someone/voices · yu01.pth", source(ImportFrom.COMMUNITY, "yu01.pth", ImportRepo.of(card)))
        assertEquals("社区" to null, source(ImportFrom.COMMUNITY, null))
        assertEquals("手机里的文件" to null, source(ImportFrom.LOCAL, " "))
        assertEquals("试机音色" to null, source(ImportFrom.BUILTIN, null))
    }

    @Test fun lookingReadsTheVoiceFolder() {
        val dir = folder.newFolder()
        File(dir, "manifest.json").writeText("""{"runtime":"stream-qdq","generator":"a.onnx","index":"a.bin"}""")
        File(dir, "a.onnx").writeText("模型")
        File(dir, FastDecoder.NOTE).writeText("没有音高的模型只能用原来的引擎")
        assertEquals("导入时记下的原因照原样说，缺的文件点名", Checked("没有音高的模型只能用原来的引擎", listOf("索引文件")), ImportDetails.check(dir, half = true))
        File(dir, FastDecoder.NOTE).writeText("java.lang.IllegalStateException: rc=-2")
        assertTrue("程序的原话不摆给人看", PlainWords.isPlain(ImportDetails.check(dir, half = true).slow.orEmpty()))
        File(dir, "a.bin").writeText("索引")
        assertEquals("芯片算不了，就不劝人重新导入", Checked(FastDecoder.NO_HALF), ImportDetails.check(dir, half = false))
        assertFalse(File(dir, FastDecoder.FILE).exists())
    }
}
