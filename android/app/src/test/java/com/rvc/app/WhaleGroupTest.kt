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

/** 去 AI 味 G1：分组列表组件、层级令牌、面向用户的文案映射，以及「容器最多一层」守卫。 */
class WhaleGroupTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")

    @Test
    fun technicalStringsBecomePlainLanguage() {
        assertEquals("人声检测", UserFacingLabels.audioModuleTitle("Silero VAD"))
        assertEquals("AI 降噪", UserFacingLabels.audioModuleTitle("GTCRN"))
        assertEquals("环境音", UserFacingLabels.audioModuleTitle("RNNoise 残差环境音"))
        assertEquals("硬件加速", UserFacingLabels.executionPath("HTP"))
        assertEquals("CPU 运算", UserFacingLabels.executionPath("cpu"))
        assertEquals("未运行", UserFacingLabels.executionPath(null))
        assertEquals("未获取", UserFacingLabels.rootLabel("none"))
        assertEquals("未获取", VmicChannelPolicy.rootLabel("none"))
        assertEquals("已接管 · Shizuku", UserFacingLabels.volumeKeyStatus("Shizuku 已接管 · V-01 input=no · V-02 shell=yes · V-03 x"))
        assertEquals("已接管 · Root", UserFacingLabels.volumeKeyStatus("Root 通道已激活 · Shizuku 通道停用"))
        assertEquals("未开启", UserFacingLabels.volumeKeyStatus("已关闭 · 不监听音量键"))
        assertEquals("正在连接…", UserFacingLabels.volumeKeyStatus("正在探测 Shizuku UserService（最多 2 秒）…"))
        assertEquals("不可用 · 需要 Root 或 Shizuku", UserFacingLabels.volumeKeyStatus("Shizuku bind 失败（已静默降级） · Root/Shizuku 均不可用"))
        assertTrue(UserFacingLabels.looksTechnical("ctxOk=3/3 · mode=HTP"))
        assertTrue(UserFacingLabels.looksTechnical("Root 权限: none"))
        assertFalse(UserFacingLabels.looksTechnical("已接管 · Shizuku"))
    }

    @Test
    fun hierarchyRulesAreTwoWeightsAndRimOnlyInDark() {
        assertEquals(700, WhaleGroupPolicy.WEIGHT_STRONG)
        assertEquals(400, WhaleGroupPolicy.WEIGHT_REGULAR)
        assertFalse("浅色不描边", WhaleGroupPolicy.drawsRim(lightTheme = true))
        assertTrue("深色留极弱描边", WhaleGroupPolicy.drawsRim(lightTheme = false))
        assertTrue("T-225：单行 46dp，整行可点", WhaleGroupPolicy.ROW_MIN_HEIGHT_DP in 44f..46f)
        assertEquals(WhaleGroupPolicy.ROW_PADDING_H_DP, WhaleGroupPolicy.DIVIDER_INSET_DP, 0f)
        assertEquals(1, WhaleGroupPolicy.MAX_CONTAINER_DEPTH)
        val palette = source("GlassPalette.kt")
        for (token in listOf("fun groupSurfaceBrush()", "fun groupRim()", "fun rowDivider()", "fun rowValueInk(): Color = Ink", "fun neutralFill()")) {
            assertTrue("GlassPalette 缺少 $token", palette.contains(token))
        }
        val tokens = palette.substringAfter("【去 AI 味 G1】分组列表与层级").substringBefore("\n\n")
        assertFalse("新令牌只从皮肤基础色派生", tokens.contains("Color(0x"))
        val dialog = source("WhaleDialog.kt")
        assertTrue("强调按钮不再铺粉底", dialog.contains("WhaleButtonStyle.TONAL -> GlassPalette.neutralFill()"))
        assertFalse(dialog.contains("WhaleButtonStyle.TONAL -> GlassPalette.primarySoft()"))
    }

    @Test
    fun groupComponentsAreSingleSurfaceWithHonestAffordances() {
        val src = source("WhaleGroup.kt")
        assertFalse(src.contains("glassMaterialCard") || src.contains("glassWell"))
        assertFalse(src.contains("Color(0x") || src.contains("Color.White") || src.contains("Color.Black"))
        val row = src.substringAfter("internal fun WhaleRow(").substringBefore("internal fun WhaleSwitchRow(")
        assertTrue("可点的行一律带尾部箭头", row.contains("if (onClick != null) {") && row.contains("WhaleGlyphIcon(WhaleGlyph.FORWARD"))
        assertTrue("可点的行有按钮语义", row.contains("Modifier.clickable(role = Role.Button"))
        assertTrue("值用正文黑", row.contains("color = GlassPalette.rowValueInk()"))
        val switch = src.substringAfter("internal fun WhaleSwitchRow(").substringBefore("internal fun WhaleGroupBlock(")
        assertTrue(switch.contains(".toggleable(value = checked, interactionSource = press, indication = LocalIndication.current, enabled = enabled, role = Role.Switch"))
        assertTrue("开关本身对读屏隐藏，不重复朗读", switch.contains("Box(Modifier.clearAndSetSemantics { })"))
        val group = src.substringAfter("internal fun WhaleGroup(").substringBefore("internal fun WhaleRowDivider(")
        assertEquals("一组只有一层底面", 1, Regex(Regex.escape(".whaleGroupSurface()")).findAll(group).count())
        assertTrue("组标题 700", group.contains("FontWeight(WhaleGroupPolicy.WEIGHT_STRONG)"))
    }

    @Test
    fun noContainerIsNestedInsideAGroupAnywhere() {
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "WhaleGroup.kt" }.flatMap { file ->
            val text = file.readText()
            groupBodies(text).filter { body ->
                listOf(".glassMaterialCard(", ".glassWell(", "WhaleGroup(", ".whaleGroupSurface(").any { body.contains(it) }
            }.map { file.name }
        }.toList()
        assertTrue("分组底面之内不得再套卡片 / 灰框 / 分组：$offenders", offenders.isEmpty())
    }

    /** 取出每个 `WhaleGroup(...) { ... }` 的尾随 lambda 正文。 */
    private fun groupBodies(text: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = text.indexOf("WhaleGroup(", from)
            if (start < 0) break
            from = start + 1
            if (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')) continue
            var i = start + "WhaleGroup".length
            var depth = 0
            while (i < text.length) {
                if (text[i] == '(') depth++
                if (text[i] == ')') { depth--; if (depth == 0) break }
                i++
            }
            var j = i + 1
            while (j < text.length && text[j].isWhitespace()) j++
            if (j >= text.length || text[j] != '{') continue
            var braces = 0
            var k = j
            while (k < text.length) {
                if (text[k] == '{') braces++
                if (text[k] == '}') { braces--; if (braces == 0) break }
                k++
            }
            out += text.substring(j + 1, k.coerceAtMost(text.length))
        }
        return out
    }
}
