package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 零假功能：入口卡与工坊弹窗始终包在 [OfflineConvertFeature.ENTRY_VISIBLE] 开关内。
 * v0.9.6 PR 2 起转换器是真实的原生实现、入口开放；若转换器再次退化为抛错桩，开关必须关闭。
 */
class OfflineConvertHiddenGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    private val bus by lazy { src("GlassBusScreen.kt") }

    @Test fun entryVisibleOnlyWhileConverterIsReal() {
        val converter = src("OfflineAudioConverter.kt")
        val convertBody = converter.substringAfter("fun convert(").substringBefore("private fun writeAligned(")
        val stub = convertBody.contains("throw UnsupportedOperationException(")
        if (stub) assertFalse("转换器仍必然失败，入口不得展示", OfflineConvertFeature.ENTRY_VISIBLE)
        assertFalse("PR 2：转换器已迁移到原生引擎，不得退回抛错桩", stub)
        assertTrue("真实转换：自有原生引擎", convertBody.contains("NativeRvcEngine("))
        assertTrue("真实转换：边算边写 WAV（先写临时文件，复审 #6 原子发布）", convertBody.contains("WavPcm16Writer(tmp)") && convertBody.contains("publishAtomically(tmp, outFile)"))
        assertTrue(OfflineConvertFeature.ENTRY_VISIBLE)
    }

    @Test fun busEntryCardIsGatedByTheFeatureFlag() {
        val gate = bus.indexOf("if (OfflineConvertFeature.ENTRY_VISIBLE) {")
        val call = bus.indexOf("OfflineConvertEntryCard(")
        assertTrue("入口卡必须包在开关内", gate >= 0 && call > gate)
        assertEquals("总线页只有一处入口卡调用", 1, Regex("OfflineConvertEntryCard\\(").findAll(bus).count())
        assertFalse("开关与入口卡之间不得提前闭合", bus.substring(gate, call).contains("\n                        }"))
    }

    @Test fun workshopTabAndContentAreGatedToo() {
        val shell = src("GlassAppShell.kt")
        assertTrue(shell.contains("val visible = entries.filter { it != WORKSHOP || OfflineConvertFeature.ENTRY_VISIBLE }"))
        assertTrue(shell.contains("val tabs = GlassTab.visible"))
        assertTrue(shell.contains("if (OfflineConvertFeature.ENTRY_VISIBLE) selectTab(tabs.indexOf(GlassTab.WORKSHOP))"))
        val guard = "GlassTab.WORKSHOP -> if (OfflineConvertFeature.ENTRY_VISIBLE) {"
        assertTrue(shell.contains(guard))
        val content = shell.substringAfter(guard).trimStart()
        assertTrue(content.startsWith("GlassOfflineWorkshop("))
        assertEquals(1, Regex("GlassOfflineWorkshop\\(").findAll(shell).count())
        assertTrue(bus.contains("onClick = onGoWorkshop"))
    }

    @Test fun noOtherScreenOpensTheWorkshopAndFlagIsPureJvm() {
        val root = File("src/main/java").let { if (it.exists()) it else File("android/app/src/main/java") }
        val callers = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "GlassOfflineConvert.kt" }
            .filter { f -> f.readText().let { it.contains("OfflineConvertEntryCard(") || it.contains("GlassOfflineWorkshop(") || it.contains("GlassOfflineConvertDialog(") } }
            .map { it.name }.sorted()
            .toList()
        assertEquals(listOf("GlassAppShell.kt", "GlassBusScreen.kt"), callers)
        assertFalse(bus.contains("GlassOfflineConvertDialog("))
        assertFalse(bus.contains("GlassOfflineWorkshop("))
        assertFalse("开关保持纯 JVM", Regex("(?m)^\\s*import android\\.").containsMatchIn(src("OfflineConvertFeature.kt")))
    }
}
