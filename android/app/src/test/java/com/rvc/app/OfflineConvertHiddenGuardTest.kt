package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 零假功能：「设置 → 常用」里的入口与工坊页始终受 [OfflineConvertFeature.ENTRY_VISIBLE] 开关控制。
 * v0.9.6 PR 2 起转换器是真实的原生实现、入口开放；若转换器再次退化为抛错桩，开关必须关闭。
 */
class OfflineConvertHiddenGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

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

    /** 关掉开关，工坊不只是少一个按钮：从哪儿都打不开。 */
    @Test fun aSwitchedOffWorkshopCannotBeOpenedFromAnywhere() {
        val without = GlassTab.visible + GlassTab.tools(workshop = false)
        assertFalse(GlassTab.WORKSHOP in without)
        assertTrue("机架不受影响", GlassTab.RACK in without)
        for (seat in GlassTab.visible) {
            val here = GlassTrail(listOf(seat))
            assertEquals("停在原来那一页", here, here.open(GlassTab.WORKSHOP, reachable = without))
            assertEquals(GlassTab.RACK, here.open(GlassTab.RACK, reachable = without).current)
        }
        assertEquals("现在是打得开的", OfflineConvertFeature.ENTRY_VISIBLE, GlassTab.WORKSHOP in GlassTab.reachable)
        assertTrue("入口跟着同一个开关", src("GlassSettingsScreen.kt").contains("if (OfflineConvertFeature.ENTRY_VISIBLE) WorkshopRow(vm, onGoWorkshop)"))
    }

    /** 入口那一行右边的字：在转就报进度，转好了说一声，平时什么都不写。 */
    @Test fun theEntryRowReportsTheRunningConversion() {
        val idle = RvcViewModel.OfflineConvertUiState()
        assertEquals(null, workshopRowValue(idle))
        assertEquals("转换中 0%", workshopRowValue(idle.copy(running = true)))
        assertEquals("转换中 45%", workshopRowValue(idle.copy(running = true, progress = .45f)))
        assertEquals("进度越界也不报 120%", "转换中 100%", workshopRowValue(idle.copy(running = true, progress = 1.2f)))
        assertEquals("失败了不冒充转好", null, workshopRowValue(idle.copy(error = "文件打不开")))
    }

    @Test fun noOtherScreenOpensTheWorkshopAndFlagIsPureJvm() {
        val root = File("src/main/java").let { if (it.exists()) it else File("android/app/src/main/java") }
        val others = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "GlassOfflineConvert.kt" }
            .associate { it.name to it.readText() }
        assertEquals(setOf("GlassAppShell.kt"), others.filterValues { it.contains("GlassOfflineWorkshop(") }.keys)
        assertFalse("开关保持纯 JVM", Regex("(?m)^\\s*import android\\.").containsMatchIn(src("OfflineConvertFeature.kt")))
    }
}
