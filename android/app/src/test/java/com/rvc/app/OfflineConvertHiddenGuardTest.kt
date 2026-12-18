package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 零假功能：原生离线转换迁移完成前，总线首页不得露出「音频文件变声」入口与工坊弹窗。
 * 转换器仍是抛错桩时开关必须关闭；工坊代码保留，迁移完成后一行恢复。
 */
class OfflineConvertHiddenGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    private val bus by lazy { src("GlassBusScreen.kt") }

    @Test fun entryStaysHiddenWhileConverterIsAStub() {
        val converter = src("OfflineAudioConverter.kt")
        val convertBody = converter.substringAfter("fun convert(").substringBefore("\n    }\n")
        if (convertBody.contains("throw UnsupportedOperationException(")) {
            assertFalse("转换器仍必然失败，入口不得展示", OfflineConvertFeature.ENTRY_VISIBLE)
        }
    }

    @Test fun busEntryCardIsGatedByTheFeatureFlag() {
        val gate = bus.indexOf("if (OfflineConvertFeature.ENTRY_VISIBLE) {")
        val call = bus.indexOf("OfflineConvertEntryCard(")
        assertTrue("入口卡必须包在开关内", gate >= 0 && call > gate)
        assertEquals("总线页只有一处入口卡调用", 1, Regex("OfflineConvertEntryCard\\(").findAll(bus).count())
        assertFalse("开关与入口卡之间不得提前闭合", bus.substring(gate, call).contains("\n                        }"))
    }

    @Test fun workshopDialogIsGatedToo() {
        assertTrue(bus.contains("if (OfflineConvertFeature.ENTRY_VISIBLE && showOfflineConvert) {"))
        assertEquals("工坊弹窗只有一处调用", 1, Regex("GlassOfflineConvertDialog\\(").findAll(bus).count())
    }

    @Test fun noOtherScreenOpensTheWorkshopAndFlagIsPureJvm() {
        val root = File("src/main/java").let { if (it.exists()) it else File("android/app/src/main/java") }
        val callers = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "GlassOfflineConvert.kt" }
            .filter { f -> f.readText().let { it.contains("OfflineConvertEntryCard(") || it.contains("GlassOfflineConvertDialog(") } }
            .map { it.name }
            .toList()
        assertEquals(listOf("GlassBusScreen.kt"), callers)
        assertFalse("开关保持纯 JVM", Regex("(?m)^\\s*import android\\.").containsMatchIn(src("OfflineConvertFeature.kt")))
    }
}
