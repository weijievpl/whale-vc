/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.audio.AcousticTuning
import com.rvc.app.audio.ModelVoiceCard
import com.rvc.app.nativeengine.NativeRvcEngine
import com.rvc.app.nativeengine.NativeSola
import java.io.File
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 听感 P0 补充（对照 RVC-Project / w-okada 源码）：SOLA 覆盖、FCPE 门限、跨性别参数甜点、去齿音频点。 */
class VoiceSweetSpotTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun solaAlreadySpansMoreThanALowMalePeriod() {
        val sola = NativeSola()
        // 我们是对称搜索 −S/2..+S/2，可选偏移共 S+1 个；RVC 实时版只搜 0..sr/100（10ms），w-okada 只搜 0..0.012·sr（12ms）。
        val span = sola.searchSamples + 1
        val need = ceil(48_000.0 / 80.0 * 1.25).toInt()
        assertTrue("80Hz 男低音一个周期 ×1.25 = $need 样本，现有 $span 样本（17ms）", span >= need)
        assertTrue("比 RVC（480）与 w-okada（576）的搜索跨度都宽", span > 576)
        assertEquals("淡化 + 搜索已用满重叠区；再加宽只能缩短淡化或加延迟", NativeRvcEngine.XF, sola.fadeSamples + sola.searchSamples)
    }

    @Test
    fun fcpeDefaultsToTheUpstreamThreshold() {
        assertEquals(0.006f, AcousticTuning.EngineSwitches().fcpeThreshold, 0f)
        assertTrue(src("nativeengine/NativeRvcEngine.kt").contains("prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FCPE_STRICT, false)"))
        assertTrue("设置页默认关、仍可 A/B", src("GlassSettingsScreen.kt").contains("prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FCPE_STRICT, false)"))
    }

    @Test
    fun crossGenderUsesTheSweetSpotAndTheDeesserSitsAtSixPointFiveKilohertz() {
        val cross = ModelVoiceCard.CROSS_GENDER
        assertTrue(cross.indexRate in 0.45f..0.55f && cross.protect in 0.33f..0.45f && cross.rmsMix in 0.25f..0.40f)
        for (id in listOf(EchidnaRackPresets.Id.M2F, EchidnaRackPresets.Id.F2M)) {
            val hint = EchidnaRackPresets.all.first { it.id == id }.voice!!
            assertEquals("$id 检索", cross.indexRate, hint.indexRate, 0f)
            assertEquals("$id 保护", cross.protect, hint.protect, 0f)
            assertEquals("$id 包络", cross.rmsMix, hint.rmsMix, 0f)
        }
        val m2f = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.M2F }.voice!!
        assertEquals("98Hz → 210Hz 的 +13 不被截到 +12", 13, RackGuidePolicy.pitchFor(m2f, 13))
        val apply = src("RvcViewModel.kt").substringAfter("fun applyTargetRange(targetHz: Float)").substringBefore("\n    }\n")
        assertTrue("点目标音域且跨性别时一并写甜点",
            apply.contains("kotlin.math.abs(pitch) >= com.rvc.app.audio.ModelVoiceCard.CROSS_GENDER_SHIFT") &&
                apply.contains("setDebugRms(VoiceParamText.format(cross.rmsMix))"))
        val post = EchidnaRack.Params(deesserOn = true).toPostJson()
        assertTrue(post, post.contains("\"frequency_hz\":6500.0"))
    }
}
