/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去 AI 味 G5：可点项统一有清晰的动作语义 / 尾部箭头；错峰入场动画只在冷启动首屏播放一次。 */
class AffordanceEntranceTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")

    @Test
    fun entranceAnimationPlaysOnlyInTheColdStartWindow() {
        EntrancePolicy.resetForTest()
        assertTrue("冷启动首屏播放", EntrancePolicy.shouldAnimate(10_000L, reduceMotion = false))
        assertTrue(EntrancePolicy.shouldAnimate(10_000L + EntrancePolicy.COLD_START_WINDOW_MS, reduceMotion = false))
        assertFalse("之后切 Tab 零延迟直出", EntrancePolicy.shouldAnimate(10_000L + EntrancePolicy.COLD_START_WINDOW_MS + 1, reduceMotion = false))
        assertFalse(EntrancePolicy.shouldAnimate(60_000L, reduceMotion = false))
        EntrancePolicy.resetForTest()
        assertFalse("减弱动效从不播放", EntrancePolicy.shouldAnimate(1L, reduceMotion = true))
        assertEquals(0, EntrancePolicy.delayMs(-3))
        assertEquals(48, EntrancePolicy.delayMs(2))
        assertEquals(EntrancePolicy.MAX_DELAY_MS, EntrancePolicy.delayMs(40))
        EntrancePolicy.resetForTest()
    }

    @Test
    fun glassEntranceConsultsThePolicyOnce() {
        val entrance = source("GlassWidgets.kt").substringAfter("fun GlassEntrance(").substringBefore("\n}\n")
        assertTrue(entrance.contains("remember { EntrancePolicy.shouldAnimate(android.os.SystemClock.uptimeMillis(), reduceMotion) }"))
        assertTrue("不播时直接出内容", entrance.indexOf("if (!animate) {") in 0 until entrance.indexOf("AnimatedVisibility("))
        assertFalse("错峰节奏只从策略取值", entrance.contains("(index * 24)"))
    }

    @Test
    fun everyClickableDeclaresWhatItDoes() {
        val offenders = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            Regex("\\.clickable\\b").findAll(text).forEach { m ->
                val lineStart = text.lastIndexOf('\n', m.range.first) + 1
                val line = text.substring(lineStart, m.range.first).trimStart()
                if (line.startsWith("import ") || line.startsWith("//") || line.startsWith("*")) return@forEach
                val after = text.substring(m.range.last + 1).trimStart()
                val args = if (after.startsWith("(")) balanced(after) else ""
                val before = text.substring((m.range.first - 320).coerceAtLeast(0), m.range.first)
                val declared = args.contains("role =") || args.contains("onClickLabel") || Regex("(this\\.)?role = Role\\.").containsMatchIn(before)
                if (!declared) offenders += "${file.name}:${text.substring(0, m.range.first).count { it == '\n' } + 1}"
            }
        }
        assertTrue("可点项必须声明按钮 / 开关 / 标签页等语义或动作说明：$offenders", offenders.isEmpty())
    }

    @Test
    fun clickableCardsEndWithAnArrowNotAPill() {
        val entry = source("GlassOfflineConvert.kt").substringAfter("fun OfflineConvertEntryCard(").substringBefore("\n}\n")
        assertTrue(entry.contains("onClickLabel = \"打开音频文件变声工坊\""))
        assertTrue("可点卡片末尾一枚矢量箭头", entry.contains("WhaleGlyph.FORWARD"))
        assertFalse("状态不再是等宽字描边胶囊", entry.contains("FontFamily.Monospace"))
        assertFalse(entry.contains(".glassMaterialCard()"))
        val row = source("WhaleGroup.kt").substringAfter("internal fun WhaleRow(").substringBefore("internal fun WhaleSwitchRow(")
        assertTrue("分组里可点的行同样带箭头", row.contains("if (onClick != null) {") && row.contains("WhaleGlyph.FORWARD"))
    }

    private fun balanced(s: String): String {
        var depth = 0
        for ((i, c) in s.withIndex()) {
            if (c == '(') depth++
            if (c == ')') { depth--; if (depth == 0) return s.substring(0, i + 1) }
        }
        return s
    }
}
