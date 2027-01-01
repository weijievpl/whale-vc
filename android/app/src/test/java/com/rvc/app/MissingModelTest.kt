/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.F0Choice
import com.rvc.app.nativeengine.F0Core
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
    private fun status(hubert: Boolean, rmvpe: Boolean, fcpe: Boolean = false, astra: Boolean = false, bigCores: Int = 6, asked: F0Core? = null): RvcViewModel.BaseModelStatus {
        val ready = setOfNotNull(F0Core.RMVPE.takeIf { rmvpe }, F0Core.FCPE.takeIf { fcpe }, F0Core.ASTRA.takeIf { astra })
        return RvcViewModel.BaseModelStatus(hubert, vadReady = false, pitchReady = ready, pitch = F0Choice.plan(asked, bigCores, ready))
    }
    private val required = MissingModels.required(status(hubert = false, rmvpe = false))

    @Test fun onlyWhatIsReallyMissingIsListed() {
        assertEquals("变声必须有的就这两个", listOf("hubert.onnx", "rmvpe.onnx"), required.map { it.targetName })
        assertEquals(required, MissingModels.missing(status(hubert = false, rmvpe = false)))
        assertEquals(listOf(NativeBaseModels.Kind.RMVPE), MissingModels.missing(status(hubert = true, rmvpe = false)))
        assertEquals(listOf(NativeBaseModels.Kind.HUBERT), MissingModels.missing(status(hubert = false, rmvpe = true)))
        assertTrue("可选的模型没装不算缺", MissingModels.missing(status(hubert = true, rmvpe = true)).isEmpty())
    }

    /** T-187：两个大核的手机，识别音高的那个换成 15 MB 的 FCPE；已经有 RMVPE 的老用户不会突然又「缺文件」。 */
    @Test fun aTwoCorePhoneNeedsTheSmallPitchFileInstead() {
        val fresh = status(hubert = false, rmvpe = false, bigCores = 2)
        assertEquals(listOf(NativeBaseModels.Kind.HUBERT, NativeBaseModels.Kind.FCPE), MissingModels.missing(fresh))
        assertTrue(MissingModels.message(MissingModels.required(fresh)).contains("约 132 MB"))
        assertEquals("RMVPE 挪到可选里，随时能下", listOf(NativeBaseModels.Kind.RMVPE, NativeBaseModels.Kind.SILERO_VAD, NativeBaseModels.Kind.ASTRAF0, NativeBaseModels.Kind.OWNER_VOICE, NativeBaseModels.Kind.STREAM_EAR), MissingModels.optional(fresh))
        assertTrue("老用户升级上来：不用再下", MissingModels.missing(status(hubert = true, rmvpe = true, bigCores = 2)).isEmpty())
        assertTrue(MissingModels.missing(status(hubert = true, rmvpe = false, fcpe = true, bigCores = 2)).isEmpty())
        assertTrue("T-218：有一个能用的就能开始", MissingModels.missing(status(hubert = true, rmvpe = false, fcpe = true)).isEmpty())
        assertTrue("点名要 AstraF0 却没装：先用手里的，不拦着", MissingModels.missing(status(hubert = true, rmvpe = true, asked = F0Core.ASTRA)).isEmpty())
        assertEquals("一个都没有，才要点名的那个", listOf(NativeBaseModels.Kind.ASTRAF0), MissingModels.missing(status(hubert = true, rmvpe = false, asked = F0Core.ASTRA)))
        for (asked in listOf(null) + F0Core.entries) for (rmvpe in listOf(true, false)) for (fcpe in listOf(true, false)) for (astra in listOf(true, false)) {
            val now = status(hubert = true, rmvpe = rmvpe, fcpe = fcpe, astra = astra, asked = asked)
            assertEquals("每个文件在设置里都有一处、只有一处", NativeBaseModels.Kind.entries.toSet(), (MissingModels.required(now) + MissingModels.optional(now)).toSet())
            assertEquals(NativeBaseModels.Kind.entries.size, MissingModels.required(now).size + MissingModels.optional(now).size)
        }
    }

    /** T-228：流式耳朵有三种样子。自己导入的看得出来，随时能换成官方的；别的模型没有这一说。 */
    @Test fun anEarYouBroughtYourselfIsLabelledAndCanBeSwappedForTheOfficialOne() {
        val ear = NativeBaseModels.Kind.STREAM_EAR
        val none = status(hubert = true, rmvpe = true)
        fun row(status: RvcViewModel.BaseModelStatus, kind: NativeBaseModels.Kind) = MissingModels.tag(status, kind) to MissingModels.offer(status, kind)
        assertEquals("待获取" to "下载", row(none, ear))
        assertEquals("已就绪" to null, row(none.copy(earReady = true), ear))
        assertEquals("自己导入" to "换成官方", row(none.copy(earReady = true, earOwn = true), ear))
        assertEquals("文件都没有，就谈不上是谁的", "待获取" to "下载", row(none.copy(earOwn = true), ear))
        for (kind in NativeBaseModels.Kind.entries - ear) {
            val now = none.copy(earReady = true, earOwn = true)
            assertEquals("$kind", if (MissingModels.ready(now, kind)) "已就绪" to null else "待获取" to "下载", row(now, kind))
        }
    }

    /** 还在试验，没在真机上听过：不算必备，一键下载不带上它；没下载也能选，只是照旧用原来的。 */
    @Test fun theNewEarIsNeverRequiredOrFetchedOnItsOwn() {
        for (hubert in listOf(true, false)) for (rmvpe in listOf(true, false)) {
            val now = status(hubert, rmvpe)
            assertFalse(NativeBaseModels.Kind.STREAM_EAR in MissingModels.required(now))
            assertFalse(NativeBaseModels.Kind.STREAM_EAR in MissingModels.missing(now))
        }
        assertEquals(117L, MissingModels.megabytes(listOf(NativeBaseModels.Kind.STREAM_EAR)))
        assertEquals("没选过就是关", com.rvc.app.nativeengine.StreamEarMode.OFF, com.rvc.app.nativeengine.StreamEarMode.of(null))
        val (without, with) = SettingChoices.streamEar(false) to SettingChoices.streamEar(true)
        assertEquals("有没有模型，能选的都一样", without.map { it.value to it.label }, with.map { it.value to it.label })
        assertEquals(com.rvc.app.nativeengine.StreamEarMode.entries.map { it.key }, with.map { it.value })
        for ((a, b) in without.zip(with)) assertTrue("${a.label}：没有模型时说的不一样", a.note != b.note)
    }

    @Test fun theWordsNameTheSizeAndNeverRelyOnColourAlone() {
        assertEquals("还缺 2 个必备文件", MissingModels.title(2))
        assertEquals("必备文件齐了", MissingModels.title(0))
        assertTrue(MissingModels.message(required).contains("约 212 MB"))
        assertTrue(MissingModels.message(listOf(NativeBaseModels.Kind.RMVPE)).contains("约 95 MB"))
        for (kind in required) {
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
        assertEquals("大小各不相同，才认得出来", sizes.size, sizes.toSet().size)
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
