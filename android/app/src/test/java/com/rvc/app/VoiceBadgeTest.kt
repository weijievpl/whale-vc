/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.VoiceBadgePolicy.Kind
import com.rvc.app.theme.AccentHue
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 没有头像的仓库画哪种徽章，一条音色的声纹环是什么颜色；徽章上的图案在六套外观里都看得清。 */
class VoiceBadgeTest {

    private fun card(name: String, title: String? = null, vararg tags: String) = ModelScopeCatalog.ModelCard(
        "u/$name", name, "u", null, null, null, null, tags.toList(), null, "https://huggingface.co/u/x", displayName = title, source = CommunitySource.HUGGINGFACE,
    )

    private fun wear(skin: String, mode: String) {
        val accent = ThemeAccentResolver.resolve(ThemeAccentInputs(skin = skin, mode = mode, explicitAccent = null, photoColor = null))
        GlassPalette.applyTheme(skin, mode, accent, MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE))
    }

    @After fun backToDefault() = wear("frost", "dark")

    @Test fun theBadgeSaysWhatKindOfVoiceItIs() {
        val expected = listOf(
            card("sweet-girl-rvc") to Kind.FEMALE, card("rvc_x", "御姐音") to Kind.FEMALE,
            card("deep-male-voice") to Kind.MALE, card("x", "低音炮大叔") to Kind.MALE,
            card("female-singing-voice") to Kind.SONG, card("x", "全音域女声") to Kind.FEMALE, card("x", "虚拟歌姬") to Kind.SONG, card("teto-utau-rvc") to Kind.SONG, card("x", null, "singing") to Kind.SONG,
            card("rvc-models") to Kind.SET, card("Anime_Voices") to Kind.SET, card("x", "原神全角色") to Kind.SET, card("x", "女声合集") to Kind.SET,
            card("male-and-female-rvc") to Kind.SET,
        )
        for ((repo, kind) in expected) assertEquals("${repo.name} ${repo.displayName}", kind, VoiceBadgePolicy.kindOf(repo))
        for (vague in listOf(card("ayaka"), card("my-rvc-test"), card("x", "刻晴"), card("backpacker"))) assertNull("说不清的不硬猜：${vague.name}", VoiceBadgePolicy.kindOf(vague))
        assertEquals("四类各有各的颜色", Kind.entries.size, Kind.entries.map { AccentHue.nameOf(AccentHue.argbAt(it.at)) }.toSet().size)
    }

    /** 作品的颜色要跟着作品走：同一部里的角色一个颜色，换了大小写也一样；列出来的都是真认得的作品。 */
    @Test fun voicesFromOneWorkShareItsColour() {
        for (work in VoiceBadgePolicy.THEMES.keys) assertTrue("$work 不在对照表里，永远用不上", CharacterNames.isWork(work))
        val titles = VoiceTitles(card("rvc-genshin-impact"))
        val (ayaka, keqing) = listOf("ayaka.pth", "keqing.zip").map { titles.of(it) }
        assertEquals(listOf("原神", "原神"), listOf(ayaka, keqing).map(VoiceBadgePolicy::workOf))
        val seals = listOf(ayaka, keqing).map { VoiceBadgePolicy.sealOf(it.text, VoiceBadgePolicy.workOf(it)) }
        assertTrue(seals.all { it.filled })
        assertEquals(seals[0], seals[1])
        assertNotEquals("别的作品是另一个颜色", seals[0].at, VoiceBadgePolicy.themeOf("明日方舟"), .02f)
        assertEquals("没有单独挑颜色的作品，每次也一样", VoiceBadgePolicy.themeOf("哈利·波特"), VoiceBadgePolicy.themeOf("哈利·波特"), 0f)
        assertNull("只写着参数的标签不算作品", VoiceBadgePolicy.workOf(VoiceTitles(card("my-voice")).of("my-voice-40k-v2.pth")))
    }

    /** 说不出出处的声音：同一个名字永远同一圈颜色，名字差一个字就是另一圈，一页里几乎不重样。 */
    @Test fun originalVoicesGetARingOfTheirOwn() {
        val seal = VoiceBadgePolicy.sealOf("小满", null)
        assertEquals(seal, VoiceBadgePolicy.sealOf(" 小满 ", null))
        assertTrue("不是整块的底色", !seal.filled)
        val many = (1..200).map { VoiceBadgePolicy.sealOf("原创女声 $it", null) }
        assertEquals("两百条没有两条一样", many.size, many.toSet().size)
        assertTrue("环上看得出两种颜色", many.all { it.until - it.at in .15f..40f / 100f })
        assertTrue(many.all { it.at in 0f..1f })
        val tenths = many.groupingBy { (it.at * 10).toInt() }.eachCount()
        assertTrue("颜色铺满整条色带，不扎堆：$tenths", tenths.size == 10 && tenths.values.all { it <= 45 })
    }

    /** 没有头像的仓库和一条条音色同一种画法：细渐变环、轻底色。实心的大圆不再出现。 */
    @Test fun reposWithoutAPictureGetAFineRingTooNeverASolidDisc() {
        val names = listOf("sweet-girl-rvc", "deep-male-voice", "rvc-models", "female-singing-voice", "ayaka", "my-rvc-test")
        for (repo in names.map { card(it) }) {
            val seal = VoiceBadgePolicy.sealOf(repo)
            assertTrue("${repo.name} 又铺成了整块", !seal.filled)
            assertEquals("每次打开都一样", seal, VoiceBadgePolicy.sealOf(repo.copy(downloads = 9, likes = 3)))
            assertTrue("环上看得出深浅", seal.until - seal.at in .09f.. .4f)
        }
    }

    /** 颜色还是说明是哪一类，同一类里又各有一点不同，一列看下去不是一排复制出来的圆。 */
    @Test fun theRingLeansTowardItsKindWithoutRepeatingItself() {
        for ((kind, word) in listOf(Kind.FEMALE to "girl", Kind.MALE to "male-voice", Kind.SET to "rvc-models", Kind.SONG to "singing-voice")) {
            val repos = (1..40).map { card("$word-$it") }
            assertEquals("都认得出是这一类", setOf<Kind?>(kind), repos.map(VoiceBadgePolicy::kindOf).toSet())
            val seals = repos.map(VoiceBadgePolicy::sealOf)
            assertEquals("四十个没有两个一样", 40, seals.toSet().size)
            for (seal in seals) {
                val nearest = Kind.entries.minBy { kotlin.math.abs(it.at - seal.at) }
                assertEquals("离得最近的还是自己这一类", kind, nearest)
            }
        }
        assertEquals("说不清是哪一类的，和同名的音色一个颜色", VoiceBadgePolicy.sealOf("ayaka", null), VoiceBadgePolicy.sealOf(card("ayaka")))
    }

    /** 环里的声纹用二级字色，压在卡片和那层很淡的底色上，六套外观里都 ≥ 3:1。 */
    @Test fun theBarsReadOnTheSoftTint() {
        for (skin in listOf("frost", "clay", "eng")) for (mode in listOf("light", "dark")) {
            wear(skin, mode)
            for (slot in 0..AccentHue.SLOTS step 3) {
                val under = GlassPalette.badgeTone(slot * AccentHue.STEP).copy(alpha = .16f).compositeOver(GlassPalette.Surface.copy(alpha = 1f))
                val ratio = WhaleDynamicPalettePolicy.contrastRatio(GlassPalette.Ink2.compositeOver(under).toArgb(), under.toArgb())
                assertTrue("$skin / $mode / $slot 只有 ${"%.2f".format(ratio)}:1", ratio >= WhaleDynamicPalettePolicy.LARGE_TEXT_CONTRAST)
            }
        }
    }

    /** 白色图案压在渐变的两头都 ≥ 3:1：不管哪一类、哪部作品、哪个名字，六套外观里都看得清。 */
    @Test fun theMarkReadsOnEveryColourTheBadgeCanTake() {
        for (skin in listOf("frost", "clay", "eng")) for (mode in listOf("light", "dark")) {
            wear(skin, mode)
            for (slot in 0..AccentHue.SLOTS * 2) for (deep in listOf(false, true)) {
                val ratio = WhaleDynamicPalettePolicy.contrastRatio(GlassPalette.badgeInk().toArgb(), GlassPalette.badgeTone(slot * AccentHue.STEP, deep).toArgb())
                assertTrue("$skin / $mode / $slot / $deep 只有 ${"%.2f".format(ratio)}:1", ratio >= WhaleDynamicPalettePolicy.LARGE_TEXT_CONTRAST)
            }
        }
    }
}
