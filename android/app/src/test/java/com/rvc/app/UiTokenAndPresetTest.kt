/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.*
import org.junit.Test

/**
 * PR #77 §交付1.1 的纯 JVM 护栏：钉住「磨砂玻璃微胶囊 + 音频五子卡」真正使用的那份
 * 视觉常量，以及机架预设的诚实文案（声学 B3 起「人声增亮」并入「播音旁白」）。
 *
 * 为什么断言常量而不是截图：Compose 的 Color/dp 在无 Android 的 JVM 单测里不可断言，
 * 所以把数值抽进 [GlassCapsulePolicy] / [AudioPanelTokens]，Composable 只读它们。
 * 这些测试红了，说明 UI 真的会变，不是影子副本漂移。
 */
class UiTokenAndPresetTest {

    // ---------- 音频面板子卡 ----------

    @Test fun everyAudioSubcardHasItsOwnNameAndNoMissingKey() {
        val cards = AudioPanelTokens.cards
        assertEquals("T-224：声纹标定拆成四张", 8, cards.size)
        assertEquals(AudioCardKey.values().toList(), cards.map { it.key })
        assertEquals(8, cards.map { it.title }.distinct().size)
        assertTrue(cards.all { it.title.isNotBlank() && it.hint.isNotBlank() })
    }

    @Test fun subcardTypographyAndSpacingMatchTaskbook() {
        assertEquals(13.5f, AudioPanelTokens.GroupTitleSp, 0f)
        assertEquals(11f, AudioPanelTokens.GroupHintSp, 0f)
        // 阶段 2-3：子卡间距与机架 / 模型库卡片间距统一（10dp）。
        assertEquals(RackGeometry.SECTION_SPACING_DP.toInt(), AudioPanelTokens.GroupGapDp)
        assertEquals(8, AudioPanelTokens.InnerGapDp)
    }

    @Test fun everyAudioCardKeyResolvesToItsOwnCard() {
        AudioCardKey.values().forEach { key ->
            assertEquals(key, AudioPanelTokens.card(key).key)
        }
    }

    // ---------- 胶囊令牌边界 ----------

    @Test fun selectedCapsuleUsesPrimaryTintAndOneDpBorder() {
        assertEquals(0.16f, GlassCapsulePolicy.fillAlpha(true, true), 0f)
        assertEquals(1.0f, GlassCapsulePolicy.borderDp(true), 0f)
        assertEquals(1f, GlassCapsulePolicy.contentAlpha(true), 0f)
    }

    @Test fun unselectedCapsuleKeepsWellBackgroundAndHairlineBorder() {
        // 未选态返回 1f：wellBackground() 自带 alpha，再乘一次浅色模式会几乎透明。
        assertEquals(1f, GlassCapsulePolicy.fillAlpha(false, true), 0f)
        assertEquals(0.8f, GlassCapsulePolicy.borderDp(false), 0f)
    }

    @Test fun disabledCapsuleDimsAndNeverHandlesClick() {
        assertEquals(0.38f, GlassCapsulePolicy.contentAlpha(false), 0f)
        assertEquals(GlassCapsulePolicy.DisabledFillScale, GlassCapsulePolicy.fillAlpha(true, false), 0f)
        assertFalse(GlassCapsulePolicy.handlesClick(false))
        assertTrue(GlassCapsulePolicy.handlesClick(true))
    }

    @Test fun capsuleTouchTargetClearsAccessibilityFloor() {
        assertTrue(WhaleDialogPolicy.hotHeightDp(GlassCapsulePolicy.SlotHeightDp, AudioPanelTokens.InnerGapDp.toFloat()) >= 48f)
        assertTrue(GlassCapsulePolicy.VisualHeightDp < GlassCapsulePolicy.SlotHeightDp)
        assertEquals("已选中", GlassCapsulePolicy.stateDescription(true))
        assertEquals("未选中", GlassCapsulePolicy.stateDescription(false))
    }

    // ---------- 预设文案诚实与选中态（声学 B3：「人声增亮」并入「播音旁白」） ----------

    @Test fun karaokePresetNoLongerPromisesReverb() {
        // 后级机架（B1）之后混响是真实作用在变声后的：只有真开了混响的预设才在副标题里写混响，且不再许诺「K 歌」。
        assertTrue(EchidnaRackPresets.all.none { it.title.contains("K 歌") })
        val anchor = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.ANCHOR }
        assertTrue(anchor.params.reverbOn)
        assertTrue(anchor.subtitle.contains("混响"))
        for (p in EchidnaRackPresets.all.filter { !it.params.reverbOn }) {
            assertFalse("${p.id} 没开混响就不写混响", p.subtitle.contains("混响"))
        }
    }

    @Test fun everyPresetHasUniqueIdAndNonBlankSubtitle() {
        val all = EchidnaRackPresets.all
        assertEquals(10, all.size)
        assertEquals(10, all.map { it.id }.distinct().size)
        assertTrue(all.all { it.subtitle.isNotBlank() })
    }

    @Test fun activeIdFindsEveryBuiltinPreset() {
        EchidnaRackPresets.all.forEach { p ->
            assertEquals(p.id, EchidnaRackPresets.activeId(p.params))
        }
    }

    @Test fun activeIdIsNullForCustomParams() {
        val custom = EchidnaRack.Params(eqOn = true, eqGains = listOf(3f, 0f, 0f, 0f, 0f))
        assertNull(EchidnaRackPresets.activeId(custom))
    }

    @Test fun matchesIgnoresGateReleaseMsTheUiCannotReadBack() {
        // RvcViewModel 对 gateReleaseMs 既无 StateFlow 也无 setter，界面永远读不回它；
        // 因此比对必须忽略该字段，否则预设选中态永远亮不起来。
        val k = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.CLEAN }
        assertTrue(EchidnaRackPresets.matches(k, k.params.copy(gateReleaseMs = 250f)))
    }
}
