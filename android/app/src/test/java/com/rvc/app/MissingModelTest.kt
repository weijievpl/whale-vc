/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.nativeengine.NativeModelStore
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：缺基础模型时说清缺哪个文件，能一键下，也能从手机里选。 */
class MissingModelTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun status(hubert: Boolean, rmvpe: Boolean) = RvcViewModel.BaseModelStatus(hubert, rmvpe, fcpeReady = false, vadReady = false)

    @Test fun onlyWhatIsReallyMissingIsListed() {
        assertEquals("变声必须有的就这两个", listOf("hubert.onnx", "rmvpe.onnx"), MissingModels.required.map { it.targetName })
        assertEquals(MissingModels.required, MissingModels.missing(status(hubert = false, rmvpe = false)))
        assertEquals(listOf(NativeBaseModels.Kind.RMVPE), MissingModels.missing(status(hubert = true, rmvpe = false)))
        assertEquals(listOf(NativeBaseModels.Kind.HUBERT), MissingModels.missing(status(hubert = false, rmvpe = true)))
        assertTrue("可选的模型没装不算缺", MissingModels.missing(status(hubert = true, rmvpe = true)).isEmpty())
    }

    @Test fun theWordsNameTheSizeAndNeverRelyOnColourAlone() {
        assertEquals("还缺 2 个基础模型", MissingModels.title(2))
        assertEquals("基础模型齐了", MissingModels.title(0))
        assertTrue(MissingModels.message(MissingModels.required).contains("约 212 MB"))
        assertTrue(MissingModels.message(listOf(NativeBaseModels.Kind.RMVPE)).contains("约 95 MB"))
        for (kind in MissingModels.required) {
            assertTrue("看不出红色的人也读得到", MissingModels.note(kind, ready = false).startsWith("缺少"))
            assertFalse(MissingModels.note(kind, ready = true).contains("缺少"))
            assertTrue("弹窗和设置页说同一句", MissingModels.note(kind, ready = false).contains(MissingModels.use(kind)))
        }
    }

    @Test fun startingWithoutThemOpensTheDialogEverywhere() {
        val start = src("RvcViewModel.kt").substringAfter("if (missingBase.isNotEmpty()) {").substringBefore("\n            }\n")
        assertTrue("不留半启动状态", start.contains("_halActive.value = false") && start.trimEnd().endsWith("return@launch"))
        assertTrue("状态先刷新，弹窗里的红字才对得上", start.indexOf("refreshBaseModelStatus()") in 0 until start.indexOf("_missingModelPrompt.value = true"))
        assertTrue("挂在外壳上：从磁贴、灵动岛启动也看得到", src("GlassAppShell.kt").contains("        MissingModelDialog(vm)\n"))
    }

    @Test fun theDialogMarksDownloadsImportsAndThenStarts() {
        val source = src("MissingModelDialog.kt")
        val dialog = source.substringAfter("internal fun MissingModelDialog(").substringBefore("\n}\n")
        assertTrue("选文件回来时弹窗可能已重建，登记要在提前返回之前", dialog.indexOf("rememberLauncherForActivityResult(") in 0 until dialog.indexOf("if (!asked) return"))
        assertTrue(dialog.contains("vm.importBaseModel(uri, importing)") && dialog.contains("vm.downloadAllRequiredBaseModels()"))
        val ready = dialog.substringAfter("WhaleDialogAction(\"开始变声\") {").substringBefore("}")
        assertTrue("补齐后就地开始", ready.indexOf("vm.dismissMissingModelPrompt()") in 0 until ready.indexOf("vm.setHalActive(true)"))
        val row = source.substringAfter("private fun MissingModelRow(").substringBefore("\n}\n")
        assertTrue("缺的文件名标红", row.contains("color = if (ready) GlassPalette.Ink else GlassPalette.DangerInk,"))
        assertTrue("并且加粗", row.contains("fontWeight = FontWeight(if (ready) WhaleGroupPolicy.WEIGHT_REGULAR else 700),"))
        assertTrue("已经在的不用再导", row.substringAfter("if (ready) {").substringBefore("} else {").contains("WhaleStatusTag(\"已就绪\", WhaleTone.OK)"))
    }

    /** 两个文件都是合法的 ONNX，装反了要到开始变声才报错；大小各不相同，选的时候就能认出来。 */
    @Test fun aFileMeantForAnotherSlotIsTurnedAway() {
        val sizes = NativeBaseModels.Kind.entries.map { it.size }
        assertEquals("四个大小各不相同，才认得出来", sizes.size, sizes.toSet().size)
        val root = File(System.getProperty("java.io.tmpdir"), "wrong-slot-${System.nanoTime()}").apply { mkdirs() }
        try {
            val vad = ByteArray(NativeBaseModels.Kind.SILERO_VAD.size.toInt())
            val error = assertThrows(IllegalArgumentException::class.java) {
                NativeBaseModels.installFromStream(root, NativeBaseModels.Kind.HUBERT, ByteArrayInputStream(vad))
            }
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("选的是 silero_vad_16k_op15.onnx"))
            assertTrue("什么都没装进去", NativeModelStore.nativeModelsDir(root).listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
