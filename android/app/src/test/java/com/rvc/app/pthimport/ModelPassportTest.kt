/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.BusHomeCopy
import com.rvc.app.RoleInfo
import com.rvc.app.RoleManager
import com.rvc.app.VoiceDial
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T-133：模型的体检结果——文件里读到什么就写什么，不起作用的参数直接说不起作用。 */
class ModelPassportTest {
    private val plain = PthImport.Info("v2", 48_000, 1, emptyList())
    private val full = ModelPassport("v2", 48_000, speakers = 1, embedder = "contentvec", indexVectors = 10_000)

    private fun src(name: String): String =
        listOf(File("src/main/java/com/rvc/app", name), File("android/app/src/main/java/com/rvc/app", name)).first { it.isFile }.readText().replace("\r\n", "\n")

    private fun indexBytes(vectors: Int): ByteArray =
        ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).put("ATRIIDX1".toByteArray()).putInt(1).putInt(256).putInt(vectors).array()

    // ---- 写什么 ----

    @Test fun oneLineNamesTheStructure() {
        assertEquals("RVC v2 · 48 kHz · 有音高 · HiFi-GAN", ModelPassport.of(plain).brief())
        assertEquals("RVC v1 · 40 kHz · 没有音高 · HiFi-GAN", ModelPassport.of(plain.copy(version = "v1", sr = 40_000, f0 = 0)).brief())
        assertEquals("RVC v2 · 32 kHz · 有音高 · MRF HiFi-GAN", ModelPassport.of(plain.copy(sr = 32_000, vocoder = PthTraits.MRF_VOCODER)).brief())
    }

    @Test fun theVerdictNamesEveryParameterThatDoesNothing() {
        assertEquals("可以正常使用，全部参数都起作用", full.verdict())
        assertEquals("可以正常使用，移调对它不起作用", full.copy(pitched = false).verdict())
        assertEquals("可以正常使用，音色度、辅音保护对它不起作用", full.copy(indexVectors = 0).verdict())
        assertEquals("读不出来的索引等于没有", "可以正常使用，移调、音色度、辅音保护对它不起作用", full.copy(pitched = false, indexVectors = -1).verdict())
    }

    @Test fun rowsRepeatTheFileAndAdmitWhatItLeavesOut() {
        fun rows(p: ModelPassport) = p.rows().associate { it.label to it.value }
        assertEquals(
            mapOf("版本" to "RVC v2", "训练采样率" to "48 kHz", "音高" to "有", "声码器" to "HiFi-GAN", "说话人" to "1 个", "特征模型" to "ContentVec", "索引文件" to "10,000 条"),
            rows(full),
        )
        val quiet = rows(ModelPassport("v1", 32_000, pitched = false, vocoder = PthTraits.MRF_VOCODER, embedder = null))
        assertEquals("没写明的不猜", listOf("没写明", "没写明"), listOf("说话人", "特征模型").map(quiet::getValue))
        assertEquals(listOf("没有", "MRF HiFi-GAN", "没有"), listOf("音高", "声码器", "索引文件").map(quiet::getValue))
        fun note(p: ModelPassport, label: String) = p.rows().single { it.label == label }.note.orEmpty()
        assertTrue(note(full.copy(version = "v1"), "版本").contains("256 维") && note(full, "版本").contains("768 维"))
        assertEquals("只有一个人就不用说选谁", "", note(full, "说话人"))
        assertEquals("固定用第 1 个", note(full.copy(speakers = 3), "说话人"))
        assertEquals("custom", rows(full.copy(embedder = "custom")).getValue("特征模型"))
        assertTrue(note(full.copy(embedder = "custom"), "特征模型").contains("咬字可能不清楚"))
        assertEquals("读不出来", rows(full.copy(indexVectors = -1)).getValue("索引文件"))
    }

    @Test fun trainedVoicesAreCountedOnlyWhenTheFileTells() {
        assertEquals("Applio 写了几个就是几个", 2, PthTraits.trained(2, 109))
        assertEquals("RVC 的表不管几个人都是 109 行", 0, PthTraits.trained(null, 109))
        assertEquals("没写但表里只有这几行", listOf(1, 4), listOf(1, 4).map { PthTraits.trained(null, it) })
        assertEquals("写着 0 等于没写", 0, PthTraits.trained(0, 109))
        assertEquals(0, PthTraits.trained(null, 0))
    }

    // ---- 记下来，再读回来 ----

    @Test fun anImportedVoiceKeepsItsPassport() {
        val filesDir = createTempDirectory("passport").toFile()
        try {
            val roles = RoleManager.rolesDir(filesDir)
            val stage = File(roles, ".pth-stage-solo").apply { mkdirs() }
            val std = File(stage, "solo_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val index = File(stage, "solo_stream_index.bin").apply { writeBytes(indexBytes(1234)) }
            val info = PthImport.Info("v1", 40_000, 0, emptyList(), PthTraits.MRF_VOCODER, "contentvec", speakers = 109, trained = 2)
            assertEquals("solo", RoleManager.registerImportedRole(filesDir, "solo", std, null, index, info.sr, info.version, true, info = info))
            fun scanned(): RoleInfo {
                val out = LinkedHashMap<String, RoleInfo>()
                RoleManager.scanPackagedRoles(roles, out) { why -> fail(why) }
                return out.getValue("solo")
            }
            val expected = ModelPassport("v1", 40_000, pitched = false, vocoder = PthTraits.MRF_VOCODER, speakers = 2, embedder = "contentvec", indexVectors = 1234)
            assertEquals(expected, scanned().passport)
            assertEquals("和导入时看到的是同一份，只多了索引", expected, ModelPassport.of(info).copy(indexVectors = 1234))
            assertTrue(RoleManager.renameRole(filesDir, "solo", "新名字"))
            assertEquals("改名不丢记录", "新名字" to expected, scanned().let { it.name to it.passport })
            File(roles, "solo/solo_stream_index.bin").writeBytes(byteArrayOf(1, 2, 3))
            assertEquals("索引坏了照实说", -1, scanned().passport?.indexVectors)
            assertFalse(scanned().indexed)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun anIndexThatWasNotUsedIsExplainedOnTheCard() {
        val filesDir = createTempDirectory("passport").toFile()
        try {
            val roles = RoleManager.rolesDir(filesDir)
            val std = File(File(roles, ".pth-stage-solo").apply { mkdirs() }, "solo_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val reason = checkNotNull(IndexConvert.mismatch(256, 9, 768))
            RoleManager.registerImportedRole(filesDir, "solo", std, null, null, 48_000, "v2", true, info = plain, indexNote = reason)
            val out = LinkedHashMap<String, RoleInfo>()
            RoleManager.scanPackagedRoles(roles, out) { why -> fail(why) }
            val row = checkNotNull(out.getValue("solo").passport).rows().single { it.label == "索引文件" }
            assertEquals(listOf("没用上", reason), listOf(row.value, row.note))
        } finally {
            filesDir.deleteRecursively()
        }
        fun row(p: ModelPassport) = p.rows().single { it.label == "索引文件" }.value
        assertEquals("没带索引和没用上是两回事", "没有", row(full.copy(indexVectors = 0)))
        assertEquals("有索引时不显示旧原因", "10,000 条", row(full.copy(indexNote = "旧原因")))
        assertEquals("过长的原因截断，不撑大清单文件", 120, ModelPassport.record(plain, "长".repeat(500)).getString("index_note").length)
    }

    /** 结构参数平时不摆出来，但影响使用的问题一定要说；没有问题就一句都不说。 */
    @Test fun problemsAreToldWithoutTheTechnicalSheet() {
        val good = full.copy(indexVectors = 10_000, embedder = "contentvec", recorded = true)
        assertEquals(emptyList<String>(), good.caveats())
        assertEquals("没写明特征模型不算问题", emptyList<String>(), good.copy(embedder = null).caveats())
        assertEquals("写法不同也认得出来", emptyList<String>(), good.copy(embedder = "ContentVec-Base").caveats())
        assertEquals(listOf("训练时用的不是常见的特征模型，咬字可能不清楚"), good.copy(embedder = "chinese-hubert-large").caveats())
        assertEquals(listOf("没有索引文件，导入时选上 .index 才有音色度可调"), good.copy(indexVectors = 0).caveats())
        assertEquals("带了却没用上，说的是原因，不再说一遍没有", listOf("索引文件没用上：对不上"), good.copy(indexVectors = 0, indexNote = "对不上").caveats())
        assertEquals(listOf("索引文件读不出来，删除后重新导入可以修复"), good.copy(indexVectors = -1).caveats())
        assertEquals("有索引时旧原因作废", emptyList<String>(), good.copy(indexNote = "旧原因").caveats())
    }

    @Test fun voicesWithoutARecordShowOnlyWhatIsCertain() {
        val dir = File(".")
        fun manifest(sr: Int = 32_000, version: Any = 2) = JSONObject().put("runtime", "stream-qdq").put("rvc_version", version).put("sr", sr)
        val old = checkNotNull(ModelPassport.read(manifest(), dir))
        assertEquals(ModelPassport("v2", 32_000, recorded = false), old)
        assertEquals("版本写成 v2 或 2 是一回事", old, ModelPassport.read(manifest(version = "v2"), dir))
        assertEquals("说话人和特征模型不列", listOf("版本", "训练采样率", "音高", "声码器", "索引文件"), old.rows().map { it.label })
        assertEquals("声明了索引却没有文件", -1, ModelPassport.read(manifest().put("index", "gone.bin"), dir)?.indexVectors)
        assertEquals("不去角色目录外面读", -1, ModelPassport.read(manifest().put("index", "../secret.bin"), dir)?.indexVectors)
        assertNull("旧格式的角色没有体检结果", ModelPassport.read(JSONObject().put("sr", 48_000), dir))
        assertNull(ModelPassport.read(manifest(sr = 44_100), dir))
        assertNull(ModelPassport.read(manifest(version = "v3"), dir))
    }

    // ---- 用不上的参数 ----

    @Test fun parametersThatDoNothingSayWhy() {
        fun voice(p: ModelPassport?) = RoleInfo("a", "a", File("a"), p)
        val external = voice(null)
        assertTrue("外部目录的模型不下结论", external.pitched && external.indexed)
        for (dial in VoiceDial.entries) {
            assertNull(dial.idleReason(null))
            assertNull(dial.idleReason(external))
            assertNull(dial.idleReason(voice(full)))
        }
        val bare = voice(full.copy(pitched = false, indexVectors = 0))
        assertEquals(listOf("这个音色没有音高", "没有索引文件"), VoiceDial.entries.map { it.idleReason(bare) })
        assertEquals("音量比 80%", BusHomeCopy.paramsLine(null, null, .8f))
        assertEquals("音调 +2 · 音量比 80%", BusHomeCopy.paramsLine(2, null, .8f))
    }

    @Test fun screensNeverPretendAnIdleParameterWorks() {
        val sheet = src("GlassModelLibrary.kt").substringAfter("internal fun VoiceParamsSheet(").substringBefore("internal fun ImportChooserDialog(")
        val pitch = sheet.substringAfter("if (voice?.pitched != false) {").substringBefore("WhaleParamLine(\"共振峰\"")
        assertTrue(pitch.substringBefore("} else {").contains("vm.setDebugKey("))
        assertTrue(pitch.substringAfter("} else {").contains("WhaleParamLine(\"音调\", IDLE_PARAM") && !pitch.substringAfter("} else {").contains("WhaleSlider("))
        // T-133：共振峰和音量比作用在合成好的声音上，对哪种模型都有效，不跟着上面两组一起收起。
        val always = sheet.substringAfter("WhaleParamLine(\"共振峰\"").substringBefore("if (voice?.indexed != false) {")
        assertTrue(always.contains("vm.setDebugFormant(") && always.contains("vm.setDebugRms(") && !always.contains("IDLE_PARAM"))
        val index = sheet.substringAfter("if (voice?.indexed != false) {")
        assertTrue(index.substringBefore("} else {").contains("vm.setDebugIdx(") && index.substringBefore("} else {").contains("vm.setDebugProt("))
        assertFalse(index.substringAfter("} else {").contains("WhaleSlider("))
        assertTrue("首页滑杆不给拖", src("BusHomeCards.kt").contains("val enabled = hasVoice && idle == null"))

        val vm = src("RvcViewModel.kt")
        fun body(start: String) = vm.substringAfter(start).substringBefore("\n    }\n")
        for (entry in listOf("fun applyTargetRange(", "fun applyProfileFitToCurrentModel(")) assertTrue(entry, body(entry).contains("refusePitchless()"))
        val scene = body("fun applyGuideScene(").substringAfter("if (!pitched(_currentRoleId.value)) {").substringBefore("\n        }\n")
        assertTrue(scene.contains("RackGuidePolicy.explainPitchless(scene)") && !scene.contains("setDebugKey("))
        assertTrue("换到它时不报「已自动移调」", body("private fun restoreParams(").contains(".takeIf { pitched }"))
    }

    @Test fun theFactsSayWhatTheFileSaysAndTheProblemsOnlyWhatIsWrong() {
        assertEquals(listOf("RVC v2", "48 kHz", "有索引", "可以移调"), full.facts())
        assertEquals(listOf("RVC v1", "40 kHz", "没有索引", "不能移调"), ModelPassport("v1", 40_000, pitched = false).facts())
        assertEquals("索引没用上", full.copy(indexVectors = 0, indexNote = "是另一个音色的").facts()[2])
        assertEquals("索引读不出来", full.copy(indexVectors = -1).facts()[2])
        assertEquals("本来就没带索引，不算出了问题", emptyList<String>(), full.copy(indexVectors = 0).problems())
        assertEquals(listOf("索引文件没用上：是另一个音色的"), full.copy(indexVectors = 0, indexNote = "是另一个音色的").problems())
        assertEquals("索引的事说过了，不再说一遍", emptyList<String>(), full.copy(indexVectors = 0, indexNote = "是另一个音色的").problems(index = false))
        assertEquals(listOf("训练时用的不是常见的特征模型，咬字可能不清楚"), full.copy(embedder = "custom").problems(index = false))
    }

    @Test fun theCardOpensFromTheMenu() {
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("onShowPassport = { passportOf = role },"))
        val menu = src("GlassModelLibrary.kt").substringAfter("internal fun RoleCardMenuDialog(")
        assertTrue("没有记录就没有这个按钮", menu.substringAfter("if (role.passport != null) {").trimStart().startsWith("WhaleButton(\"体检结果\""))
        val convert = src("pthimport/PthConvert.kt")
        assertTrue("过了准入检查才报体检结果", convert.indexOf("checkAdmissible(info)") in 0 until convert.indexOf("体检完成："))
    }
}
