/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 外文简介下面那行中文：只说认得准的几句，反着说的不能认反。 */
class IntroHintsTest {
    private fun card(intro: String?) = ModelScopeCatalog.ModelCard("u/x", "x", "u", null, null, null, intro, emptyList(), null, "https://modelscope.cn/models/u/x")

    @Test fun theUsualStatementsAreRecognised() {
        val wanted = mapOf(
            "This model is for non-commercial use only." to listOf("不可商用"),
            "License: CC-BY-NC-4.0" to listOf("不可商用"),
            "Please do not use this voice for any commercial project" to listOf("不可商用"),
            "Do not use it to impersonate the actor." to listOf("不要冒充本人"),
            "Don't harass or deceive people with it" to listOf("不要冒充本人"),
            "For personal use only. Please give credit if you use it." to listOf("只供个人或研究使用", "用的时候注明作者"),
            "Please credit me if you post a cover" to listOf("用的时候注明作者"),
            "No re-uploads please" to listOf("不要转载"),
            "This is a mirror of the original repo" to listOf("从别处搬来的，不是作者本人传的"),
            "Originally trained by someone else" to listOf("从别处搬来的，不是作者本人传的"),
            "Work in progress, still training" to listOf("还没做完"),
            "zip password: 1234" to listOf("需要解压密码"),
            "商用利用は禁止です。無断転載もご遠慮ください" to listOf("不可商用", "不要转载"),
        )
        assertEquals(wanted, wanted.mapValues { (text, _) -> IntroHints.of(text) })
    }

    @Test fun theOppositeIsNotMisread() {
        for (text in listOf(
            "Free for commercial use", "There is no limit for commercial use", "You can use it in commercial projects", "No credit needed", "Credit is not required but appreciated", "Credits optional",
            "A soft female voice trained on 30 minutes of clean audio", "RVC v2, 40k, 300 epochs, rmvpe", "",
        )) assertEquals(text, emptyList<String>(), IntroHints.of(text))
    }

    @Test fun theLineAppearsOnlyUnderAForeignIntro() {
        assertEquals("简介里提到：不可商用、不要冒充本人。以原文为准。", IntroHints.line(card("This model is for non-commercial use only.\nDo not use it to impersonate the actor.")))
        assertNull("一句都没认出来，就不说话", IntroHints.line(card("A soft female voice trained on 30 minutes of clean audio")))
        assertNull("本来就是中文", IntroHints.line(card("训练了 300 轮的女声模型，禁止商用（non-commercial）")))
        assertNull(IntroHints.line(card(null)))
        assertEquals("最多三句", 3, IntroHints.of("Non-commercial, for personal use only, do not impersonate, no reupload, please give credit").size)
    }
}
